package com.hossamaldeenhassan.nazzel

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LinkEstimate(
    val title: String = "",
    val approxBytes: Long = 0L,
    val duplicateName: String? = null,
    val errorRes: Int? = null,
    val checked: Boolean = false
)

@Composable
fun DownloadScreen(pendingUrl: String?, onUrlConsumed: () -> Unit, onOpenLog: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lang by Prefs.language.collectAsState()
    val arabic = lang == "ar"
    fun step(n: Int) = if (arabic) listOf("١", "٢", "٣")[n - 1] else n.toString()

    var text by rememberSaveable { mutableStateOf("") }
    val parsed = remember(text) { parseLinks(text) }
    var clipboardMsg by remember { mutableStateOf<String?>(null) }

    // One quality for the whole batch (height 0 = best, audio = MP3).
    val qualityChoices = listOf(
        Triple(0, false, R.string.quality_best),
        Triple(1080, false, R.string.quality_upto_1080),
        Triple(720, false, R.string.quality_upto_720),
        Triple(480, false, R.string.quality_upto_480),
        Triple(360, false, R.string.quality_upto_360),
        Triple(0, true, R.string.quality_audio)
    )
    var qualityIndex by rememberSaveable { mutableIntStateOf(2) }
    val (chosenHeight, chosenAudio, _) = qualityChoices[qualityIndex]

    var budgetText by rememberSaveable { mutableStateOf("") }
    var budgetOverride by rememberSaveable { mutableStateOf(false) }
    val budgetBytes = normalizeDigitsInput(budgetText).trim().toDoubleOrNull()
        ?.takeIf { it > 0 }?.let { (it * 1024.0 * 1024.0).toLong() } ?: 0L

    var episodeNaming by rememberSaveable { mutableStateOf(false) }
    var seriesName by rememberSaveable { mutableStateOf("") }
    var episodeStartText by rememberSaveable { mutableStateOf("1") }
    val episodeStart = normalizeDigitsInput(episodeStartText).trim().toIntOrNull() ?: 1

    var skipDuplicates by rememberSaveable { mutableStateOf(true) }
    var estimates by remember { mutableStateOf<Map<Int, LinkEstimate>>(emptyMap()) }
    var estimating by remember { mutableStateOf(false) }
    var estimateJob by remember { mutableStateOf<Job?>(null) }
    var existing by remember { mutableStateOf<List<Playable>>(emptyList()) }

    var singleInfo by remember { mutableStateOf<MediaInfo?>(null) }
    var fetchingSingle by remember { mutableStateOf(false) }
    var errRes by remember { mutableStateOf<Int?>(null) }
    var errDetail by remember { mutableStateOf<String?>(null) }

    val dl by DownloadBus.state.collectAsState()

    LaunchedEffect(Unit) {
        existing = withContext(Dispatchers.IO) { Engine.listPlayables(ctx) }
    }
    LaunchedEffect(dl.finished) {
        if (dl.finished) {
            existing = withContext(Dispatchers.IO) { Engine.listPlayables(ctx) }
        }
    }
    LaunchedEffect(pendingUrl) {
        val p = pendingUrl
        if (!p.isNullOrBlank()) {
            text = p
            onUrlConsumed()
            // Do not fetch automatically: the user reviews the shared link
            // and presses start, so another app cannot trigger network or
            // yt-dlp parsing on its own.
        }
    }

    val notificationPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLog.add("PERM", if (granted) "notifications granted" else "notifications refused")
    }
    val storagePerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            errRes = R.string.err_permission_storage
            errDetail = "WRITE_EXTERNAL_STORAGE refused"
        }
    }

    fun permissionsOk(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return false
        }
        return true
    }

    fun estimateAll() {
        if (estimating || parsed.valid.isEmpty()) return
        estimating = true
        estimates = emptyMap()
        budgetOverride = false
        estimateJob = scope.launch {
            try {
                val have = withContext(Dispatchers.IO) { Engine.listPlayables(ctx) }
                existing = have
                val existingPairs = have.map { it.name to it.sizeBytes }.toMutableList()
                parsed.valid.forEachIndexed { i, url ->
                    try {
                        val info = Engine.fetch(ctx, url)
                        val approx = approxBytesFor(info, chosenHeight, chosenAudio)
                        val dup = duplicateOf(info.title, approx, existingPairs)
                        estimates = estimates + (i to LinkEstimate(
                            title = info.title, approxBytes = approx,
                            duplicateName = dup, checked = true
                        ))
                        // Later items are also checked against earlier ones.
                        if (info.title.isNotBlank()) existingPairs += info.title to approx
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: NazzelError) {
                        estimates = estimates + (i to LinkEstimate(
                            errorRes = e.msgRes, checked = true
                        ))
                    } catch (t: Throwable) {
                        estimates = estimates + (i to LinkEstimate(
                            errorRes = R.string.err_generic, checked = true
                        ))
                    }
                }
            } catch (e: CancellationException) {
                AppLog.add("ESTIMATE", "cancelled")
            } finally {
                estimating = false
                estimateJob = null
            }
        }
    }

    fun fetchSingle() {
        val url = parsed.valid.singleOrNull() ?: return
        fetchingSingle = true
        errRes = null
        errDetail = null
        singleInfo = null
        scope.launch {
            try {
                singleInfo = Engine.fetch(ctx, url)
                if (singleInfo?.qualities.isNullOrEmpty()) errRes = R.string.empty_formats
            } catch (e: NazzelError) {
                errRes = e.msgRes
                errDetail = e.detail
            } catch (t: Throwable) {
                errRes = R.string.err_generic
            } finally {
                fetchingSingle = false
            }
        }
    }

    val knownBytes = estimates.values.sumOf { it.approxBytes }
    val unknownCount = estimates.values.count { it.checked && it.approxBytes <= 0L }
    val verdict = budgetVerdict(knownBytes, unknownCount, budgetBytes)
    val budgetBlocked = verdict == BudgetVerdict.OVER && !budgetOverride

    fun startBatch(height: Int, audio: Boolean) {
        if (parsed.valid.isEmpty() || dl.running || !permissionsOk()) return
        val names = parsed.valid.indices.map { i ->
            if (episodeNaming) episodeName(seriesName, episodeStart, i, arabic) else ""
        }
        val titles = parsed.valid.indices.map { estimates[it]?.title.orEmpty() }
        val approx = LongArray(parsed.valid.size) { estimates[it]?.approxBytes ?: 0L }
        val skip = BooleanArray(parsed.valid.size) {
            skipDuplicates && estimates[it]?.duplicateName != null
        }
        DownloadService.startBatch(
            ctx, parsed.valid, names, titles, approx, skip, height, audio
        )
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NazzelCard(
                step = step(1),
                title = stringResource(R.string.step_links_title),
                subtitle = stringResource(R.string.step_links_sub)
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        estimates = emptyMap()
                        singleInfo = null
                        clipboardMsg = null
                    },
                    label = { Text(stringResource(R.string.links_hint)) },
                    singleLine = false,
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The clipboard is read ONLY inside this explicit tap.
                    OutlinedButton(onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)?.coerceToText(ctx)?.toString()
                        val links = extractClipboardLinks(clipText)
                        if (links.isEmpty()) {
                            clipboardMsg = ctx.getString(R.string.clipboard_none)
                        } else {
                            text = links.joinToString("\n")
                            estimates = emptyMap()
                            singleInfo = null
                            clipboardMsg =
                                ctx.getString(R.string.clipboard_found, links.size)
                        }
                    }) { Text(stringResource(R.string.action_clipboard_detect)) }
                    if (text.isNotBlank()) {
                        TextButton(onClick = {
                            text = ""
                            estimates = emptyMap()
                            singleInfo = null
                        }) { Text(stringResource(R.string.action_clear)) }
                    }
                }
                Text(
                    stringResource(R.string.clipboard_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = NazzelColors.Muted
                )
                clipboardMsg?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = NazzelColors.Teal, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (parsed.valid.isEmpty()) stringResource(R.string.links_none)
                    else stringResource(R.string.links_ready, parsed.valid.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = NazzelColors.Teal,
                    fontWeight = FontWeight.Bold
                )
                if (parsed.duplicatesRemoved > 0) {
                    Text(
                        stringResource(
                            R.string.links_duplicates_removed, parsed.duplicatesRemoved
                        ),
                        style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                    )
                }
                if (parsed.invalid.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.links_invalid, parsed.invalid.size,
                            parsed.invalid.take(3).joinToString("، ")
                        ),
                        style = MaterialTheme.typography.bodySmall, color = NazzelColors.Danger
                    )
                }
                if (parsed.overLimit > 0) {
                    Text(
                        stringResource(
                            R.string.links_over_limit, MAX_BATCH_LINKS, parsed.overLimit
                        ),
                        style = MaterialTheme.typography.bodySmall, color = NazzelColors.Danger
                    )
                }
            }
        }

        item {
            NazzelCard(
                step = step(2),
                title = stringResource(R.string.step_quality_title),
                subtitle = stringResource(R.string.step_quality_sub)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    qualityChoices.chunked(3).forEach { rowChoices ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowChoices.forEach { (h, a, labelRes) ->
                                val idx = qualityChoices.indexOfFirst {
                                    it.first == h && it.second == a
                                }
                                FilterChip(
                                    selected = qualityIndex == idx,
                                    onClick = {
                                        if (!dl.running) {
                                            qualityIndex = idx
                                            estimates = emptyMap()
                                            budgetOverride = false
                                        }
                                    },
                                    label = { Text(stringResource(labelRes)) }
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = budgetText,
                    onValueChange = { budgetText = it; budgetOverride = false },
                    label = { Text(stringResource(R.string.budget_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { estimateAll() },
                        enabled = !estimating && !dl.running && parsed.valid.isNotEmpty()
                    ) {
                        Text(
                            stringResource(
                                if (estimating) R.string.action_estimating
                                else R.string.action_estimate
                            )
                        )
                    }
                    if (estimating) {
                        CircularProgressIndicator(Modifier.width(22.dp).height(22.dp))
                        TextButton(onClick = { estimateJob?.cancel() }) {
                            Text(stringResource(R.string.action_cancel))
                        }
                    }
                    if (parsed.valid.size == 1) {
                        TextButton(
                            onClick = { fetchSingle() },
                            enabled = !fetchingSingle && !dl.running
                        ) { Text(stringResource(R.string.action_fetch_single)) }
                    }
                }
                Text(
                    stringResource(R.string.estimate_note),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                if (estimates.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(
                            R.string.estimate_total,
                            humanSize(knownBytes).ifBlank {
                                stringResource(R.string.label_unknown_size)
                            }
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold, color = NazzelColors.Ink
                    )
                    if (unknownCount > 0) {
                        Text(
                            stringResource(R.string.estimate_unknown, unknownCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = NazzelColors.Danger
                        )
                    }
                    when (verdict) {
                        BudgetVerdict.WITHIN -> Text(
                            stringResource(R.string.estimate_within, humanSize(budgetBytes)),
                            color = NazzelColors.Teal,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                        BudgetVerdict.OVER -> {
                            Text(
                                stringResource(R.string.estimate_over, humanSize(budgetBytes)),
                                color = NazzelColors.Danger,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = budgetOverride,
                                    onCheckedChange = { budgetOverride = it }
                                )
                                Text(stringResource(R.string.budget_override))
                            }
                        }
                        BudgetVerdict.UNKNOWN -> Text(
                            stringResource(R.string.estimate_cannot_confirm),
                            color = NazzelColors.Danger,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        BudgetVerdict.NO_BUDGET -> Unit
                    }
                    parsed.valid.indices.forEach { i ->
                        val est = estimates[i] ?: return@forEach
                        val label = est.title.ifBlank {
                            runCatching {
                                android.net.Uri.parse(parsed.valid[i]).host
                            }.getOrNull() ?: "?"
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${i + 1}. $label",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                when {
                                    est.errorRes != null -> stringResource(est.errorRes)
                                    est.approxBytes > 0 -> "≈ " + humanSize(est.approxBytes)
                                    else -> stringResource(R.string.label_unknown_size)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (est.errorRes != null) {
                                    NazzelColors.Danger
                                } else NazzelColors.Muted
                            )
                        }
                        est.duplicateName?.let { dup ->
                            Text(
                                stringResource(R.string.duplicate_warning, dup),
                                style = MaterialTheme.typography.bodySmall,
                                color = NazzelColors.Copper,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = skipDuplicates,
                            onCheckedChange = { skipDuplicates = it }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.duplicate_skip_toggle))
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = episodeNaming,
                        onCheckedChange = { episodeNaming = it }
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.episode_toggle))
                }
                if (episodeNaming) {
                    OutlinedTextField(
                        value = seriesName,
                        onValueChange = { seriesName = it },
                        label = { Text(stringResource(R.string.episode_series_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = episodeStartText,
                        onValueChange = { episodeStartText = it },
                        label = { Text(stringResource(R.string.episode_start_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        stringResource(
                            R.string.episode_preview,
                            episodeName(seriesName, episodeStart, 0, arabic)
                        ),
                        style = MaterialTheme.typography.bodySmall, color = NazzelColors.Teal
                    )
                }
            }
        }

        val meta = singleInfo
        if (meta != null && parsed.valid.size == 1) {
            item {
                NazzelCard(title = meta.title.ifBlank { stringResource(R.string.label_choose_quality) }) {
                    if (meta.uploader.isNotBlank()) {
                        Text(meta.uploader, style = MaterialTheme.typography.bodySmall,
                            color = NazzelColors.Muted)
                    }
                    val dup = duplicateOf(
                        meta.title,
                        meta.qualities.maxOfOrNull { it.approxBytes } ?: 0L,
                        existing.map { it.name to it.sizeBytes }
                    )
                    if (dup != null) {
                        Text(
                            stringResource(R.string.duplicate_warning, dup),
                            color = NazzelColors.Copper, fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text(
                        stringResource(R.string.label_choose_quality),
                        style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        meta.qualities.forEach { q ->
                            val overBudget = budgetBytes > 0 && q.approxBytes > budgetBytes
                            Card(
                                Modifier.fillMaxWidth()
                                    .clickable(enabled = !dl.running) {
                                        if (permissionsOk()) {
                                            val names = listOf(
                                                if (episodeNaming) {
                                                    episodeName(
                                                        seriesName, episodeStart, 0, arabic
                                                    )
                                                } else ""
                                            )
                                            DownloadService.startBatch(
                                                ctx, parsed.valid, names,
                                                listOf(meta.title),
                                                longArrayOf(q.approxBytes),
                                                booleanArrayOf(false),
                                                q.height, q.audioOnly
                                            )
                                        }
                                    },
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = NazzelColors.Field
                                )
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        when {
                                            q.audioOnly -> stringResource(
                                                if (BuildConfig.HAS_FFMPEG) {
                                                    R.string.quality_audio
                                                } else R.string.quality_audio_plain
                                            )
                                            q.height == 0 ->
                                                stringResource(R.string.quality_best)
                                            else -> q.height.toString() + "p"
                                        },
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        when {
                                            q.approxBytes <= 0 ->
                                                stringResource(R.string.label_unknown_size)
                                            overBudget -> "≈ " + humanSize(q.approxBytes) +
                                                " ⚠"
                                            else -> "≈ " + humanSize(q.approxBytes)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (overBudget) {
                                            NazzelColors.Danger
                                        } else NazzelColors.Muted
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (errRes != null) {
            item {
                NazzelCard {
                    Text(
                        stringResource(errRes!!),
                        color = NazzelColors.Danger,
                        style = MaterialTheme.typography.bodyLarge
                    )
                    errDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                        SelectionContainer {
                            Text(detail, style = MaterialTheme.typography.bodySmall,
                                color = NazzelColors.Muted)
                        }
                        TextButton(onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                                as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("nazzel-error", detail))
                        }) { Text(stringResource(R.string.action_copy_error)) }
                    }
                    TextButton(onClick = onOpenLog) {
                        Text(stringResource(R.string.settings_log))
                    }
                }
            }
        }

        item {
            NazzelCard(
                step = step(3),
                title = stringResource(R.string.step_start_title),
                subtitle = stringResource(R.string.step_start_sub)
            ) {
                Button(
                    onClick = { startBatch(chosenHeight, chosenAudio) },
                    enabled = !dl.running && !estimating &&
                        parsed.valid.isNotEmpty() && !budgetBlocked,
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) {
                    Text(
                        stringResource(R.string.action_start_batch) +
                            if (parsed.valid.isNotEmpty()) " (${parsed.valid.size})" else "",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.rights_note),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
            }
        }

        if (dl.running || dl.finished || dl.items.isNotEmpty()) {
            item {
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = NazzelColors.Petrol)
                ) {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.dl_channel_title),
                                color = NazzelColors.OnPetrolMuted,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                dl.progress.toString() + "%",
                                color = Color(0xFFF0B27A),
                                fontWeight = FontWeight.Bold
                            )
                        }
                        LinearProgressIndicator(
                            progress = { dl.progress / 100f },
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp)),
                            color = NazzelColors.Copper,
                            trackColor = NazzelColors.Petrol2
                        )
                        if (dl.running) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    DownloadService.skipCurrent(ctx)
                                }) {
                                    Text(
                                        stringResource(R.string.action_skip_current),
                                        color = NazzelColors.OnPetrol
                                    )
                                }
                                OutlinedButton(onClick = { DownloadService.cancel(ctx) }) {
                                    Text(
                                        stringResource(R.string.action_cancel_all),
                                        color = Color(0xFFF0B27A)
                                    )
                                }
                            }
                        }
                        if (dl.finished && dl.items.isNotEmpty()) {
                            Text(
                                stringResource(
                                    R.string.batch_report,
                                    dl.doneCount, dl.items.size, dl.failedCount,
                                    dl.skippedCount, dl.cancelledCount
                                ),
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        dl.items.forEach { itemState ->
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
                                        (itemState.index + 1).toString() + ". " +
                                            (itemState.doneName
                                                ?: itemState.title.ifBlank { itemState.host }),
                                        color = Color.White,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f)
                                    )
                                    StatusPill(
                                        text = when (itemState.status) {
                                            BatchItemStatus.QUEUED ->
                                                stringResource(R.string.batch_status_queued)
                                            BatchItemStatus.RUNNING -> stringResource(
                                                R.string.batch_status_running,
                                                itemState.progress
                                            )
                                            BatchItemStatus.DONE ->
                                                stringResource(R.string.batch_status_done)
                                            BatchItemStatus.FAILED ->
                                                stringResource(R.string.batch_status_failed)
                                            BatchItemStatus.SKIPPED ->
                                                stringResource(R.string.batch_status_skipped)
                                            BatchItemStatus.CANCELLED ->
                                                stringResource(R.string.batch_status_cancelled)
                                        },
                                        kind = when (itemState.status) {
                                            BatchItemStatus.DONE -> "done"
                                            BatchItemStatus.FAILED -> "failed"
                                            BatchItemStatus.RUNNING -> "running"
                                            else -> "queued"
                                        }
                                    )
                                }
                                val sizeText = when {
                                    itemState.sizeBytes > 0 -> humanSize(itemState.sizeBytes)
                                    itemState.approxBytes > 0 ->
                                        "≈ " + humanSize(itemState.approxBytes)
                                    else -> ""
                                }
                                if (sizeText.isNotBlank()) {
                                    Text(
                                        sizeText, color = NazzelColors.OnPetrolMuted,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                if (itemState.status == BatchItemStatus.RUNNING) {
                                    LinearProgressIndicator(
                                        progress = { itemState.progress / 100f },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = NazzelColors.Copper,
                                        trackColor = NazzelColors.Petrol
                                    )
                                }
                                itemState.errorRes?.let { res ->
                                    Text(
                                        stringResource(res),
                                        color = Color(0xFFF0B27A),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                itemState.errorDetail?.takeIf { it.isNotBlank() }
                                    ?.let { detail ->
                                        TextButton(onClick = {
                                            val cm = ctx.getSystemService(
                                                Context.CLIPBOARD_SERVICE
                                            ) as ClipboardManager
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
                        if (dl.finished && dl.failedCount > 0) {
                            TextButton(onClick = onOpenLog) {
                                Text(
                                    stringResource(R.string.settings_log),
                                    color = NazzelColors.OnPetrol
                                )
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}
