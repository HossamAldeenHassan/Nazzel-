package com.hossamaldeenhassan.nazzel

import android.app.Activity
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(onOpenLog: () -> Unit, onOpenHistory: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lang by Prefs.language.collectAsState()
    val accent by Prefs.accent.collectAsState()
    val auto by Prefs.autoUpdate.collectAsState()
    val toolV by Prefs.toolVersion.collectAsState()
    var updateMsg by remember { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }
    val liveVersion = remember(toolV) { Engine.toolVersion(ctx).ifBlank { toolV } }

    var appUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var appUpdateMsg by remember { mutableStateOf("") }
    var checkingApp by remember { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text(
                stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, color = NazzelColors.Petrol
            )
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_app_update)) {
                Text(
                    stringResource(R.string.settings_app_update_desc),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.settings_version) + ": " +
                        BuildConfig.VERSION_NAME,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        checkingApp = true
                        appUpdateMsg = ""
                        appUpdate = null
                        scope.launch {
                            try {
                                val info = UpdateChecker.check(BuildConfig.VERSION_NAME)
                                appUpdate = info
                                appUpdateMsg = if (info.isNewer) {
                                    ctx.getString(
                                        R.string.update_available,
                                        info.latestVersion, BuildConfig.VERSION_NAME
                                    )
                                } else {
                                    ctx.getString(
                                        R.string.update_current, info.latestVersion
                                    )
                                }
                                AppLog.add(
                                    "UPDATE",
                                    "latest=" + info.latestVersion + " newer=" + info.isNewer
                                )
                            } catch (e: NazzelError) {
                                appUpdateMsg = ctx.getString(e.msgRes)
                            } catch (t: Throwable) {
                                appUpdateMsg = ctx.getString(R.string.err_update_check)
                            } finally {
                                checkingApp = false
                            }
                        }
                    },
                    enabled = !checkingApp
                ) {
                    Text(
                        stringResource(
                            if (checkingApp) R.string.action_checking
                            else R.string.action_check_app_update
                        )
                    )
                }
                if (appUpdateMsg.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        appUpdateMsg, style = MaterialTheme.typography.bodyMedium,
                        color = if (appUpdate?.isNewer == true) {
                            NazzelColors.Copper
                        } else NazzelColors.Teal,
                        fontWeight = FontWeight.Bold
                    )
                }
                appUpdate?.let { info ->
                    if (info.releaseName.isNotBlank()) {
                        Text(
                            info.releaseName, style = MaterialTheme.typography.bodySmall,
                            color = NazzelColors.Muted
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    // Opens the release page in the browser; the app never
                    // downloads or installs an update by itself.
                    OutlinedButton(onClick = {
                        runCatching {
                            ctx.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(info.releaseUrl))
                            )
                        }
                    }) { Text(stringResource(R.string.action_open_release)) }
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_language)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = lang == "ar",
                        onClick = {
                            if (lang != "ar") {
                                Prefs.setLanguage("ar"); (ctx as? Activity)?.recreate()
                            }
                        },
                        label = { Text(stringResource(R.string.settings_lang_ar)) }
                    )
                    FilterChip(
                        selected = lang == "en",
                        onClick = {
                            if (lang != "en") {
                                Prefs.setLanguage("en"); (ctx as? Activity)?.recreate()
                            }
                        },
                        label = { Text(stringResource(R.string.settings_lang_en)) }
                    )
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_identity)) {
                Text(
                    stringResource(R.string.settings_identity_desc),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    accentOptions.forEach { o ->
                        AccentSwatch(o, o.key == accent) { Prefs.setAccent(o.key) }
                    }
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_ytdlp)) {
                Text(
                    stringResource(R.string.settings_version) + ": " +
                        liveVersion.ifBlank { "—" },
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.settings_check_update),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = auto, onCheckedChange = { Prefs.setAutoUpdate(it) })
                }
                Button(
                    onClick = {
                        updating = true
                        updateMsg = ""
                        scope.launch {
                            try {
                                val r = Engine.updateTool(ctx)
                                updateMsg = when {
                                    r.startsWith("updated:") -> ctx.getString(
                                        R.string.tool_updated, r.removePrefix("updated:")
                                    )
                                    r.startsWith("current:") -> ctx.getString(
                                        R.string.tool_current, r.removePrefix("current:")
                                    )
                                    else -> ctx.getString(R.string.tool_current, r)
                                }
                            } catch (e: NazzelError) {
                                updateMsg = ctx.getString(e.msgRes)
                            } catch (t: Throwable) {
                                updateMsg = ctx.getString(R.string.err_tool_update)
                            } finally {
                                updating = false
                            }
                        }
                    },
                    enabled = !updating
                ) {
                    Text(
                        stringResource(
                            if (updating) R.string.action_fetching
                            else R.string.action_update_tool
                        )
                    )
                }
                if (updateMsg.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        updateMsg, style = MaterialTheme.typography.bodySmall,
                        color = NazzelColors.Muted
                    )
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.history_title)) {
                Text(
                    stringResource(R.string.tools_history_desc),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onOpenHistory) {
                    Text(stringResource(R.string.history_title))
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_log)) {
                Text(
                    stringResource(R.string.settings_log_desc),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onOpenLog) {
                    Text(stringResource(R.string.settings_log))
                }
            }
        }

        item {
            NazzelCard(title = stringResource(R.string.settings_about)) {
                Text(
                    stringResource(R.string.settings_about_text),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "v" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
            }
        }
    }
}

@Composable
fun ToolsScreen(onOpenHistory: () -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Text(
                stringResource(R.string.tools_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, color = NazzelColors.Petrol
            )
        }
        item { CompressCard() }
        item {
            NazzelCard(title = stringResource(R.string.history_title)) {
                Text(
                    stringResource(R.string.tools_history_desc),
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onOpenHistory) {
                    Text(stringResource(R.string.history_title))
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(onBack: () -> Unit) {
    val entries by HistoryStore.entries.collectAsState()
    var query by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf<String?>(null) }
    val filtered = remember(entries, query, kind) { HistoryStore.search(query, kind) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.US) }

    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.history_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold, color = NazzelColors.Petrol
                )
                OutlinedButton(onClick = onBack) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.history_search_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = kind == null,
                    onClick = { kind = null },
                    label = { Text(stringResource(R.string.history_filter_all)) }
                )
                FilterChip(
                    selected = kind == "download",
                    onClick = { kind = "download" },
                    label = { Text(stringResource(R.string.history_filter_download)) }
                )
                FilterChip(
                    selected = kind == "compress",
                    onClick = { kind = "compress" },
                    label = { Text(stringResource(R.string.history_filter_compress)) }
                )
                Spacer(Modifier.width(4.dp))
                TextButtonClearHistory()
            }
        }
        if (filtered.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.history_empty),
                    color = NazzelColors.Muted,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
        items(filtered) { e ->
            NazzelCard {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        e.title, style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f)
                    )
                    StatusPill(
                        text = when (e.status) {
                            "done" -> stringResource(R.string.batch_status_done)
                            "failed" -> stringResource(R.string.batch_status_failed)
                            "skipped" -> stringResource(R.string.batch_status_skipped)
                            "cancelled" -> stringResource(R.string.batch_status_cancelled)
                            else -> e.status
                        },
                        kind = when (e.status) {
                            "done" -> "done"
                            "failed" -> "failed"
                            else -> "queued"
                        }
                    )
                }
                val size = humanSize(e.sizeBytes)
                Text(
                    fmt.format(Date(e.time)) + " • " +
                        stringResource(
                            if (e.kind == "compress") {
                                R.string.history_filter_compress
                            } else R.string.history_filter_download
                        ) +
                        if (size.isNotBlank()) " • $size" else "",
                    style = MaterialTheme.typography.bodySmall, color = NazzelColors.Muted
                )
                if (e.detail.isNotBlank()) {
                    Text(
                        e.detail, style = MaterialTheme.typography.bodySmall,
                        color = NazzelColors.Muted
                    )
                }
            }
        }
    }
}

@Composable
private fun TextButtonClearHistory() {
    androidx.compose.material3.TextButton(onClick = { HistoryStore.clear() }) {
        Text(stringResource(R.string.history_clear))
    }
}

@Composable
fun LogScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val entries by AppLog.entries.collectAsState()
    var query by remember { mutableStateOf("") }
    val filtered = remember(entries, query) {
        val q = query.trim().lowercase()
        entries.reversed().filter {
            q.isEmpty() || it.message.lowercase().contains(q) ||
                it.tag.lowercase().contains(q)
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.log_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold, color = NazzelColors.Petrol
                )
                OutlinedButton(onClick = onBack) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.log_search_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, AppLog.dump().ifBlank { "empty log" })
                    }
                    runCatching {
                        ctx.startActivity(
                            Intent.createChooser(
                                send, ctx.getString(R.string.action_share)
                            )
                        )
                    }
                }) { Text(stringResource(R.string.action_share)) }
                OutlinedButton(onClick = { AppLog.clear() }) {
                    Text(stringResource(R.string.action_clear))
                }
            }
        }
        if (filtered.isEmpty()) {
            item { Text(stringResource(R.string.log_empty), color = NazzelColors.Muted) }
        }
        items(filtered) { e ->
            Column {
                Text(e.message, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(color = NazzelColors.CardEdge)
            }
        }
    }
}
