package com.hossamaldeenhassan.nazzel

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.MutableStateFlow

/** A media file handed to us by another app through ACTION_VIEW. */
object PendingPlay {
    var uri: Uri? = null
    var name: String = ""
}

class MainActivity : ComponentActivity() {

    private val sharedUrl = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.add("ACT", "onCreate")
        readIntent(intent)
        setContent {
            val lang by Prefs.language.collectAsState()
            val accent by Prefs.accent.collectAsState()
            ProvideLocale(lang) {
                NazzelTheme(accent) {
                    AppRoot(
                        pendingUrlFlow = sharedUrl,
                        onAskNotifications = { askNotifications() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readIntent(intent)
    }

    private fun readIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                val url = Regex("https?://\\S+").find(text)?.value
                if (url != null) {
                    AppLog.add("ACT", "shared link received")
                    sharedUrl.value = url
                }
            }
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                // Only local content handed over by another app; never let an
                // external intent make the player stream an arbitrary URL.
                if (data.scheme != "content") {
                    AppLog.add("ACT", "rejected non-content view intent")
                    return
                }
                AppLog.add("ACT", "open file intent")
                PendingPlay.uri = data
                PendingPlay.name = data.lastPathSegment ?: "file"
            }
        }
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 91)
            }.onFailure { AppLog.error("PERM", "notification request failed", it) }
        }
    }
}

@Composable
private fun AppRoot(pendingUrlFlow: MutableStateFlow<String?>, onAskNotifications: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    val pendingUrl by pendingUrlFlow.collectAsState()

    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        AppLog.add("PERM", if (granted) "notifications granted" else "notifications refused")
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    BackHandler(enabled = showLog) { showLog = false }

    if (showLog) {
        LogScreen(onBack = { showLog = false })
        return
    }

    val labels = listOf(
        R.string.tab_download,
        R.string.tab_player,
        R.string.tab_tools,
        R.string.tab_settings
    )
    val icons = listOf(
        R.drawable.ic_tab_download,
        R.drawable.ic_tab_player,
        R.drawable.ic_tab_tools,
        R.drawable.ic_tab_settings
    )

    Scaffold(
        bottomBar = {
            NavigationBar {
                labels.forEachIndexed { i, res ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(painterResource(icons[i]), contentDescription = stringResource(res)) },
                        label = { Text(stringResource(res)) }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> DownloadScreen(
                    pendingUrl = pendingUrl,
                    onUrlConsumed = { pendingUrlFlow.value = null },
                    onOpenLog = { showLog = true }
                )
                1 -> PlayerScreen(onOpenLog = { showLog = true })
                2 -> ToolsScreen()
                else -> SettingsScreen(onOpenLog = { showLog = true })
            }
        }
    }
}
