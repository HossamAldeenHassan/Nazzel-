package com.hossamaldeenhassan.nazzel

import android.app.Application

class NazzelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Keep process startup independent from the bundled yt-dlp/FFmpeg
        // runtime. Engine initializes those native tools lazily on IO when
        // the user first fetches, downloads, or updates them; a tool/native
        // library failure must not prevent the UI from opening.
        runCatching { Prefs.init(this) }
        runCatching {
            AppLog.init(this)
            AppLog.add("APP", "start v" + BuildConfig.VERSION_NAME)
        }
    }
}
