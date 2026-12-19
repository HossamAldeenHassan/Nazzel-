package com.hossamaldeenhassan.nazzel

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.UnknownHostException

/** A quality the user can pick. height == 0 means "best available". */
data class Quality(val height: Int, val audioOnly: Boolean, val approxBytes: Long)

data class MediaInfo(val title: String, val uploader: String, val durationSec: Int, val qualities: List<Quality>)

/** Failure that carries an Arabic message resource plus the raw detail for the log. */
class NazzelError(val msgRes: Int, val detail: String) : Exception(detail)

data class Playable(val uri: Uri, val name: String, val sizeBytes: Long, val isVideo: Boolean)

object Engine {
    const val FOLDER = "Nazzel"
    private val initLock = Mutex()

    @Volatile
    private var ready = false

    fun warmUp(ctx: Context) {
        Thread {
            runCatching { YoutubeDL.getInstance().init(ctx.applicationContext) }
                .onSuccess {
                    ready = true
                    AppLog.add("YTDLP", "init ok v" + (YoutubeDL.getInstance().version(ctx) ?: "?"))
                }
                .onFailure { AppLog.error("YTDLP", "init failed", it) }
        }.start()
    }

    private suspend fun ensureInit(ctx: Context) = withContext(Dispatchers.IO) {
        initLock.withLock {
            if (ready) return@withLock
            try {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                ready = true
                AppLog.add("YTDLP", "init ok v" + (YoutubeDL.getInstance().version(ctx) ?: "?"))
            } catch (t: Throwable) {
                AppLog.error("YTDLP", "init failed", t)
                throw NazzelError(R.string.err_tool_init, t.message ?: t.javaClass.simpleName)
            }
        }
    }

    private fun ffmpegPath(ctx: Context) = ctx.applicationInfo.nativeLibraryDir + "/libffmpeg.so"

    suspend fun fetch(ctx: Context, url: String): MediaInfo = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        AppLog.add("FETCH", url)
        val info = try {
            YoutubeDL.getInstance().getInfo(url)
        } catch (t: Throwable) {
            AppLog.error("FETCH", "getInfo failed", t)
            throw mapError(t)
        }
        val formats = info.formats ?: emptyList()
        // Without ffmpeg only single-file formats are usable: video and audio must arrive together.
        val usable = if (BuildConfig.HAS_FFMPEG) formats else formats.filter {
            it.vcodec != null && it.vcodec != "none" && it.acodec != null && it.acodec != "none"
        }
        val heights = usable.filter { it.vcodec != null && it.vcodec != "none" && it.height > 0 }
            .map { it.height }.distinct().sortedDescending()
        val audioBytes = usable.filter { it.acodec != null && it.acodec != "none" }
            .maxOfOrNull { maxOf(it.fileSize, it.fileSizeApproximate) } ?: 0L
        val qs = ArrayList<Quality>()
        qs += Quality(0, false, 0L)
        heights.forEach { h ->
            val vb = usable.filter { it.height == h && it.vcodec != "none" && it.vcodec != null }
                .maxOfOrNull { maxOf(it.fileSize, it.fileSizeApproximate) } ?: 0L
            qs += Quality(h, false, if (vb > 0) vb + audioBytes else 0L)
        }
        qs += Quality(0, true, audioBytes)
        AppLog.add("FETCH", "ok: " + heights.size + " heights, title=" + info.title)
        MediaInfo(info.title ?: "", info.uploader ?: "", info.duration, qs)
    }

    private fun selector(q: Quality): String = when {
        q.audioOnly -> if (BuildConfig.HAS_FFMPEG) "bestaudio/best" else "bestaudio[ext=m4a]/bestaudio"
        q.height == 0 -> if (BuildConfig.HAS_FFMPEG) "bestvideo+bestaudio/best" else "best[ext=mp4]/best"
        else -> if (BuildConfig.HAS_FFMPEG) {
            "bestvideo[height<=" + q.height + "]+bestaudio/best[height<=" + q.height + "]"
        } else {
            "best[height<=" + q.height + "][ext=mp4]/best[height<=" + q.height + "]"
        }
    }

    /** Downloads into app storage, then publishes the finished file into Movies/Nazzel. */
    suspend fun download(
        ctx: Context,
        url: String,
        q: Quality,
        onStage: (Int) -> Unit
    ): Pair<String, Uri> = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        val work = File(ctx.getExternalFilesDir(null) ?: ctx.cacheDir, "dl/" + System.currentTimeMillis())
        if (!work.mkdirs()) throw NazzelError(R.string.err_save, "cannot create work dir " + work)
        val req = YoutubeDLRequest(url)
        req.addOption("-o", work.absolutePath + "/%(title).80s.%(ext)s")
        req.addOption("-f", selector(q))
        req.addOption("--no-mtime")
        req.addOption("--no-playlist")
        if (BuildConfig.HAS_FFMPEG) {
            req.addOption("--ffmpeg-location", ffmpegPath(ctx))
            if (q.audioOnly) {
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
            } else {
                req.addOption("--merge-output-format", "mp4")
            }
        }
        AppLog.add("DL", "start " + selector(q) + " -> " + work.name)
        try {
            YoutubeDL.getInstance().execute(req, "nazzel-" + System.currentTimeMillis()) { p, _eta, line ->
                if (line.isNotBlank() && !line.contains("[download]")) AppLog.add("DL", line.take(200))
                val pct = when {
                    p.isNaN() || p <= 0f -> 0
                    p <= 1f -> (p * 100).toInt()
                    else -> p.toInt()
                }
                onStage(pct.coerceIn(0, 100))
            }
        } catch (t: Throwable) {
            AppLog.error("DL", "execute failed", t)
            throw mapError(t)
        }
        val produced = work.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
        if (produced == null || produced.length() == 0L) throw NazzelError(R.string.err_no_file, "empty work dir " + work)
        AppLog.add("DL", "produced " + produced.name + " " + produced.length())
        val uri = publish(ctx, produced, q.audioOnly)
        runCatching { work.deleteRecursively() }
        produced.nameWithoutExtension to uri
    }

    private fun publish(ctx: Context, src: File, audio: Boolean): Uri {
        val name = src.name
        val mime = mimeOf(src.extension, audio)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val collection = if (audio) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(collection, values)
                    ?: throw NazzelError(R.string.err_save, "MediaStore insert returned null")
                resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                    ?: throw NazzelError(R.string.err_save, "openOutputStream returned null")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                AppLog.add("SAVE", "saved " + name + " -> " + uri)
                uri
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
                if (!dir.exists() && !dir.mkdirs()) throw NazzelError(R.string.err_save, "cannot create " + dir)
                val dest = File(dir, name)
                src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
                AppLog.add("SAVE", "saved " + dest.absolutePath)
                Uri.fromFile(dest)
            }
        } catch (e: NazzelError) {
            throw e
        } catch (t: Throwable) {
            AppLog.error("SAVE", "publish failed", t)
            throw NazzelError(R.string.err_save, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun mimeOf(ext: String, audio: Boolean): String = when (ext.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "opus" -> "audio/opus"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        else -> if (audio) "audio/mpeg" else "video/mp4"
    }

    /** Everything already sitting in Movies/Nazzel, newest first. */
    fun listPlayables(ctx: Context): List<Playable> {
        val out = ArrayList<Playable>()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                val proj = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.Files.FileColumns.MEDIA_TYPE
                )
                val sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " +
                    MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,2)"
                val args = arrayOf(Environment.DIRECTORY_MOVIES + "/" + FOLDER + "%")
                ctx.contentResolver.query(uri, proj, sel, args, MediaStore.MediaColumns.DATE_ADDED + " DESC")
                    ?.use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            val name = c.getString(1) ?: continue
                            val size = c.getLong(2)
                            val type = c.getInt(3)
                            out += Playable(
                                ContentUris.withAppendedId(uri, id), name, size, type == 1
                            )
                        }
                    }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
                dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.forEach {
                    out += Playable(Uri.fromFile(it), it.name, it.length(), !isAudioName(it.name))
                }
            }
        } catch (t: Throwable) {
            AppLog.error("LIST", "list failed", t)
        }
        return out
    }

    private fun isAudioName(n: String): Boolean {
        val e = n.substringAfterLast('.', "").lowercase()
        return e in setOf("mp3", "m4a", "opus", "ogg", "wav", "flac")
    }

    suspend fun updateTool(ctx: Context): String = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            val v = YoutubeDL.getInstance().version(ctx) ?: ""
            Prefs.setToolVersion(v)
            Prefs.setLastUpdateCheck(System.currentTimeMillis())
            AppLog.add("YTDLP", "update " + (status?.name ?: "?") + " -> " + v)
            if (status == YoutubeDL.UpdateStatus.DONE) "updated:" + v else "current:" + v
        } catch (t: Throwable) {
            AppLog.error("YTDLP", "update failed", t)
            throw NazzelError(R.string.err_tool_update, t.message ?: t.javaClass.simpleName)
        }
    }

    fun toolVersion(ctx: Context): String =
        runCatching { YoutubeDL.getInstance().version(ctx) ?: "" }.getOrDefault("")

    private fun mapError(t: Throwable): NazzelError {
        val raw = (t.message ?: "") + " " + (t.cause?.message ?: "")
        val lower = raw.lowercase()
        val id = when {
            t is UnknownHostException || lower.contains("unable to download") || lower.contains("connection") ||
                lower.contains("timed out") || lower.contains("network") -> R.string.err_network
            lower.contains("unsupported url") || lower.contains("is not a valid url") -> R.string.err_unsupported
            lower.contains("private video") || lower.contains("video unavailable") ||
                lower.contains("has been removed") || lower.contains("not available") -> R.string.err_unavailable
            lower.contains("sign in") || lower.contains("confirm your age") || lower.contains("cookies") -> R.string.err_signin
            lower.contains("403") || lower.contains("forbidden") -> R.string.err_forbidden
            lower.contains("requested format") || lower.contains("format is not available") -> R.string.err_format
            !BuildConfig.HAS_FFMPEG && (lower.contains("ffmpeg") || lower.contains("ffprobe") ||
                lower.contains("merg") || lower.contains("requested merging")) -> R.string.err_merge_unavailable
            lower.contains("ffmpeg") || lower.contains("ffprobe") -> R.string.err_ffmpeg
            lower.contains("unable to extract") || lower.contains("extractor") -> R.string.err_extract
            lower.contains("permission") -> R.string.err_permission_storage
            else -> R.string.err_generic
        }
        return NazzelError(id, raw.trim().take(600))
    }
}
