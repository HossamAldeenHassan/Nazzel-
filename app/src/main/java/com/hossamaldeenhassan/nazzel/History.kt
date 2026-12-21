package com.hossamaldeenhassan.nazzel

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One finished (or failed/skipped) download or compression, for the searchable history. */
data class HistoryEntry(
    val time: Long,
    val kind: String, // "download" | "compress"
    val title: String,
    val detail: String,
    val sizeBytes: Long,
    val status: String // "done" | "failed" | "skipped" | "cancelled"
)

/**
 * Small on-device history (newest first, capped). Stored as JSON in the
 * app's private preferences; links are never stored, only titles/hosts the
 * user already sees, so sharing a screenshot of history leaks no URLs.
 */
object HistoryStore {
    private const val PREFS = "nazzel_prefs"
    private const val KEY = "history_json"
    private const val MAX = 200

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries
    private var appCtx: Context? = null

    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        runCatching {
            val raw = appCtx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null) ?: return
            val arr = JSONArray(raw)
            val loaded = ArrayList<HistoryEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                loaded += HistoryEntry(
                    time = o.optLong("t"),
                    kind = o.optString("k", "download"),
                    title = o.optString("title"),
                    detail = o.optString("detail"),
                    sizeBytes = o.optLong("size"),
                    status = o.optString("status", "done")
                )
            }
            _entries.value = loaded.take(MAX)
        }
    }

    fun add(kind: String, title: String, detail: String, sizeBytes: Long, status: String) {
        val entry = HistoryEntry(
            System.currentTimeMillis(), kind,
            title.take(160), detail.take(240), sizeBytes, status
        )
        synchronized(this) {
            _entries.value = (listOf(entry) + _entries.value).take(MAX)
            persistLocked()
        }
    }

    fun clear() {
        synchronized(this) {
            _entries.value = emptyList()
            persistLocked()
        }
    }

    private fun persistLocked() {
        val ctx = appCtx ?: return
        runCatching {
            val arr = JSONArray()
            _entries.value.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("t", e.time).put("k", e.kind).put("title", e.title)
                        .put("detail", e.detail).put("size", e.sizeBytes)
                        .put("status", e.status)
                )
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply()
        }
    }

    fun search(query: String, kind: String?): List<HistoryEntry> {
        val q = query.trim().lowercase()
        return _entries.value.filter { e ->
            (kind == null || e.kind == kind) &&
                (q.isEmpty() || e.title.lowercase().contains(q) ||
                    e.detail.lowercase().contains(q) || e.status.contains(q))
        }
    }
}
