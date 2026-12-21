package com.hossamaldeenhassan.nazzel

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class CompressPreset(val bitsPerPixel: Double, val audioKbps: Int) {
    HIGH(0.14, 128),
    BALANCED(0.09, 96),
    SMALL(0.055, 64)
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
 * Local-only video compression through Android MediaCodec (Media3
 * Transformer), outputting H.264 video and AAC audio in MP4. The FFmpeg
 * build bundled for yt-dlp has no H.264/MPEG-4 encoder, so compression must
 * not depend on it.
 *
 * Safety model: the picker hands us a content:// URI, never a user-typed
 * path. The video is copied into a generated file inside the app cache and
 * the finished file is published as a new MediaStore entry. The original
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

        val work = File(ctx.cacheDir, "compress/" + System.currentTimeMillis())
        if (!work.mkdirs()) {
            throw NazzelError(R.string.err_save, "cannot create compress work dir")
        }
        try {
            val ext = info.name.substringAfterLast('.', "").lowercase()
                .takeIf { it in allowedExtensions } ?: "mp4"
            val output = File(work, "output.mp4")
            checkInside(work, output)
            // Fast path: feed the picked content:// URI straight to
            // MediaCodec instead of copying a 150MB episode into cache
            // first. Copying was pure delay and storage churn; the
            // original is only read, never modified.
            onProgress(1)
            val before = if (info.sizeBytes > 0) info.sizeBytes else {
                val input = File(work, "input.$ext")
                checkInside(work, input)
                copyInput(ctx, uri, input) { }
                input.length()
            }
            if (before <= 0L) throw NazzelError(R.string.err_compress_input, "empty input")
            if (before > MAX_INPUT_BYTES) {
                throw NazzelError(R.string.err_compress_too_large, "input over 4 GB")
            }
            val needed = before + min(targetBytes ?: before / 2, before) + 50L * 1024L * 1024L
            if (ctx.cacheDir.usableSpace in 1 until needed) {
                throw NazzelError(R.string.err_compress_space, "not enough free space")
            }

            val audioKbps: Int
            val videoBitrate: Int
            if (targetBytes != null) {
                val durationSec = info.durationMs / 1000.0
                val totalKbps = (targetBytes * 8.0 / durationSec / 1000.0).toInt()
                audioKbps = min(options.preset.audioKbps, max(32, totalKbps / 8))
                val videoKbps = totalKbps - audioKbps
                if (videoKbps < 80) {
                    throw NazzelError(R.string.err_compress_target, "target too small for duration")
                }
                videoBitrate = videoKbps * 1000
            } else {
                audioKbps = options.preset.audioKbps
                videoBitrate = presetVideoBitrate(info, options, before)
            }
            AppLog.add(
                "COMPRESS",
                "start bytes=$before preset=${options.preset} height=${options.maxHeight} " +
                    "target=${targetBytes ?: 0} encoder=MediaCodec/H.264 hardware directUri=true " +
                    "videoBitrate=$videoBitrate audioKbps=$audioKbps"
            )
            try {
                runTransformer(ctx, uri, output, info, options, videoBitrate, audioKbps, safeFallback = false) { pct ->
                    onProgress(5 + pct * 90 / 100)
                }
            } catch (first: NazzelError) {
                if (first.msgRes != R.string.err_compress_failed) throw first
                // One safe retry: 16-aligned dimensions and the encoder's
                // own default settings. Some hardware encoders reject the
                // requested bitrate/dimensions but accept their defaults.
                AppLog.add("COMPRESS", "retrying with safe encoder settings")
                runCatching { output.delete() }
                try {
                    runTransformer(ctx, uri, output, info, options, videoBitrate, audioKbps, safeFallback = true) { pct ->
                        onProgress(5 + pct * 90 / 100)
                    }
                } catch (second: NazzelError) {
                    throw NazzelError(
                        R.string.err_compress_failed,
                        "attempt1: " + first.detail + "\nattempt2(safe): " + second.detail
                    )
                }
            }

            ensureActive()
            if (!output.isFile || output.length() <= 0L) {
                throw NazzelError(R.string.err_compress_failed, "MediaCodec produced no output")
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

    /**
     * Output dimensions for a "360p"-style choice. The number caps the
     * SHORT side, so a 720x1280 portrait video at 360p becomes 360x640,
     * not 202x360. The old literal-height reading produced a ~202px-wide
     * frame that hardware H.264 encoders can reject outright.
     */
    private fun outputSize(info: VideoProbe, options: CompressOptions, align16: Boolean = false): Pair<Int, Int> {
        if (info.width <= 0 || info.height <= 0) {
            val h = if (options.maxHeight > 0) options.maxHeight else 720
            return (h * 16 / 9) to h
        }
        val shortSide = min(info.width, info.height)
        val scale = if (options.maxHeight > 0) {
            min(1.0, options.maxHeight.toDouble() / shortSide)
        } else 1.0
        fun align(value: Double): Int = if (align16) {
            max(16, (value.toInt() / 16) * 16)
        } else {
            max(2, (value / 2.0).toInt() * 2)
        }
        return align(info.width * scale) to align(info.height * scale)
    }

    private fun presetVideoBitrate(info: VideoProbe, options: CompressOptions, sourceBytes: Long): Int {
        val (outputWidth, outputHeight) = outputSize(info, options)
        // 30 fps is a planning assumption only; MediaCodec still encodes the
        // source frame rate. Bits-per-pixel keeps the three presets apart at
        // every resolution instead of using one fixed bitrate for all videos.
        var bitrate = (outputWidth.toDouble() * outputHeight * 30.0 *
            options.preset.bitsPerPixel).toInt()
        if (info.durationMs > 0 && sourceBytes > 0) {
            val sourceTotalBitrate = sourceBytes * 8.0 * 1000.0 / info.durationMs
            val sourceVideoBitrate = max(80_000.0, sourceTotalBitrate - options.preset.audioKbps * 1000.0)
            val capFactor = when (options.preset) {
                CompressPreset.HIGH -> 0.7
                CompressPreset.BALANCED -> 0.55
                CompressPreset.SMALL -> 0.3
            }
            bitrate = min(bitrate, (sourceVideoBitrate * capFactor).toInt())
        }
        val resolutionCap = when {
            options.maxHeight in 1..360 -> 650_000
            options.maxHeight in 361..480 -> 1_000_000
            options.maxHeight in 481..720 -> 2_000_000
            else -> 4_000_000
        }
        val resolutionCapFactor = when (options.preset) {
            CompressPreset.HIGH -> 0.85
            CompressPreset.BALANCED -> 0.5
            CompressPreset.SMALL -> 0.3
        }
        return min(bitrate, (resolutionCap * resolutionCapFactor).toInt())
            .coerceIn(80_000, 20_000_000)
    }

    @OptIn(UnstableApi::class)
    private suspend fun runTransformer(
        ctx: Context,
        input: Uri,
        output: File,
        info: VideoProbe,
        options: CompressOptions,
        videoBitrate: Int,
        audioKbps: Int,
        safeFallback: Boolean,
        onProgress: (Int) -> Unit
    ) = suspendCancellableCoroutine<Unit> { continuation ->
        val handler = Handler(Looper.getMainLooper())
        var transformer: Transformer? = null
        var progressRunnable: Runnable? = null
        fun stopPolling() {
            progressRunnable?.let { handler.removeCallbacks(it) }
            progressRunnable = null
        }
        continuation.invokeOnCancellation {
            handler.post {
                stopPolling()
                runCatching { transformer?.cancel() }
            }
        }
        handler.post {
            if (!continuation.isActive) return@post
            try {
                val encoderBuilder = DefaultEncoderFactory.Builder(ctx.applicationContext)
                    .setEnableFallback(true)
                if (!safeFallback) {
                    encoderBuilder
                        .setRequestedVideoEncoderSettings(
                            VideoEncoderSettings.Builder().setBitrate(videoBitrate).build()
                        )
                        .setRequestedAudioEncoderSettings(
                            AudioEncoderSettings.Builder().setBitrate(audioKbps * 1000).build()
                        )
                }
                val encoderFactory = encoderBuilder.build()
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) {
                        stopPolling()
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        result: ExportResult,
                        exception: ExportException
                    ) {
                        stopPolling()
                        AppLog.error("COMPRESS", "MediaCodec export failed", exception)
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                NazzelError(
                                    R.string.err_compress_failed,
                                    exportDetail(exception, info, options, videoBitrate, audioKbps, safeFallback)
                                )
                            )
                        }
                    }
                }
                val built = Transformer.Builder(ctx.applicationContext)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setEncoderFactory(encoderFactory)
                    .addListener(listener)
                    .build()
                transformer = built
                val (outputWidth, outputHeight) = outputSize(info, options, align16 = safeFallback)
                val itemBuilder = EditedMediaItem.Builder(
                    MediaItem.fromUri(input)
                )
                // Presentation also forces a real transcode at the chosen
                // bitrate instead of a same-codec transmux.
                val presentation = if (safeFallback) {
                    Presentation.createForWidthAndHeight(
                        outputWidth, outputHeight, Presentation.LAYOUT_SCALE_TO_FIT
                    )
                } else {
                    Presentation.createForHeight(outputHeight)
                }
                itemBuilder.setEffects(Effects(emptyList(), listOf(presentation)))
                // Cap at 30fps in fast/balanced modes: 60fps sources are
                // the main reason a 480p transcode crawls on phones.
                if (options.preset != CompressPreset.SMALL) {
                    runCatching { itemBuilder.setFrameRate(30) }
                }
                built.start(itemBuilder.build(), output.absolutePath)
                val holder = ProgressHolder()
                progressRunnable = object : Runnable {
                    override fun run() {
                        if (!continuation.isActive) return
                        val state = runCatching { built.getProgress(holder) }.getOrNull()
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(holder.progress.coerceIn(0, 100))
                        }
                        handler.postDelayed(this, 500L)
                    }
                }
                handler.postDelayed(progressRunnable!!, 500L)
            } catch (t: Throwable) {
                stopPolling()
                AppLog.error("COMPRESS", "MediaCodec export start failed", t)
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        NazzelError(
                            R.string.err_compress_failed,
                            exportDetail(t, info, options, videoBitrate, audioKbps, safeFallback)
                        )
                    )
                }
            }
        }
    }

    /** Real, copyable failure reason instead of a bare "compression failed". */
    private fun exportDetail(
        t: Throwable,
        info: VideoProbe,
        options: CompressOptions,
        videoBitrate: Int,
        audioKbps: Int,
        safeFallback: Boolean
    ): String {
        val (outW, outH) = outputSize(info, options, align16 = safeFallback)
        val sb = StringBuilder()
        sb.append("input=").append(info.width).append('x').append(info.height)
            .append(" durationMs=").append(info.durationMs)
            .append(" preset=").append(options.preset)
            .append(" choice=").append(options.maxHeight).append('p')
            .append(" output=").append(outW).append('x').append(outH)
            .append(" videoBitrate=").append(videoBitrate)
            .append(" audioKbps=").append(audioKbps)
            .append(" safeFallback=").append(safeFallback)
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            sb.append("\n").append(cur.javaClass.name)
            if (cur is ExportException) {
                sb.append(" code=").append(cur.errorCode)
                    .append(" (").append(cur.errorCodeName).append(')')
                cur.codecInfo?.let { sb.append(" codec=").append(it) }
            }
            cur.message?.takeIf { it.isNotBlank() }?.let { sb.append(": ").append(it) }
            cur = cur.cause
            depth++
        }
        return sb.toString()
    }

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
