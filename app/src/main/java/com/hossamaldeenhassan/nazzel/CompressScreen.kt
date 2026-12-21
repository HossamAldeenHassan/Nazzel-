package com.hossamaldeenhassan.nazzel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun compressHumanSize(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / 1073741824.0)
    bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1048576.0)
    else -> String.format("%.0f KB", bytes / 1024.0)
}

private fun normalizeDigits(raw: String): String = raw.map { c ->
    when (c) {
        in '٠'..'٩' -> ('0' + (c - '٠'))
        '٫' -> '.'
        ',' -> '.'
        else -> c
    }
}.joinToString("")

/**
 * Rejects Telegram links that cannot work without an account: private
 * channels/groups (t.me/c/...), invite links (t.me/+..., t.me/joinchat/...).
 * Public post links (t.me/<channel>/<id>) pass through to yt-dlp, which
 * decides whether it can extract the video.
 */
private fun rejectPrivateTelegram(url: String) {
    val uri = Uri.parse(url)
    val host = uri.host?.lowercase().orEmpty()
    if (host == "t.me" || host == "telegram.me" || host == "telegram.dog") {
        val segments = uri.pathSegments
        val first = segments.firstOrNull().orEmpty()
        if (first == "c" || first == "joinchat" || first.startsWith("+")) {
            throw NazzelError(R.string.err_telegram_private, "private telegram link")
        }
    }
}

@Composable
fun CompressCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dl by DownloadBus.state.collectAsState()

    var sourceMode by rememberSaveable { mutableIntStateOf(0) } // 0 file, 1 public link
    var link by rememberSaveable { mutableStateOf("") }
    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var probe by remember { mutableStateOf<VideoProbe?>(null) }
    var presetIndex by rememberSaveable { mutableIntStateOf(1) }
    var heightIndex by rememberSaveable { mutableIntStateOf(1) }
    var targetText by rememberSaveable { mutableStateOf("") }

    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var stage by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<CompressResult?>(null) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    val presets = listOf(
        CompressPreset.HIGH to R.string.compress_preset_high,
        CompressPreset.BALANCED to R.string.compress_preset_balanced,
        CompressPreset.SMALL to R.string.compress_preset_small
    )
    val heights = listOf(
        0 to R.string.compress_height_original,
        720 to R.string.compress_height_720,
        480 to R.string.compress_height_480,
        360 to R.string.compress_height_360
    )

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedUri = uri
            probe = null
            result = null
            errorRes = null
            errorDetail = null
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            scope.launch {
                try {
                    probe = VideoCompressor.probe(ctx, uri)
                } catch (e: NazzelError) {
                    errorRes = e.msgRes
                    errorDetail = e.detail
                } catch (t: Throwable) {
                    errorRes = R.string.err_compress_input
                    errorDetail = null
                }
            }
        }
    }

    fun options(): CompressOptions {
        val target = normalizeDigits(targetText).trim().toDoubleOrNull()
        return CompressOptions(
            preset = presets[presetIndex].first,
            maxHeight = heights[heightIndex].first,
            targetMb = target
        )
    }

    fun start() {
        if (running) return
        val opts = options()
        if (targetText.isNotBlank() && opts.targetMb == null) {
            errorRes = R.string.err_compress_target
            errorDetail = null
            return
        }
        running = true
        progress = 0
        result = null
        errorRes = null
        errorDetail = null
        job = scope.launch {
            try {
                val uri: Uri
                val progressBase: Int
                if (sourceMode == 1) {
                    // Public link first: download it, then compress the copy.
                    val url = Engine.validateUrl(link)
                    rejectPrivateTelegram(url)
                    stage = ctx.getString(R.string.compress_stage_check_link)
                    progress = 2
                    // Fetch first so unsupported / login-only links fail with
                    // an honest message before any download starts.
                    Engine.fetch(ctx, url)
                    val beforeUris = Engine.listPlayables(ctx).map { it.uri.toString() }.toSet()
                    stage = ctx.getString(R.string.compress_stage_download)
                    val initialState = DownloadBus.state.value
                    DownloadService.start(ctx, url, opts.maxHeight, false)
                    var doneName: String? = null
                    var sawRunning = false
                    var waitedMs = 0L
                    while (true) {
                        delay(500)
                        waitedMs += 500
                        val st = DownloadBus.state.value
                        if (st.running) {
                            sawRunning = true
                            progress = 5 + st.progress * 40 / 100
                        } else if (sawRunning && st.errorRes != null) {
                            throw NazzelError(st.errorRes, st.errorDetail ?: "")
                        } else if (sawRunning && st.doneName != null) {
                            doneName = st.doneName
                            break
                        } else if (!sawRunning && waitedMs > 15_000 && st == initialState) {
                            throw NazzelError(R.string.err_generic, "download service did not start")
                        }
                    }
                    val finishedName = doneName
                    val downloaded = Engine.listPlayables(ctx).firstOrNull {
                        it.isVideo && it.uri.toString() !in beforeUris &&
                            (finishedName == null || it.name.startsWith(finishedName))
                    } ?: Engine.listPlayables(ctx).firstOrNull {
                        it.isVideo && finishedName != null && it.name.startsWith(finishedName)
                    } ?: throw NazzelError(R.string.err_no_file, "downloaded file not found")
                    uri = downloaded.uri
                    progressBase = 45
                } else {
                    uri = selectedUri
                        ?: throw NazzelError(R.string.err_compress_pick_first, "no file picked")
                    progressBase = 0
                }
                stage = ctx.getString(R.string.compress_stage_compress)
                val span = 100 - progressBase
                result = VideoCompressor.compress(ctx, uri, opts) { pct ->
                    progress = progressBase + pct * span / 100
                }
                stage = ctx.getString(R.string.compress_done)
            } catch (e: CancellationException) {
                if (sourceMode == 1) DownloadService.cancel(ctx)
                stage = ctx.getString(R.string.compress_cancelled)
            } catch (e: NazzelError) {
                errorRes = e.msgRes
                errorDetail = e.detail
            } catch (t: Throwable) {
                errorRes = R.string.err_compress_failed
                errorDetail = t.javaClass.name + ": " + (t.message ?: "")
            } finally {
                running = false
                job = null
            }
        }
    }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.tools_compress),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                stringResource(R.string.compress_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = sourceMode == 0,
                    onClick = { if (!running) sourceMode = 0 },
                    label = { Text(stringResource(R.string.compress_source_file)) }
                )
                FilterChip(
                    selected = sourceMode == 1,
                    onClick = { if (!running) sourceMode = 1 },
                    label = { Text(stringResource(R.string.compress_source_link)) }
                )
            }

            if (sourceMode == 0) {
                OutlinedButton(
                    onClick = { picker.launch(arrayOf("video/*")) },
                    enabled = !running
                ) {
                    Text(stringResource(R.string.compress_pick))
                }
                val p = probe
                if (p != null) {
                    Text(
                        p.name,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val dims = if (p.width > 0 && p.height > 0) " • ${p.width}×${p.height}" else ""
                    val dur = if (p.durationMs > 0) {
                        val sec = p.durationMs / 1000
                        " • %d:%02d".format(sec / 60, sec % 60)
                    } else ""
                    Text(
                        stringResource(R.string.compress_before) + ": " +
                            compressHumanSize(p.sizeBytes) + dims + dur,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text(stringResource(R.string.compress_link_hint)) },
                    singleLine = false,
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    stringResource(R.string.compress_link_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                stringResource(R.string.compress_quality),
                style = MaterialTheme.typography.labelLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.forEachIndexed { i, (_, res) ->
                    FilterChip(
                        selected = presetIndex == i,
                        onClick = { if (!running) presetIndex = i },
                        label = { Text(stringResource(res)) }
                    )
                }
            }

            Text(
                stringResource(R.string.compress_resolution),
                style = MaterialTheme.typography.labelLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                heights.forEachIndexed { i, (_, res) ->
                    FilterChip(
                        selected = heightIndex == i,
                        onClick = { if (!running) heightIndex = i },
                        label = { Text(stringResource(res)) }
                    )
                }
            }

            OutlinedTextField(
                value = targetText,
                onValueChange = { targetText = it },
                label = { Text(stringResource(R.string.compress_target_hint)) },
                singleLine = true,
                enabled = !running,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )

            if (running) {
                Text(
                    stage + " " + progress + "%",
                    style = MaterialTheme.typography.bodyMedium
                )
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = { job?.cancel() }) {
                    Text(stringResource(R.string.action_cancel))
                }
            } else {
                Button(
                    onClick = { start() },
                    enabled = !dl.running &&
                        (sourceMode == 1 && link.isNotBlank() ||
                            sourceMode == 0 && selectedUri != null)
                ) {
                    Text(
                        stringResource(
                            if (sourceMode == 1) R.string.compress_start_link
                            else R.string.compress_start
                        )
                    )
                }
                if (dl.running) {
                    Text(
                        stringResource(R.string.compress_wait_download),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val r = result
            if (r != null && !running) {
                val saved: Long = if (r.beforeBytes > 0) {
                    (100L - r.afterBytes * 100L / r.beforeBytes).coerceIn(-999L, 100L)
                } else 0L
                Text(
                    stringResource(R.string.compress_done) + " — " + r.name,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.compress_before) + ": " + compressHumanSize(r.beforeBytes) +
                        "  ←  " + stringResource(R.string.compress_after) + ": " +
                        compressHumanSize(r.afterBytes) +
                        if (saved > 0) "  (" + stringResource(R.string.compress_saved, saved) + ")" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    stringResource(R.string.compress_saved_place),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (errorRes != null) {
                Text(
                    stringResource(errorRes!!),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
                val detail = errorDetail
                if (!detail.isNullOrBlank()) {
                    Text(
                        stringResource(R.string.compress_error_detail),
                        style = MaterialTheme.typography.labelLarge
                    )
                    SelectionContainer {
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("nazzel-error", detail))
                    }) { Text(stringResource(R.string.action_copy_error)) }
                }
            }
        }
    }
}
