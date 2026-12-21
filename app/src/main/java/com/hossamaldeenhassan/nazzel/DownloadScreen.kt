package com.hossamaldeenhassan.nazzel

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun qualityLabel(height: Int, audioOnly: Boolean): String = when {
    audioOnly -> ""
    height == 0 -> ""
    else -> height.toString() + "p"
}

private fun humanSize(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes > 1024L * 1024L * 1024L -> String.format("%.1f GB", bytes / 1073741824.0)
    else -> (bytes / (1024L * 1024L)).toString() + " MB"
}

@Composable
fun DownloadScreen(pendingUrl: String?, onUrlConsumed: () -> Unit, onOpenLog: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<MediaInfo?>(null) }
    var errRes by remember { mutableStateOf<Int?>(null) }
    var errDetail by remember { mutableStateOf<String?>(null) }
    val dl by DownloadBus.state.collectAsState()

    val storagePerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            errRes = R.string.err_permission_storage
            errDetail = "WRITE_EXTERNAL_STORAGE refused"
            AppLog.add("PERM", "storage refused")
        } else {
            AppLog.add("PERM", "storage granted, ask user to tap download again")
        }
    }

    fun fetch(target: String) {
        if (target.isBlank()) {
            errRes = R.string.empty_url
            errDetail = null
            return
        }
        loading = true
        errRes = null
        errDetail = null
        info = null
        scope.launch {
            try {
                info = Engine.fetch(ctx, target.trim())
                if (info?.qualities.isNullOrEmpty()) errRes = R.string.empty_formats
            } catch (e: NazzelError) {
                errRes = e.msgRes
                errDetail = e.detail
            } catch (t: Throwable) {
                errRes = R.string.err_generic
                errDetail = t.message
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(pendingUrl) {
        val p = pendingUrl
        if (!p.isNullOrBlank()) {
            url = p
            onUrlConsumed()
            // Do not fetch automatically: the user reviews the shared link
            // and presses fetch, so another app cannot trigger network or
            // yt-dlp parsing on its own.
        }
    }

    val notificationPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLog.add("PERM", if (granted) "notifications granted" else "notifications refused")
    }

    fun startDownload(q: Quality) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        val needsStorage = Build.VERSION.SDK_INT <= 28 &&
            ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        if (needsStorage) {
            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        DownloadService.start(ctx, url.trim(), q.height, q.audioOnly)
    }

    LazyColumn(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                stringResource(R.string.download_title),
                style = MaterialTheme.typography.titleLarge
            )
        }
        item {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text(stringResource(R.string.url_hint)) },
                singleLine = false,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    if (!text.isNullOrBlank()) url = text.trim()
                }) { Text(stringResource(R.string.action_paste)) }

                Button(onClick = { fetch(url) }, enabled = !loading && !dl.running) {
                    Text(stringResource(if (loading) R.string.action_fetching else R.string.action_fetch))
                }
                if (loading) CircularProgressIndicator(Modifier.width(24.dp).height(24.dp))
            }
        }

        if (dl.running || dl.doneName != null || dl.errorRes != null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val stageText = when {
                            dl.errorRes != null -> stringResource(dl.errorRes!!)
                            dl.doneName != null -> stringResource(R.string.dl_done) + " — " + dl.doneName
                            dl.stageRes == R.string.dl_progress -> stringResource(R.string.dl_progress, dl.progress)
                            else -> stringResource(dl.stageRes)
                        }
                        Text(stageText, style = MaterialTheme.typography.bodyLarge)
                        if (dl.running) {
                            LinearProgressIndicator(
                                progress = { dl.progress / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            TextButton(onClick = { DownloadService.cancel(ctx) }) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }
                        if (dl.errorDetail != null) {
                            Text(
                                dl.errorDetail!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = onOpenLog) { Text(stringResource(R.string.settings_log)) }
                        }
                    }
                }
            }
        }

        if (errRes != null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(errRes!!),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (errDetail != null) {
                            Text(
                                errDetail!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = onOpenLog) { Text(stringResource(R.string.settings_log)) }
                    }
                }
            }
        }

        val meta = info
        if (meta != null) {
            item {
                Column {
                    Text(meta.title, style = MaterialTheme.typography.titleMedium)
                    if (meta.uploader.isNotBlank()) {
                        Text(meta.uploader, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(stringResource(R.string.label_choose_quality),
                        style = MaterialTheme.typography.labelLarge)
                }
            }
            items(meta.qualities) { q ->
                Card(
                    Modifier.fillMaxWidth().clickable(enabled = !dl.running) { startDownload(q) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val label = when {
                            q.audioOnly -> stringResource(if (BuildConfig.HAS_FFMPEG) R.string.quality_audio else R.string.quality_audio_plain)
                            q.height == 0 -> stringResource(R.string.quality_best)
                            else -> qualityLabel(q.height, false)
                        }
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                        val size = humanSize(q.approxBytes)
                        Text(
                            size.ifBlank { stringResource(R.string.label_unknown_size) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.End
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
        }
    }
}
