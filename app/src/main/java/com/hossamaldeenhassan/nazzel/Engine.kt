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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

data class DownloadOutcome(val name: String, val uri: Uri, val sizeBytes: Long)

object Engine {
    const val FOLDER = "Nazzel"

    // youtubedl-android 0.18.1 is the newest library release, but it bundles
    // yt-dlp 2025.11.12. The library's own stable updater is therefore run
    // before the first network extraction/download in this release, and then
    // weekly when automatic tool updates are enabled. 2026.12.12 is the
    // current stable yt-dlp release pinned by the desktop installer too.
    private const val MIN_YTDLP_VERSION = "2026.12.12"
    private const val UPDATE_CHECK_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val TIKTOK_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    private val initLock = Mutex()

    @Volatile
    private var ready = false

    private suspend fun ensureInit(
        ctx: Context,
        updateToolForNetwork: Boolean = false
    ) = withContext(Dispatchers.IO) {
        initLock.withLock {
            val app = ctx.applicationContext
            if (!ready) {
                try {
                    YoutubeDL.getInstance().init(app)
                    // The ffmpeg artifact is not usable merely by being bundled:
                    // upstream requires FFmpeg.init after YoutubeDL.init.
                    if (BuildConfig.HAS_FFMPEG) initFfmpeg(app)
                    ready = true
                    val version = runCatching { YoutubeDL.getInstance().version(app) }.getOrNull()
                    if (!version.isNullOrBlank()) {
                        Prefs.init(app)
                        Prefs.setToolVersion(version)
                    }
                    runCatching { AppLog.add("YTDLP", "init ok v" + (version ?: "?")) }
                } catch (t: Throwable) {
                    ready = false
                    runCatching { AppLog.error("YTDLP", "init failed", t) }
                    throw NazzelError(R.string.err_tool_init, t.message ?: t.javaClass.simpleName)
                }
            }
            if (updateToolForNetwork) maybeUpdateToolLocked(app)
        }
    }

    /**
     * Updates the yt-dlp executable through youtubedl-android's stable
     * channel. This downloads executable tool code from the upstream yt-dlp
     * release channel, so it is deliberately limited to the stable channel
     * and to network extraction/download paths; local compression never
     * waits for it. A failed periodic check does not block a download when
     * the installed tool is already new enough.
     */
    private fun maybeUpdateToolLocked(app: Context) {
        Prefs.init(app)
        val current = runCatching { YoutubeDL.getInstance().version(app) }
            .getOrNull().orEmpty().ifBlank { Prefs.toolVersion.value }
        val now = System.currentTimeMillis()
        val outdated = current.isBlank() ||
            compareToolVersion(current, MIN_YTDLP_VERSION) < 0
        val periodic = Prefs.autoUpdate.value &&
            now - Prefs.lastUpdateCheck.value >= UPDATE_CHECK_INTERVAL_MS
        if (!outdated && !periodic) return
        try {
            val status = YoutubeDL.getInstance()
                .updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
            val updated = runCatching { YoutubeDL.getInstance().version(app) }
                .getOrNull().orEmpty()
            if (updated.isNotBlank()) Prefs.setToolVersion(updated)
            Prefs.setLastUpdateCheck(now)
            AppLog.add(
                "YTDLP",
                "stable update " + (status?.name ?: "?") + " " + current + " -> " + updated
            )
            if (outdated &&
                (updated.isBlank() || compareToolVersion(updated, MIN_YTDLP_VERSION) < 0)
            ) {
                throw NazzelError(
                    R.string.err_tool_update,
                    "yt-dlp remained older than " + MIN_YTDLP_VERSION + ": " + updated
                )
            }
        } catch (e: NazzelError) {
            throw e
        } catch (t: Throwable) {
            AppLog.error("YTDLP", "stable update failed", t)
            if (outdated) {
                throw NazzelError(
                    R.string.err_tool_update,
                    t.message ?: t.javaClass.simpleName
                )
            }
            Prefs.setLastUpdateCheck(now)
        }
    }

    private fun compareToolVersion(a: String, b: String): Int {
        fun parts(v: String): List<Int> =
            Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()
        val left = parts(a)
        val right = parts(b)
        for (i in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrNull(i) ?: 0) - (right.getOrNull(i) ?: 0)
            if (diff != 0) return diff
        }
        return 0
    }

    private fun isTikTokUrl(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase().orEmpty()
        return host == "tiktok.com" || host.endsWith(".tiktok.com")
    }

    private fun addCommonOptions(
        req: YoutubeDLRequest,
        url: String,
        tiktokBrowserHeaders: Boolean
    ) {
        req.addOption("--ignore-config")
        req.addOption("--no-playlist")
        // Warnings are for the log, not the user interface. In particular,
        // Android has no curl_cffi impersonation target for TikTok; showing
        // that raw warning only frightens the user without giving a fix.
        req.addOption("--no-warnings")
        if (tiktokBrowserHeaders && isTikTokUrl(url)) {
            req.addOption("--user-agent", TIKTOK_USER_AGENT)
            req.addOption("--referer", "https://www.tiktok.com/")
        }
    }

    private fun infoRequest(url: String, tiktokBrowserHeaders: Boolean): YoutubeDLRequest {
        val req = YoutubeDLRequest(url)
        addCommonOptions(req, url, tiktokBrowserHeaders)
        return req
    }

    private fun initFfmpeg(ctx: Context) {
        // Reflection keeps the optional slim build compiling when the ffmpeg
        // artifact is excluded with -PnoFfmpeg.
        val type = Class.forName("com.yausername.ffmpeg.FFmpeg")
        val instance = type.getMethod("getInstance").invoke(null)
        type.getMethod("init", Context::class.java).invoke(instance, ctx)
    }

    private fun ffmpegPath(ctx: Context) = ctx.applicationInfo.nativeLibraryDir + "/libffmpeg.so"

    /** Lazily initialises yt-dlp and FFmpeg for the local tools. */
    suspend fun ensureTools(ctx: Context) = ensureInit(ctx)

    fun ffmpegExecutable(ctx: Context): String = ffmpegPath(ctx)

    /** Publishes a locally compressed video as a new Movies/Nazzel entry. */
    fun publishCompressed(ctx: Context, src: File, displayName: String): Uri =
        publish(ctx, src, audio = false, displayName = displayName)

    /**
     * Strict link validation before anything reaches yt-dlp. Without this, a
     * pasted text starting with a dash could be parsed by yt-dlp as an option
     * (argument injection, e.g. --exec) instead of a URL.
     */
    fun validateUrl(raw: String): String {
        val url = raw.trim()
        if (url.isEmpty() || url.any { it.isWhitespace() || it.isISOControl() } || url.startsWith("-")) {
            throw NazzelError(R.string.err_unsupported, "invalid link")
        }
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase().orEmpty()
        if ((scheme != "https" && scheme != "http") || host.isEmpty() || uri.userInfo != null) {
            throw NazzelError(R.string.err_unsupported, "invalid link")
        }
        if (host == "localhost" || host.endsWith(".local") || isPrivateHost(host)) {
            throw NazzelError(R.string.err_unsupported, "local/private host rejected")
        }
        return url
    }

    private fun isPrivateHost(host: String): Boolean {
        if (host == "::1" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) return true
        val parts = host.split(".")
        if (parts.size != 4) return false
        val n = parts.map { it.toIntOrNull() ?: return false }
        if (n.any { it !in 0..255 }) return false
        return n[0] == 10 || n[0] == 127 || n[0] == 0 ||
            (n[0] == 172 && n[1] in 16..31) ||
            (n[0] == 192 && n[1] == 168) ||
            (n[0] == 169 && n[1] == 254)
    }

    private fun hostOf(url: String): String = Uri.parse(url).host ?: "?"

    suspend fun fetch(ctx: Context, rawUrl: String): MediaInfo = withContext(Dispatchers.IO) {
        val url = validateUrl(rawUrl)
        ensureInit(ctx, updateToolForNetwork = true)
        AppLog.add("FETCH", "host=" + hostOf(url))
        val info = try {
            YoutubeDL.getInstance().getInfo(infoRequest(url, tiktokBrowserHeaders = false))
        } catch (t: Throwable) {
            if (!isTikTokUrl(url)) {
                AppLog.error("FETCH", "getInfo failed", t)
                throw mapError(t)
            }
            // TikTok sometimes serves a challenge page to the default
            // request. One retry with ordinary browser headers is the free
            // workaround available on Android, where curl_cffi TLS
            // impersonation has no usable target in this library.
            AppLog.add("FETCH", "tiktok retry with browser headers")
            try {
                YoutubeDL.getInstance().getInfo(infoRequest(url, tiktokBrowserHeaders = true))
            } catch (t2: Throwable) {
                AppLog.error("FETCH", "getInfo failed after tiktok retry", t2)
                throw mapError(t2)
            }
        }
        val formats = info.formats ?: emptyList()
        // Without ffmpeg only single-file formats are usable: video and audio must arrive together.
        val usable = if (BuildConfig.HAS_FFMPEG) formats else formats.filter {
            it.vcodec != null && it.vcodec != "none" && it.acodec != null && it.acodec != "none"
        }
        val heights = usable.filter { it.vcodec != null && it.vcodec != "none" && it.height > 0 }
            .map { it.height }.distinct().sortedDescending()
        // TikTok often omits filesize/filesize_approx. Estimate from the
        // total bitrate (tbr is KBit/s) and duration instead of showing 0;
        // when neither is available the UI says the size is unknown.
        fun estimatedBytes(format: com.yausername.youtubedl_android.mapper.VideoFormat): Long = when {
            format.fileSize > 0L -> format.fileSize
            format.fileSizeApproximate > 0L -> format.fileSizeApproximate
            format.tbr > 0 && info.duration > 0 -> format.tbr.toLong() * 1000L / 8L * info.duration.toLong()
            else -> 0L
        }
        val audioOnlyBytes = usable.filter {
            it.acodec != null && it.acodec != "none" &&
                (it.vcodec == null || it.vcodec == "none")
        }.maxOfOrNull { estimatedBytes(it) } ?: 0L
        // With no separate audio stream (typical TikTok), an MP3 is made
        // from the combined file; estimate that from the audio bitrate.
        val audioBytes = if (audioOnlyBytes > 0L) audioOnlyBytes else usable
            .filter { it.acodec != null && it.acodec != "none" && it.abr > 0 && info.duration > 0 }
            .maxOfOrNull { it.abr.toLong() * 1000L / 8L * info.duration.toLong() } ?: 0L
        val qs = ArrayList<Quality>()
        heights.forEach { h ->
            val candidates = usable.filter { it.height == h && it.vcodec != "none" && it.vcodec != null }
            val vb = candidates.maxOfOrNull { estimatedBytes(it) } ?: 0L
            val combined = candidates.any { it.acodec != null && it.acodec != "none" }
            val total = when {
                vb <= 0L -> 0L
                combined || !BuildConfig.HAS_FFMPEG -> vb
                audioOnlyBytes > 0L -> vb + audioOnlyBytes
                else -> vb
            }
            qs += Quality(h, false, total)
        }
        qs.add(0, Quality(0, false, qs.maxOfOrNull { it.approxBytes } ?: 0L))
        qs += Quality(0, true, audioBytes)
        AppLog.add("FETCH", "ok: " + heights.size + " heights")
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
        rawUrl: String,
        q: Quality,
        displayNameBase: String? = null,
        sourceTitle: String? = null,
        onStage: (Int) -> Unit
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val url = validateUrl(rawUrl)
        ensureInit(ctx, updateToolForNetwork = true)
        // App-private files dir (not cache): Android may purge cache
        // mid-download, which deletes the .part file before yt-dlp renames it.
        val work = File(ctx.filesDir, "dl/" + System.currentTimeMillis())
        if (!work.mkdirs() && !work.isDirectory) throw NazzelError(R.string.err_save, "cannot create work dir " + work)
        fun buildRequest(noPart: Boolean): YoutubeDLRequest {
        val req = YoutubeDLRequest(url)
        req.addOption("-o", work.absolutePath + "/" + downloadTitleTemplate())
        if (noPart) req.addOption("--no-part")
        req.addOption("-f", selector(q))
        req.addOption("--no-mtime")
        addCommonOptions(req, url, tiktokBrowserHeaders = isTikTokUrl(url))
        req.addOption("--windows-filenames") // keep Arabic/Chinese; replace illegal chars only
        req.addOption("--max-filesize", "4G")
        if (BuildConfig.HAS_FFMPEG) {
            req.addOption("--ffmpeg-location", ffmpegPath(ctx))
            if (q.audioOnly) {
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
            } else {
                req.addOption("--merge-output-format", "mp4")
            }
        }
        return req
        }
        AppLog.add("DL", "start " + selector(q) + " -> " + work.name)
        fun runOnce(noPart: Boolean) {
            if (!work.mkdirs() && !work.isDirectory) throw NazzelError(R.string.err_save, "cannot create work dir " + work)
            YoutubeDL.getInstance().execute(buildRequest(noPart), "nazzel-" + System.currentTimeMillis()) { p, _eta, line ->
                if (line.isNotBlank() && !line.contains("[download]") && !line.contains("WARNING:")) AppLog.add("DL", line.take(200))
                val pct = when {
                    p.isNaN() || p <= 0f -> 0
                    p <= 1f -> (p * 100).toInt()
                    else -> p.toInt()
                }
                onStage(pct.coerceIn(0, 100))
            }
        }
        try {
            try {
                runOnce(noPart = false)
            } catch (t: Throwable) {
                val msg = t.message.orEmpty()
                if (!msg.contains("Unable to rename", true) && !msg.contains("No such file", true)) throw t
                // .part vanished before rename: retry once writing directly.
                AppLog.add("DL", "rename failed, retrying with --no-part")
                work.listFiles()?.forEach { runCatching { it.delete() } }
                if (!work.mkdirs() && !work.isDirectory) throw t
                runOnce(noPart = true)
            }
        } catch (e: CancellationException) {
            runCatching { work.deleteRecursively() }
            throw e
        } catch (t: Throwable) {
            AppLog.error("DL", "execute failed", t)
            throw mapError(t)
        }
        try {
            // If the user skipped/cancelled while yt-dlp was blocking, do
            // not publish the file as if the item had succeeded.
            currentCoroutineContext().ensureActive()
            val allowedExt = setOf("mp4", "m4v", "webm", "mkv", "3gp", "mp3", "m4a", "opus", "ogg", "oga", "wav", "flac")
            val produced = work.listFiles()
                ?.filter {
                    it.isFile && it.extension.lowercase() in allowedExt &&
                        it.canonicalFile.parentFile == work.canonicalFile
                }
                ?.maxByOrNull { it.length() }
            if (produced == null || produced.length() == 0L) {
                throw NazzelError(R.string.err_no_file, "no media file produced")
            }
            AppLog.add("DL", "produced bytes=" + produced.length())
            // Optional organised episode naming: the base is sanitised here
            // again, and the real produced extension is always kept.
            val wantedName = displayNameBase?.takeIf { it.isNotBlank() }?.let {
                sanitizeFileBase(it) + "." + produced.extension.lowercase()
            } ?: sourceTitle?.takeIf { it.isNotBlank() }?.let {
                readableFinalName(it, produced.name, produced.extension.lowercase())
            }
            val uri = publish(ctx, produced, q.audioOnly, displayName = wantedName)
            DownloadOutcome(
                wantedName?.substringBeforeLast('.') ?: produced.nameWithoutExtension,
                uri,
                produced.length()
            )
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private fun publish(ctx: Context, src: File, audio: Boolean, displayName: String? = null): Uri {
        val name = displayName ?: src.name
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
                    put(MediaStore.MediaColumns.RELATIVE_PATH, (if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/" + FOLDER)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(collection, values)
                    ?: throw NazzelError(R.string.err_save, "MediaStore insert returned null")
                try {
                    resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                        ?: throw NazzelError(R.string.err_save, "openOutputStream returned null")
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    if (resolver.update(uri, done, null, null) < 1) {
                        throw NazzelError(R.string.err_save, "MediaStore publish failed")
                    }
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
                AppLog.add("SAVE", "saved")
                uri
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
                if (!dir.exists() && !dir.mkdirs()) throw NazzelError(R.string.err_save, "cannot create " + dir)
                var dest = File(dir, name)
                if (dest.exists()) {
                    // Never overwrite an existing file on legacy storage.
                    val stem = name.substringBeforeLast('.', name)
                    val ext = name.substringAfterLast('.', "")
                    dest = File(dir, stem + "-" + System.currentTimeMillis() + if (ext.isEmpty()) "" else ".$ext")
                }
                src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
                AppLog.add("SAVE", "saved")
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
                val sel = "(" + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR " +
                    MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?) AND " +
                    MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,2)"
                val args = arrayOf(
                    Environment.DIRECTORY_MOVIES + "/" + FOLDER + "/%",
                    Environment.DIRECTORY_MUSIC + "/" + FOLDER + "/%"
                )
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
            lower.contains("tiktok") &&
                (lower.contains("unable to extract") ||
                    lower.contains("unexpected response") ||
                    lower.contains("impersonation") ||
                    lower.contains("webpage video data")) -> R.string.err_tiktok
            lower.contains("impersonation") -> R.string.err_extract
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
