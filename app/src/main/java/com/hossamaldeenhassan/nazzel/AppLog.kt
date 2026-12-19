package com.hossamaldeenhassan.nazzel

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ring buffer of what the app did and what broke, mirror image on disk so it survives a crash. */
object AppLog {
    data class Entry(val time: Long, val tag: String, val message: String)

    private const val MAX = 400
    private const val MAX_FILE_BYTES = 256 * 1024
    private val urlRegex = Regex("https?://\\S+")
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, "nazzel.log")
        file = f
        runCatching {
            if (f.exists()) {
                // Read only the tail so a long-lived log cannot exhaust memory.
                val bytes = f.readBytes()
                val tailBytes = if (bytes.size > MAX_FILE_BYTES) {
                    bytes.copyOfRange(bytes.size - MAX_FILE_BYTES, bytes.size)
                } else bytes
                val tail = String(tailBytes, Charsets.UTF_8).lines().takeLast(MAX)
                _entries.value = tail.map { line ->
                    Entry(0L, "", line)
                }
            }
        }
    }

    private fun sanitize(message: String): String =
        urlRegex.replace(message) { m ->
            val host = runCatching { java.net.URI(m.value).host }.getOrNull()
            if (host.isNullOrBlank()) "[link]" else "[link host=" + host + "]"
        }.take(500)

    fun add(tag: String, message: String) {
        val clean = sanitize(message)
        val e = Entry(System.currentTimeMillis(), tag, clean)
        synchronized(this) {
            _entries.value = (_entries.value + e).takeLast(MAX)
            runCatching {
                val f = file ?: return@runCatching
                if (f.exists() && f.length() > MAX_FILE_BYTES) {
                    val keep = _entries.value.takeLast(MAX / 2)
                    f.writeText(keep.joinToString("\n") { old ->
                        if (old.time == 0L) old.message
                        else fmt.format(Date(old.time)) + " [" + old.tag + "] " + old.message
                    } + "\n")
                }
                f.appendText(fmt.format(Date(e.time)) + " [" + tag + "] " + clean + "\n")
            }
        }
    }

    fun error(tag: String, message: String, t: Throwable? = null) {
        add(tag, if (t == null) message else message + ": " + t.javaClass.simpleName + ": " + (t.message ?: ""))
    }

    fun dump(): String = _entries.value.joinToString("\n") { e ->
        if (e.time == 0L) e.message else fmt.format(Date(e.time)) + " [" + e.tag + "] " + e.message
    }

    fun clear() {
        synchronized(this) {
            _entries.value = emptyList()
            runCatching { file?.writeText("") }
        }
    }
}
