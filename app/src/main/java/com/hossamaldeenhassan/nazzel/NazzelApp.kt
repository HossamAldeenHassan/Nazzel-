package com.hossamaldeenhassan.nazzel

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Persists the last uncaught crash so the next launch can show evidence. */
object CrashCapture {
    private const val FILE_NAME = "last-crash.txt"

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                File(app.filesDir, FILE_NAME).writeText(
                    "Nazzel " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")\n" +
                        "Thread: " + thread.name + "\n" + trace.take(12000)
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    fun read(ctx: Context): String? = runCatching {
        File(ctx.applicationContext.filesDir, FILE_NAME)
            .takeIf { it.isFile && it.length() > 0L }
            ?.readText()
            ?.take(12000)
    }.getOrNull()

    fun clear(ctx: Context) {
        runCatching { File(ctx.applicationContext.filesDir, FILE_NAME).delete() }
    }
}

class NazzelApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        runCatching { CrashCapture.install(this) }
    }

    override fun onCreate() {
        super.onCreate()
        // Keep process startup independent from the bundled yt-dlp/FFmpeg
        // runtime. Engine initializes those native tools lazily on IO when
        // the user first fetches, downloads, or updates them; a tool/native
        // library failure must not prevent the UI from opening.
        runCatching { Prefs.init(this) }
        runCatching { HistoryStore.init(this) }
        runCatching {
            AppLog.init(this)
            AppLog.add("APP", "start v" + BuildConfig.VERSION_NAME)
        }
    }
}
