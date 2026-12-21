package com.hossamaldeenhassan.nazzel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun compressHumanSize(bytes: Long): String =
    humanSize(bytes).ifBlank { "—" }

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

private data class CompressItem(
    val uri: Uri?,
    val name: String,
    val sizeBytes: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L,
    val status: String = "ready", // ready/running/done/failed/skipped/cancelled
    val progress: Int = 0,
    val beforeBytes: Long = 0L,
    val afterBytes: Long = 0L,
    val errorRes: Int? = null,
    val errorDetail: String? = null,
    val duplicate: Boolean = false,
    val etaSeconds: Long? = null,
    val elapsedSeconds: Long = 0,
    val speedX: Double? = null
)

@Composable
fun CompressCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lang by Prefs.language.collectAsState()
    val arabic = lang == "ar"
    fun step(n: Int) = if (arabic) listOf("١", "٢", "٣")[n - 1] else n.toString()
    val dl by DownloadBus.state.collectAsState()

    var sourceMode by rememberSaveable { mutableIntStateOf(0) } // 0 files, 1 public link
    var link by rememberSaveable { mutableStateOf("") }
    var items by remember { mutableStateOf<List<CompressItem>>(emptyList()) }
    var presetIndex by rememberSaveable { mutableIntStateOf(0) } // سريع افتراضيًا
    var heightIndex by rememberSaveable { mutableIntStateOf(1) }
    var targetText by rememberSaveable { mutableStateOf("") }
    var skipDuplicates by rememberSaveable { mutableStateOf(true) }

    var running by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf("") }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var currentItemJob by remember { mutableStateOf<Job?>(null) }
    var cancelAll by remember { mutableStateOf(false) }
    var pauseRequested by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var finishedRun by remember { mutableStateOf(false) }

    // Queue persistence: survive close/reopen. URIs are persistable grants.
    LaunchedEffect(Unit) {
        if (items.isEmpty()) {
            val prefs = ctx.getSharedPreferences("nazzel-queue", Context.MODE_PRIVATE)
            val saved = prefs.getString("compress-items", "").orEmpty()
            if (saved.isNotBlank()) {
                items = saved.lines().mapNotNull { line ->
                    val parts = line.split("\t")
                    if (parts.size < 3) null else CompressItem(
                        uri = Uri.parse(parts[0]), name = parts[1],
                        sizeBytes = parts[2].toLongOrNull() ?: 0L,
                        status = if (parts.getOrNull(3) == "done") "done" else "paused"
                    )
                }
                if (items.isNotEmpty()) paused = true
            }
        }
    }
    LaunchedEffect(items) {
        if (items.isNotEmpty()) {
            val text = items.filter { it.uri != null }.joinToString("\n") {
                it.uri.toString() + "\t" + it.name.replace("\t", " ") + "\t" + it.sizeBytes + "\t" + it.status
            }
            ctx.getSharedPreferences("nazzel-queue", Context.MODE_PRIVATE)
                .edit().putString("compress-items", text).apply()
        }
    }

    val presets = listOf(
        Triple(CompressPreset.HIGH, R.string.compress_preset_high, R.string.compress_preset_high_note),
        Triple(CompressPreset.BALANCED, R.string.compress_preset_balanced, R.string.compress_preset_balanced_note),
        Triple(CompressPreset.SMALL, R.string.compress_preset_small, R.string.compress_preset_small_note)
    )
    val heights = listOf(
        0 to R.string.compress_height_original,
        720 to R.string.compress_height_720,
        480 to R.string.compress_height_480,
        360 to R.string.compress_height_360
    )

    fun updateItem(index: Int, transform: (CompressItem) -> CompressItem) {
        items = items.mapIndexed { i, item -> if (i == index) transform(item) else item }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            errorRes = null
            errorDetail = null
            finishedRun = false
            uris.forEach { uri ->
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            scope.launch {
                val existing = withContext(Dispatchers.IO) { Engine.listPlayables(ctx) }
                val existingNames = existing.map { normalizeTitle(it.name) }.toSet()
                val picked = ArrayList<CompressItem>()
                val seenPairs = items.map { it.name to it.sizeBytes }.toMutableList()
                for (uri in uris) {
                    try {
                        val probe = VideoCompressor.probe(ctx, uri)
                        val base = probe.name.substringBeforeLast('.', probe.name)
                        val compressedExists =
                            normalizeTitle("$base-compressed.mp4") in existingNames
                        val dupInSelection =
                            duplicateOf(probe.name, probe.sizeBytes, seenPairs) != null
                        picked += CompressItem(
                            uri = uri, name = probe.name, sizeBytes = probe.sizeBytes,
                            width = probe.width, height = probe.height,
                            durationMs = probe.durationMs,
                            duplicate = compressedExists || dupInSelection
                        )
                        seenPairs += probe.name to probe.sizeBytes
                    } catch (e: NazzelError) {
                        picked += CompressItem(
                            uri = uri, name = uri.lastPathSegment ?: "video",
                            status = "failed", errorRes = e.msgRes, errorDetail = e.detail
                        )
                    } catch (t: Throwable) {
                        picked += CompressItem(
                            uri = uri, name = uri.lastPathSegment ?: "video",
                            status = "failed", errorRes = R.string.err_compress_input
                        )
                    }
                }
                items = items + picked
            }
        }
    }

    fun options(): CompressOptions {
        val target = normalizeDigitsInput(targetText).trim().toDoubleOrNull()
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
        finishedRun = false
        cancelAll = false
        pauseRequested = false
        paused = false
        errorRes = null
        errorDetail = null
        job = scope.launch {
            try {
                if (sourceMode == 1) {
                    // Public link first: download it, then compress the copy.
                    val url = Engine.validateUrl(link)
                    rejectPrivateTelegram(url)
                    stage = ctx.getString(R.string.compress_stage_check_link)
                    Engine.fetch(ctx, url)
                    val beforeUris = Engine.listPlayables(ctx).map { it.uri.toString() }.toSet()
                    stage = ctx.getString(R.string.compress_stage_download)
                    DownloadService.start(ctx, url, opts.maxHeight, false)
                    var doneName: String? = null
                    var sawRunning = false
                    var waitedMs = 0L
                    val initialState = DownloadBus.state.value
                    while (true) {
                        delay(500)
                        waitedMs += 500
                        val st = DownloadBus.state.value
                        if (st.running) {
                            sawRunning = true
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
                    items = listOf(
                        CompressItem(
                            uri = downloaded.uri, name = downloaded.name,
                            sizeBytes = downloaded.sizeBytes, status = "ready"
                        )
                    )
                }

                // Batch: one quality for all, one after another, a failure
                // is marked and skipped, never fatal to the rest.
                val total = items.size
                for (index in 0 until total) {
                    if (cancelAll) {
                        updateItem(index) {
                            if (it.status == "ready") it.copy(status = "cancelled") else it
                        }
                        continue
                    }
                    val item = items.getOrNull(index) ?: continue
                    if (item.status == "failed" || item.status == "done" || item.uri == null) continue
                    if (pauseRequested) {
                        updateItem(index) { it.copy(status = "paused") }
                        paused = true
                        break
                    }
                    if (skipDuplicates && item.duplicate) {
                        updateItem(index) { it.copy(status = "skipped") }
                        HistoryStore.add(
                            "compress", item.name, "duplicate skipped",
                            item.sizeBytes, "skipped"
                        )
                        continue
                    }
                    stage = ctx.getString(R.string.compress_stage_compress) +
                        " " + (index + 1) + "/" + total
                    updateItem(index) { it.copy(status = "running", progress = 0, etaSeconds = null) }
                    val itemStartedAt = System.currentTimeMillis()
                    val itemJob = launch {
                        try {
                            val result = VideoCompressor.compress(ctx, item.uri, opts) { pct ->
                                val elapsed = (System.currentTimeMillis() - itemStartedAt) / 1000
                                val eta = if (pct in 3..99 && elapsed > 2) elapsed * (100 - pct) / pct else null
                                val speed = if (elapsed > 2 && item.durationMs > 0) (item.durationMs / 1000.0 * pct / 100.0) / elapsed else null
                                updateItem(index) { it.copy(progress = pct, etaSeconds = eta, elapsedSeconds = elapsed, speedX = speed) }
                            }
                            updateItem(index) {
                                it.copy(
                                    status = "done", progress = 100,
                                    name = result.name,
                                    beforeBytes = result.beforeBytes,
                                    afterBytes = result.afterBytes
                                )
                            }
                            HistoryStore.add(
                                "compress", result.name,
                                compressHumanSize(result.beforeBytes) + " -> " +
                                    compressHumanSize(result.afterBytes),
                                result.afterBytes, "done"
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: NazzelError) {
                            updateItem(index) {
                                it.copy(
                                    status = "failed",
                                    errorRes = e.msgRes, errorDetail = e.detail
                                )
                            }
                            HistoryStore.add(
                                "compress", item.name, "failed",
                                item.sizeBytes, "failed"
                            )
                        } catch (t: Throwable) {
                            updateItem(index) {
                                it.copy(
                                    status = "failed",
                                    errorRes = R.string.err_compress_failed,
                                    errorDetail = t.javaClass.name + ": " + (t.message ?: "")
                                )
                            }
                            HistoryStore.add(
                                "compress", item.name, "failed",
                                item.sizeBytes, "failed"
                            )
                        }
                    }
                    currentItemJob = itemJob
                    try {
                        itemJob.join()
                    } catch (e: CancellationException) {
                        throw e
                    }
                    if (itemJob.isCancelled) {
                        val status = if (pauseRequested) "paused" else if (cancelAll) "cancelled" else "skipped"
                        if (pauseRequested) paused = true
                        updateItem(index) { it.copy(status = status) }
                        HistoryStore.add(
                            "compress", item.name, status, item.sizeBytes, status
                        )
                    }
                }
                stage = ctx.getString(R.string.compress_done)
            } catch (e: CancellationException) {
                if (sourceMode == 1) DownloadService.cancel(ctx)
                items = items.map {
                    if (it.status == "ready" || it.status == "running") {
                        it.copy(status = "cancelled")
                    } else it
                }
                stage = ctx.getString(R.string.compress_cancelled)
            } catch (e: NazzelError) {
                errorRes = e.msgRes
                errorDetail = e.detail
            } catch (t: Throwable) {
                errorRes = R.string.err_compress_failed
                errorDetail = t.javaClass.name + ": " + (t.message ?: "")
            } finally {
                running = false
                finishedRun = true
                job = null
                currentItemJob = null
            }
        }
    }

    val doneItems = items.filter { it.status == "done" }
    val overallProgress = if (items.isEmpty()) 0 else items.sumOf {
        when (it.status) {
            "done", "failed", "skipped", "cancelled" -> 100
            "running" -> it.progress
            else -> 0
        }
    } / items.size

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        NazzelCard(
            step = step(1),
            title = stringResource(R.string.compress_step_pick_title),
            subtitle = stringResource(R.string.compress_step_pick_sub)
        ) {
            Text(
                stringResource(R.string.compress_desc),
                style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
            )
            Spacer(Modifier.height(10.dp))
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
            Spacer(Modifier.height(10.dp))
            if (sourceMode == 0) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { picker.launch(arrayOf("video/*")) },
                        enabled = !running
                    ) { Text(stringResource(R.string.compress_pick_many)) }
                    if (items.isNotEmpty()) {
                        Text(
                            stringResource(R.string.compress_selected_count, items.size),
                            style = MaterialTheme.typography.bodyMedium,
                            color = NazzelColors.Teal, fontWeight = FontWeight.Bold
                        )
                        TextButton(
                            onClick = { items = emptyList(); finishedRun = false },
                            enabled = !running
                        ) { Text(stringResource(R.string.action_clear_selection)) }
                    }
                }
                items.forEachIndexed { index, item ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(item.name, style = MaterialTheme.typography.bodyMedium)
                            val dims = if (item.width > 0 && item.height > 0) {
                                " • ${item.width}×${item.height}"
                            } else ""
                            val dur = if (item.durationMs > 0) {
                                val sec = item.durationMs / 1000
                                " • %d:%02d".format(sec / 60, sec % 60)
                            } else ""
                            Text(
                                compressHumanSize(item.sizeBytes) + dims + dur,
                                style = MaterialTheme.typography.bodySmall,
                                color = NazzelColors.Muted
                            )
                            if (item.duplicate) {
                                Text(
                                    stringResource(R.string.compress_duplicate_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = NazzelColors.Copper,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        if (!running) {
                            TextButton(onClick = {
                                items = items.filterIndexed { i, _ -> i != index }
                            }) { Text(stringResource(R.string.action_remove)) }
                        }
                    }
                }
                if (items.any { it.duplicate }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = skipDuplicates,
                            onCheckedChange = { skipDuplicates = it }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.duplicate_skip_toggle))
                    }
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
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Clipboard read only on this explicit tap.
                    OutlinedButton(
                        onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                                as ClipboardManager
                            val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(ctx)?.toString()
                            val links = extractClipboardLinks(clipText)
                            if (links.isNotEmpty()) link = links.first()
                        },
                        enabled = !running
                    ) { Text(stringResource(R.string.action_clipboard_detect)) }
                }
                Text(
                    stringResource(R.string.clipboard_note),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Text(
                    stringResource(R.string.compress_link_note),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
            }
        }

        NazzelCard(
            step = step(2),
            title = stringResource(R.string.compress_step_quality_title),
            subtitle = stringResource(R.string.compress_step_quality_sub)
        ) {
            Text(
                stringResource(R.string.compress_quality),
                style = MaterialTheme.typography.labelLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.forEachIndexed { i, (_, res, _) ->
                    FilterChip(
                        selected = presetIndex == i,
                        onClick = { if (!running) presetIndex = i },
                        label = { Text(stringResource(res)) }
                    )
                }
            }
            Text(
                stringResource(presets[presetIndex].third),
                style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
            )
            Spacer(Modifier.height(10.dp))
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
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = targetText,
                onValueChange = { targetText = it },
                label = { Text(stringResource(R.string.compress_target_hint)) },
                singleLine = true,
                enabled = !running,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.fillMaxWidth()
            )
            val estimateItems = items.filter { it.uri != null && it.status != "failed" && it.sizeBytes > 0L }
            if (estimateItems.isNotEmpty()) {
                val preset = presets[presetIndex].first
                val capFactor = when (preset) {
                    CompressPreset.HIGH -> 0.7
                    CompressPreset.BALANCED -> 0.55
                    CompressPreset.SMALL -> 0.3
                }
                val resolutionCapFactor = when (preset) {
                    CompressPreset.HIGH -> 0.85
                    CompressPreset.BALANCED -> 0.5
                    CompressPreset.SMALL -> 0.3
                }
                val target = normalizeDigitsInput(targetText).trim().toDoubleOrNull()
                val before = estimateItems.sumOf { it.sizeBytes }
                val after = estimateItems.sumOf { item ->
                    estimateCompressBytes(
                        item.sizeBytes, item.durationMs, item.width, item.height,
                        heights[heightIndex].first, preset.bitsPerPixel,
                        preset.audioKbps, capFactor, resolutionCapFactor, target
                    )
                }
                if (after > 0L) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(
                            R.string.compress_estimate,
                            compressHumanSize(before), compressHumanSize(after)
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = NazzelColors.Teal
                    )
                }
            }
        }

        NazzelCard(
            step = step(3),
            title = stringResource(R.string.compress_step_start_title),
            subtitle = stringResource(R.string.compress_step_start_sub)
        ) {
            if (running) {
                Text(
                    stage + " " + overallProgress + "%",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { overallProgress / 100f },
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        pauseRequested = true
                        currentItemJob?.cancel()
                    }) { Text("إيقاف مؤقت") }
                    OutlinedButton(onClick = { currentItemJob?.cancel() }) {
                        Text(stringResource(R.string.action_skip_current))
                    }
                    OutlinedButton(onClick = {
                        cancelAll = true
                        job?.cancel()
                    }) { Text("إلغاء الكل") }
                }
                Text(
                    "الإيقاف المؤقت يوقف الحلقة الحالية بأمان ويحذف الجزئي، والاستكمال يعيدها من الأول. الإلغاء يقتل العملية فورًا.",
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
            } else if (paused) {
                Button(onClick = { start() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text("استكمال الضغط", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = { start() },
                    enabled = !dl.running &&
                        (sourceMode == 1 && link.isNotBlank() ||
                            sourceMode == 0 && items.any { it.uri != null && it.status != "failed" }),
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) {
                    Text(
                        stringResource(
                            if (sourceMode == 1) R.string.compress_start_link
                            else R.string.compress_start_batch
                        ) + if (sourceMode == 0 && items.isNotEmpty()) {
                            " (${items.size})"
                        } else "",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (dl.running) {
                    Text(
                        stringResource(R.string.compress_wait_download),
                        style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                    )
                }
            }
        }

        if (items.isNotEmpty() && (running || finishedRun)) {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = NazzelColors.Petrol)
            ) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (finishedRun && !running) {
                        Text(
                            stringResource(
                                R.string.compress_report,
                                doneItems.size, items.size,
                                items.count { it.status == "failed" },
                                items.count { it.status == "skipped" || it.status == "cancelled" },
                                compressHumanSize(doneItems.sumOf { it.beforeBytes }),
                                compressHumanSize(doneItems.sumOf { it.afterBytes })
                            ),
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                        if (doneItems.isNotEmpty()) {
                            Text(
                                stringResource(R.string.compress_saved_place),
                                color = NazzelColors.OnPetrolMuted,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    items.forEach { item ->
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(NazzelColors.Petrol2)
                                .padding(10.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    item.name, color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusPill(
                                    text = when (item.status) {
                                        "running" -> stringResource(
                                            R.string.batch_status_running, item.progress
                                        )
                                        "done" -> stringResource(R.string.batch_status_done)
                                        "failed" -> stringResource(R.string.batch_status_failed)
                                        "skipped" -> stringResource(R.string.batch_status_skipped)
                                        "cancelled" ->
                                            stringResource(R.string.batch_status_cancelled)
                                        else -> stringResource(R.string.batch_status_queued)
                                    },
                                    kind = when (item.status) {
                                        "done" -> "done"
                                        "failed" -> "failed"
                                        "running" -> "running"
                                        else -> "queued"
                                    }
                                )
                            }
                            if (item.status == "running") {
                                item.etaSeconds?.let { eta ->
                                    Text(
                                        "منقضي " + (item.elapsedSeconds / 60) + " دقيقة و" + (item.elapsedSeconds % 60) +
                                            " ثانية • متبقي حوالي " + (eta / 60) + " دقيقة و" + (eta % 60) +
                                            " ثانية" + (item.speedX?.let { " • سرعة " + String.format("%.2f", it) + "x" } ?: "") +
                                            " • تسريع عتاد MediaCodec",
                                        color = NazzelColors.OnPetrolMuted,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { item.progress / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = NazzelColors.Copper,
                                    trackColor = NazzelColors.Petrol
                                )
                            }
                            if (item.status == "done") {
                                val saved: Long = if (item.beforeBytes > 0) {
                                    (100L - item.afterBytes * 100L / item.beforeBytes)
                                        .coerceIn(-999L, 100L)
                                } else 0L
                                Text(
                                    stringResource(R.string.compress_before) + ": " +
                                        compressHumanSize(item.beforeBytes) + "  ←  " +
                                        stringResource(R.string.compress_after) + ": " +
                                        compressHumanSize(item.afterBytes) +
                                        if (saved > 0) {
                                            "  (" + stringResource(
                                                R.string.compress_saved, saved
                                            ) + ")"
                                        } else "",
                                    color = NazzelColors.OnPetrol,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            item.errorRes?.let { res ->
                                Text(
                                    stringResource(res),
                                    color = Color(0xFFF0B27A),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            item.errorDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                                SelectionContainer {
                                    Text(
                                        detail, color = NazzelColors.OnPetrolMuted,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                TextButton(onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                                        as ClipboardManager
                                    cm.setPrimaryClip(
                                        ClipData.newPlainText("nazzel-error", detail)
                                    )
                                }) {
                                    Text(
                                        stringResource(R.string.action_copy_error),
                                        color = NazzelColors.OnPetrol
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (errorRes != null) {
            NazzelCard {
                Text(
                    stringResource(errorRes!!),
                    color = NazzelColors.Danger,
                    style = MaterialTheme.typography.bodyLarge
                )
                errorDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                    Text(
                        stringResource(R.string.compress_error_detail),
                        style = MaterialTheme.typography.labelLarge
                    )
                    SelectionContainer {
                        Text(
                            detail, style = MaterialTheme.typography.bodySmall,
                            color = NazzelColors.Muted
                        )
                    }
                    TextButton(onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("nazzel-error", detail))
                    }) { Text(stringResource(R.string.action_copy_error)) }
                }
            }
        }
    }
}
