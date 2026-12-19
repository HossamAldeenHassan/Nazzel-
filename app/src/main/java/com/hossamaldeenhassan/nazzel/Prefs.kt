package com.hossamaldeenhassan.nazzel

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow

/** All persisted settings. Values are exposed as StateFlows so Compose recomposes. */
object Prefs {
    private lateinit var sp: SharedPreferences

    lateinit var language: MutableStateFlow<String>
        private set
    lateinit var accent: MutableStateFlow<String>
        private set
    lateinit var autoUpdate: MutableStateFlow<Boolean>
        private set
    lateinit var lastUpdateCheck: MutableStateFlow<Long>
        private set
    lateinit var toolVersion: MutableStateFlow<String>
        private set

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("nazzel_prefs", Context.MODE_PRIVATE)
        language = MutableStateFlow(sp.getString("lang", "ar") ?: "ar")
        accent = MutableStateFlow(sp.getString("accent", "blue") ?: "blue")
        autoUpdate = MutableStateFlow(sp.getBoolean("auto_update", false))
        lastUpdateCheck = MutableStateFlow(sp.getLong("last_update_check", 0L))
        toolVersion = MutableStateFlow(sp.getString("tool_version", "") ?: "")
    }

    fun setLanguage(v: String) { language.value = v; sp.edit().putString("lang", v).apply() }
    fun setAccent(v: String) { accent.value = v; sp.edit().putString("accent", v).apply() }
    fun setAutoUpdate(v: Boolean) { autoUpdate.value = v; sp.edit().putBoolean("auto_update", v).apply() }
    fun setLastUpdateCheck(v: Long) { lastUpdateCheck.value = v; sp.edit().putLong("last_update_check", v).apply() }
    fun setToolVersion(v: String) { toolVersion.value = v; sp.edit().putString("tool_version", v).apply() }
}
