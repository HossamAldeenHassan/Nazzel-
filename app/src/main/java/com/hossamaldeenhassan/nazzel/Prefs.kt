package com.hossamaldeenhassan.nazzel

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow

/** All persisted settings. Values are exposed as StateFlows so Compose recomposes. */
object Prefs {
    private var sp: SharedPreferences? = null

    // Eager defaults: first composition must never depend on Application
    // initialization having succeeded or on lateinit state.
    val language = MutableStateFlow("ar")
    val accent = MutableStateFlow("copper")
    val autoUpdate = MutableStateFlow(true)
    val lastUpdateCheck = MutableStateFlow(0L)
    val toolVersion = MutableStateFlow("")

    fun init(ctx: Context) {
        if (sp != null) return
        val prefs = ctx.applicationContext.getSharedPreferences("nazzel_prefs", Context.MODE_PRIVATE)
        sp = prefs
        language.value = prefs.getString("lang", "ar") ?: "ar"
        accent.value = prefs.getString("accent", "copper") ?: "copper"
        autoUpdate.value = prefs.getBoolean("auto_update", true)
        lastUpdateCheck.value = prefs.getLong("last_update_check", 0L)
        toolVersion.value = prefs.getString("tool_version", "") ?: ""
    }

    fun setLanguage(v: String) { language.value = v; sp?.edit()?.putString("lang", v)?.apply() }
    fun setAccent(v: String) { accent.value = v; sp?.edit()?.putString("accent", v)?.apply() }
    fun setAutoUpdate(v: Boolean) { autoUpdate.value = v; sp?.edit()?.putBoolean("auto_update", v)?.apply() }
    fun setLastUpdateCheck(v: Long) { lastUpdateCheck.value = v; sp?.edit()?.putLong("last_update_check", v)?.apply() }
    fun setToolVersion(v: String) { toolVersion.value = v; sp?.edit()?.putString("tool_version", v)?.apply() }
}
