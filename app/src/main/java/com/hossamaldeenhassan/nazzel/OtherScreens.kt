package com.hossamaldeenhassan.nazzel

import android.app.Activity
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onOpenLog: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lang by Prefs.language.collectAsState()
    val accent by Prefs.accent.collectAsState()
    val auto by Prefs.autoUpdate.collectAsState()
    val toolV by Prefs.toolVersion.collectAsState()
    var updateMsg by remember { mutableStateOf("") }
    var updating by remember { mutableStateOf(false) }
    val liveVersion = remember(toolV) { Engine.toolVersion(ctx).ifBlank { toolV } }

    LazyColumn(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item { Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.titleLarge) }

        item {
            SectionCard(stringResource(R.string.settings_language)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = lang == "ar",
                        onClick = { if (lang != "ar") { Prefs.setLanguage("ar"); (ctx as? Activity)?.recreate() } },
                        label = { Text(stringResource(R.string.settings_lang_ar)) }
                    )
                    FilterChip(
                        selected = lang == "en",
                        onClick = { if (lang != "en") { Prefs.setLanguage("en"); (ctx as? Activity)?.recreate() } },
                        label = { Text(stringResource(R.string.settings_lang_en)) }
                    )
                }
            }
        }

        item {
            SectionCard(stringResource(R.string.settings_accent)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    accentOptions.forEach { o ->
                        AccentSwatch(o, o.key == accent) { Prefs.setAccent(o.key) }
                    }
                }
            }
        }

        item {
            SectionCard(stringResource(R.string.settings_theme)) {
                Text(
                    stringResource(R.string.settings_theme_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            SectionCard(stringResource(R.string.settings_ytdlp)) {
                Text(
                    stringResource(R.string.settings_version) + ": " + liveVersion.ifBlank { "—" },
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.settings_check_update),
                        style = MaterialTheme.typography.bodyMedium)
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
                                    r.startsWith("updated:") ->
                                        ctx.getString(R.string.tool_updated, r.removePrefix("updated:"))
                                    r.startsWith("current:") ->
                                        ctx.getString(R.string.tool_current, r.removePrefix("current:"))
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
                    Text(stringResource(if (updating) R.string.action_fetching else R.string.action_update_tool))
                }
                if (updateMsg.isNotBlank()) {
                    Text(updateMsg, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        item {
            SectionCard(stringResource(R.string.settings_log)) {
                Text(stringResource(R.string.settings_log_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onOpenLog) { Text(stringResource(R.string.settings_log)) }
            }
        }

        item {
            SectionCard(stringResource(R.string.settings_about)) {
                Text(stringResource(R.string.settings_about_text),
                    style = MaterialTheme.typography.bodySmall)
                Text("v" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun ToolsScreen() {
    val items = listOf(
        R.string.tools_convert,
        R.string.tools_ringtone,
        R.string.tools_bg_remove,
        R.string.tools_browser,
        R.string.tools_lock,
        R.string.tools_updates
    )
    LazyColumn(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { Text(stringResource(R.string.tools_title), style = MaterialTheme.typography.titleLarge) }
        item { CompressCard() }
        items(items) { res ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(res), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.tools_soon),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun LogScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val entries by AppLog.entries.collectAsState()
    LazyColumn(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.log_title), style = MaterialTheme.typography.titleLarge)
                OutlinedButton(onClick = onBack) { Text(stringResource(R.string.action_close)) }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, AppLog.dump().ifBlank { "empty log" })
                    }
                    runCatching {
                        ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.action_share)))
                    }
                }) { Text(stringResource(R.string.action_share)) }
                OutlinedButton(onClick = { AppLog.clear() }) {
                    Text(stringResource(R.string.action_clear))
                }
            }
        }
        if (entries.isEmpty()) {
            item { Text(stringResource(R.string.log_empty)) }
        }
        items(entries.reversed()) { e ->
            Column {
                Text(e.message, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}
