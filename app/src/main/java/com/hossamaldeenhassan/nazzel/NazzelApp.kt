package com.hossamaldeenhassan.nazzel

import android.app.Application

class NazzelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        AppLog.init(this)
        AppLog.add("APP", "start v" + BuildConfig.VERSION_NAME)
        // Warm up the bundled yt-dlp so the first fetch is not slow. Failures are logged, not fatal.
        Engine.warmUp(this)
    }
}
