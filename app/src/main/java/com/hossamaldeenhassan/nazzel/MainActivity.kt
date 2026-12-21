package com.hossamaldeenhassan.nazzel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/** A media file handed to us by another app through ACTION_VIEW. */
object PendingPlay {
    var uri: Uri? = null
    var name: String = ""
}

class MainActivity : ComponentActivity() {

    private val sharedUrl = MutableStateFlow<String?>(null)

    override fun attachBaseContext(newBase: Context) {
        val lang = runCatching {
            newBase.getSharedPreferences("nazzel_prefs", Context.MODE_PRIVATE)
                .getString("lang", "ar")
        }.getOrNull()?.takeIf { it == "ar" || it == "en" } ?: "ar"
        val locale = Locale(lang)
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { AppLog.add("ACT", "onCreate") }
        readIntent(intent)
        val crash = CrashCapture.read(this)
        if (crash != null) {
            showCrashScreen(crash)
            return
        }
        setContent {
            val lang by Prefs.language.collectAsState()
            val accent by Prefs.accent.collectAsState()
            ProvideLocale(lang) {
                NazzelTheme(accent) {
                    AppRoot(
                        pendingUrlFlow = sharedUrl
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

    private fun showCrashScreen(crash: String) {
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
            setBackgroundColor(0xFFF6F1E7.toInt())
        }
        root.addView(android.widget.TextView(this).apply {
            text = "نزّل وقف في المرة اللي فاتت"
            textSize = 22f
            setTextColor(0xFF17333A.toInt())
        })
        root.addView(android.widget.TextView(this).apply {
            text = "انسخ سبب الوقوف وابعه، أو امسحه وحاول تفتح التطبيق."
            textSize = 16f
            setTextColor(0xFF6D7A74.toInt())
            setPadding(0, 24, 0, 24)
        })
        val scroll = android.widget.ScrollView(this)
        scroll.addView(android.widget.TextView(this).apply {
            text = crash
            textSize = 12f
            setTextColor(0xFF17333A.toInt())
            setTextIsSelectable(true)
        })
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(android.widget.Button(this).apply {
            text = "نسخ سبب الوقوف"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Nazzel crash", crash))
            }
        })
        root.addView(android.widget.Button(this).apply {
            text = "مسح وحاول تفتح"
            setOnClickListener {
                CrashCapture.clear(this@MainActivity)
                recreate()
            }
        })
        setContentView(root)
    }
}

@Composable
private fun AppRoot(pendingUrlFlow: MutableStateFlow<String?>) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    if (tab !in 0..3) tab = 0
    var showLog by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    val pendingUrl by pendingUrlFlow.collectAsState()

    BackHandler(enabled = showLog) { showLog = false }
    BackHandler(enabled = showHistory) { showHistory = false }

    if (showLog) {
        LogScreen(onBack = { showLog = false })
        return
    }
    if (showHistory) {
        HistoryScreen(onBack = { showHistory = false })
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
        containerColor = NazzelColors.Paper,
        topBar = {
            Row(
                Modifier.fillMaxWidth().background(NazzelColors.Petrol)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(42.dp).clip(CircleShape)
                        .background(NazzelColors.Copper),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "ن", color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.app_name), color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        stringResource(R.string.app_tagline),
                        color = NazzelColors.OnPetrolMuted,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    BuildConfig.VERSION_NAME, color = NazzelColors.OnPetrolMuted,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        bottomBar = {
            NavigationBar(containerColor = NazzelColors.Card) {
                labels.forEachIndexed { i, res ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(painterResource(icons[i]), contentDescription = stringResource(res)) },
                        label = { Text(stringResource(res)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = NazzelColors.Copper,
                            selectedTextColor = NazzelColors.Copper,
                            indicatorColor = NazzelColors.CopperSoft,
                            unselectedIconColor = NazzelColors.Muted,
                            unselectedTextColor = NazzelColors.Muted
                        )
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
                2 -> ToolsScreen(onOpenHistory = { showHistory = true })
                else -> SettingsScreen(onOpenLog = { showLog = true }, onOpenHistory = { showHistory = true })
            }
        }
    }
}
