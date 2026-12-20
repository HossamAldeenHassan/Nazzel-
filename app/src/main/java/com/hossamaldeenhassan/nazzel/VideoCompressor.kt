package com.hossamaldeenhassan.nazzel

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

enum class CompressPreset(val crf: Int, val mpeg4Quality: Int, val audioKbps: Int) {
    HIGH(23, 4, 128),
    BALANCED(28, 6, 96),
    SMALL(32, 8, 64)
}

data class CompressOptions(
    val preset: CompressPreset = CompressPreset.BALANCED,
    /** 0 keeps the source height; otherwise the output height is capped. */
    val maxHeight: Int = 720,
    /** Optional target size in megabytes. Null means quality-based encoding. */
    val targetMb: Double? = null
)

data class VideoProbe(
    val name: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int
)

data class CompressResult(
    val name: String,
    val uri: Uri,
    val beforeBytes: Long,
    val afterBytes: Long
)

/**
 * Local-only video compression through the bundled FFmpeg executable.
 *
 * Safety model: the picker hands us a content:// URI, never a user-typed
 * path. The video is copied into a generated file inside the app cache, every
 * FFmpeg argument is passed as a separate ProcessBuilder argument (no shell),
 * and the finished file is published as a new MediaStore entry. The original
 * file is never modified or deleted.
 */
object VideoCompressor {
    private const val MAX_INPUT_BYTES = 4L * 1024L * 1024L * 1024L
    private val allowedExtensions = setOf(
        "mp4", "m4v", "mov", "mkv", "webm", "3gp", "avi", "ts", "mts", "mpg", "mpeg"
    )

    suspend fun probe(ctx: Context, uri: Uri): VideoProbe = withContext(Dispatchers.IO) {
        if (uri.scheme != "content") {
            throw NazzelError(R.string.err_compress_input, "only content URIs are accepted")
        }
        val mime = ctx.contentResolver.getType(uri).orEmpty().lowercase()
        if (mime.isNotEmpty() && !mime.startsWith("video/") && mime != "application/octet-stream") {
            throw NazzelError(R.string.err_compress_input, "not a video: $mime")
        }
        var name = "video"
        var size = -1L
        runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)?.takeIf { it.isNotBlank() } ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        var durationMs = 0L
        var width = 0
        var height = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(ctx, uri)
            durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) {
                val tmp = width; width = height; height = tmp
            }
        } catch (t: Throwable) {
            AppLog.error("COMPRESS", "probe metadata failed", t)
        } finally {
            runCatching { retriever.release() }
        }
        VideoProbe(safeDisplayName(name), size, durationMs, width, height)
    }

    suspend fun compress(
        ctx: Context,
        uri: Uri,
        options: CompressOptions,
        onProgress: (Int) -> Unit
    ): CompressResult = withContext(Dispatchers.IO) {
        if (!BuildConfig.HAS_FFMPEG) {
            throw NazzelError(R.string.err_compress_unavailable, "slim build has no ffmpeg")
        }
        val info = probe(ctx, uri)
        if (info.sizeBytes > MAX_INPUT_BYTES) {
            throw NazzelError(R.string.err_compress_too_large, "input over 4 GB")
        }
        val targetBytes = options.targetMb?.let {
            if (it < 1.0 || it > 4096.0) {
                throw NazzelError(R.string.err_compress_target, "target out of range")
            }
            (it * 1024.0 * 1024.0).toLong()
        }
        if (targetBytes != null && info.durationMs <= 0L) {
            throw NazzelError(R.string.err_compress_target, "duration unknown")
        }

        Engine.ensureTools(ctx)
        val ffmpeg = File(Engine.ffmpegExecutable(ctx))
        if (!ffmpeg.isFile) {
            throw NazzelError(R.string.err_compress_unavailable, "ffmpeg executable missing")
        }

        val work = File(ctx.cacheDir, "compress/" + System.currentTimeMillis())
        if (!work.mkdirs()) {
            throw NazzelError(R.string.err_save, "cannot create compress work dir")
        }
        try {
            val ext = info.name.substringAfterLast('.', "").lowercase()
                .takeIf { it in allowedExtensions } ?: "mp4"
            val input = File(work, "input.$ext")
            val output = File(work, "output.mp4")
            checkInside(work, input)
            checkInside(work, output)

            onProgress(1)
            copyInput(ctx, uri, input) { copied ->
                val total = info.sizeBytes
                if (total > 0) onProgress(1 + (copied * 4L / total).toInt().coerceIn(0, 4))
            }
            val before = input.length()
            if (before <= 0L) throw NazzelError(R.string.err_compress_input, "empty input")
            if (before > MAX_INPUT_BYTES) {
                throw NazzelError(R.string.err_compress_too_large, "input over 4 GB")
            }
            val needed = before + min(targetBytes ?: before / 2, before) + 50L * 1024L * 1024L
            if (ctx.cacheDir.usableSpace in 1 until needed) {
                throw NazzelError(R.string.err_compress_space, "not enough free space")
            }

            val encoders = encoderList(ffmpeg)
            val videoEncoder = when {
                "libx264" in encoders -> "libx264"
                "mpeg4" in encoders -> "mpeg4"
                else -> throw NazzelError(
                    R.string.err_compress_unavailable, "no H.264/MPEG-4 encoder in bundled ffmpeg"
                )
            }
            val audioEncoder = if ("aac" in encoders) "aac" else "copy"
            AppLog.add(
                "COMPRESS",
                "start bytes=$before preset=${options.preset} height=${options.maxHeight} " +
                    "target=${targetBytes ?: 0} encoder=$videoEncoder"
            )

            val scale = if (options.maxHeight > 0) {
                "scale=-2:min(ih\\,${options.maxHeight}):flags=lanczos"
            } else {
                "scale=trunc(iw/2)*2:trunc(ih/2)*2"
            }

            if (targetBytes != null) {
                val durationSec = info.durationMs / 1000.0
                val totalKbps = (targetBytes * 8.0 / durationSec / 1000.0).toInt()
                val audioKbps = min(options.preset.audioKbps, max(32, totalKbps / 8))
                val videoKbps = totalKbps - audioKbps
                if (videoKbps < 80) {
                    throw NazzelError(R.string.err_compress_target, "target too small for duration")
                }
                // Two passes so the final size lands close to the target.
                runFfmpeg(
                    ffmpeg,
                    baseArgs(input, scale, videoEncoder, options) + listOf(
                        "-b:v", "${videoKbps}k",
                        "-maxrate", "${videoKbps}k",
                        "-bufsize", "${videoKbps * 2}k",
                        "-pass", "1",
                        "-passlogfile", File(work, "pass").absolutePath,
                        "-an", "-f", "null", "/dev/null"
                    ),
                    info.durationMs
                ) { pct -> onProgress(5 + pct * 45 / 100) }
                runFfmpeg(
                    ffmpeg,
                    baseArgs(input, scale, videoEncoder, options) + listOf(
                        "-b:v", "${videoKbps}k",
                        "-maxrate", "${videoKbps}k",
                        "-bufsize", "${videoKbps * 2}k",
                        "-pass", "2",
                        "-passlogfile", File(work, "pass").absolutePath
                    ) + audioArgs(audioEncoder, audioKbps) + listOf(
                        "-movflags", "+faststart", output.absolutePath
                    ),
                    info.durationMs
                ) { pct -> onProgress(50 + pct * 45 / 100) }
            } else {
                val qualityArgs = if (videoEncoder == "libx264") {
                    listOf("-crf", options.preset.crf.toString())
                } else {
                    listOf("-q:v", options.preset.mpeg4Quality.toString())
                }
                runFfmpeg(
                    ffmpeg,
                    baseArgs(input, scale, videoEncoder, options) + qualityArgs +
                        audioArgs(audioEncoder, options.preset.audioKbps) + listOf(
                            "-movflags", "+faststart", output.absolutePath
                        ),
                    info.durationMs
                ) { pct -> onProgress(5 + pct * 90 / 100) }
            }

            ensureActive()
            if (!output.isFile || output.length() <= 0L) {
                throw NazzelError(R.string.err_compress_failed, "ffmpeg produced no output")
            }
            onProgress(97)
            val displayName = outputDisplayName(info.name)
            val published = Engine.publishCompressed(ctx, output, displayName)
            onProgress(100)
            AppLog.add("COMPRESS", "done before=$before after=${output.length()}")
            CompressResult(displayName, published, before, output.length())
        } catch (e: CancellationException) {
            AppLog.add("COMPRESS", "cancelled")
            throw e
        } catch (e: NazzelError) {
            throw e
        } catch (t: Throwable) {
            AppLog.error("COMPRESS", "failed", t)
            throw NazzelError(R.string.err_compress_failed, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private fun baseArgs(
        input: File,
        scale: String,
        videoEncoder: String,
        options: CompressOptions
    ): List<String> {
        val args = mutableListOf(
            "-hide_banner", "-nostdin", "-y",
            "-i", input.absolutePath,
            "-map", "0:v:0",
            "-map", "0:a?",
            "-map_metadata", "-1",
            "-vf", scale,
            "-c:v", videoEncoder,
            "-pix_fmt", "yuv420p",
            "-threads", "0"
        )
        if (videoEncoder == "libx264") {
            args += listOf("-preset", "veryfast", "-profile:v", "high")
        }
        return args
    }

    private fun audioArgs(encoder: String, kbps: Int): List<String> =
        if (encoder == "copy") listOf("-c:a", "copy")
        else listOf("-c:a", encoder, "-b:a", "${kbps}k", "-ac", "2")

    private suspend fun copyInput(
        ctx: Context,
        uri: Uri,
        dest: File,
        onCopied: (Long) -> Unit
    ) {
        val input = ctx.contentResolver.openInputStream(uri)
            ?: throw NazzelError(R.string.err_compress_input, "cannot open selected video")
        input.use { stream ->
            dest.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buffer)
                    if (read < 0) break
                    copied += read
                    if (copied > MAX_INPUT_BYTES) {
                        throw NazzelError(R.string.err_compress_too_large, "input over 4 GB")
                    }
                    out.write(buffer, 0, read)
                    onCopied(copied)
                }
            }
        }
    }

    private suspend fun encoderList(ffmpeg: File): Set<String> {
        val out = runProcess(listOf(ffmpeg.absolutePath, "-hide_banner", "-encoders")) { }.second
        return out.lineSequence()
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2 && parts[0].length == 6) parts[1] else null
            }
            .toSet()
    }

    private suspend fun runFfmpeg(
        ffmpeg: File,
        args: List<String>,
        durationMs: Long,
        onProgress: (Int) -> Unit
    ) {
        val tail = ArrayDeque<String>()
        val exit = runProcess(
            listOf(ffmpeg.absolutePath, "-progress", "pipe:1", "-nostats") + args
        ) { line ->
            if (tail.size >= 24) tail.removeFirst()
            tail.addLast(line)
            val us = Regex("out_time_(?:us|ms)=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull()
            if (us != null && durationMs > 0) {
                val pct = (us / 1000L * 100L / durationMs).toInt().coerceIn(0, 100)
                onProgress(pct)
            }
        }.first
        if (exit != 0) {
            val detail = tail.joinToString("\n")
                .replace(Regex("/data/[^\\s]+"), "<path>")
                .takeLast(600)
            throw NazzelError(R.string.err_compress_failed, detail.ifBlank { "ffmpeg exit $exit" })
        }
        onProgress(100)
    }

    /**
     * Runs a process without a shell. Cancelling the coroutine destroys the
     * process, so the UI cancel button really stops FFmpeg.
     */
    private suspend fun runProcess(
        command: List<String>,
        onLine: (String) -> Unit
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { process.destroy() }
        }
        try {
            val output = StringBuilder()
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    ensureActive()
                    if (output.length < 200_000) output.append(line).append('\n')
                    onLine(line)
                }
            }
            val exit = process.waitFor()
            ensureActive()
            exit to output.toString()
        } finally {
            cancelHandle?.dispose()
            if (process.isAlive) runCatching { process.destroy() }
        }
    }

    private fun checkInside(work: File, file: File) {
        val parent = file.canonicalFile.parentFile
        if (parent == null || parent != work.canonicalFile) {
            throw NazzelError(R.string.err_compress_input, "unsafe work path")
        }
    }

    private fun safeDisplayName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
        return cleaned.ifBlank { "video" }.take(90)
    }

    private fun outputDisplayName(sourceName: String): String {
        val base = sourceName.substringBeforeLast('.', sourceName)
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim().trim('.')
            .take(60)
            .ifBlank { "video" }
        return "$base-compressed.mp4"
    }
}
