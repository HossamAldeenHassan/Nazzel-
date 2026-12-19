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
                val tail = f.readLines().takeLast(MAX)
                _entries.value = tail.map { line ->
                    Entry(0L, "", line)
                }
            }
        }
    }

    fun add(tag: String, message: String) {
        val e = Entry(System.currentTimeMillis(), tag, message)
        synchronized(this) {
            _entries.value = (_entries.value + e).takeLast(MAX)
            runCatching { file?.appendText(fmt.format(Date(e.time)) + " [" + tag + "] " + message + "\n") }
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
