package com.hossamaldeenhassan.nazzel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class DlState(
    val running: Boolean = false,
    val progress: Int = 0,
    val stageRes: Int = R.string.dl_starting,
    val errorRes: Int? = null,
    val errorDetail: String? = null,
    val doneName: String? = null
)

/** Single source of truth the UI watches while a download runs. */
object DownloadBus {
    val state = MutableStateFlow(DlState())
}

class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                job?.cancel()
                DownloadBus.state.value = DlState(running = false)
                stopSelfSafely()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
                val audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
                start(url, height, audio)
            }
        }
        return START_NOT_STICKY
    }

    private fun start(url: String, height: Int, audio: Boolean) {
        if (job?.isActive == true) return
        DownloadBus.state.value = DlState(running = true, progress = 0, stageRes = R.string.dl_starting)
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(0, getString(R.string.dl_starting), true),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        job = scope.launch {
            try {
                val (name, _uri) = Engine.download(this@DownloadService, url, Quality(height, audio, 0L)) { pct ->
                    val st = DownloadBus.state.value
                    val stage = if (pct >= 100) R.string.dl_merging else R.string.dl_progress
                    DownloadBus.state.value = st.copy(running = true, progress = pct, stageRes = stage)
                    notify(buildNotification(pct, getString(stage, pct), false))
                }
                DownloadBus.state.value = DlState(
                    running = false, progress = 100, stageRes = R.string.dl_done, doneName = name
                )
                notify(buildNotification(100, getString(R.string.dl_done), false, true))
                AppLog.add("DL", "done " + name)
            } catch (e: NazzelError) {
                AppLog.error("DL", "failed res=" + e.msgRes, e)
                DownloadBus.state.value = DlState(
                    running = false, errorRes = e.msgRes, errorDetail = e.detail
                )
                notify(buildNotification(0, getString(e.msgRes), false, true))
            } catch (t: Throwable) {
                AppLog.error("DL", "failed unexpected", t)
                DownloadBus.state.value = DlState(
                    running = false, errorRes = R.string.err_generic, errorDetail = t.message
                )
                notify(buildNotification(0, getString(R.string.err_generic), false, true))
            } finally {
                // Detach so the finished/error notification is not removed
                // together with the foreground notification.
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
    }

    private fun stopSelfSafely() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notify(n: Notification) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n) }
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(progress: Int, text: String, ongoing: Boolean, finished: Boolean = false): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tab_download)
            .setContentTitle(getString(R.string.dl_channel_title))
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (ongoing) b.setProgress(100, progress, progress == 0)
        if (finished) b.setAutoCancel(true)
        return b.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(
                CHANNEL_ID, getString(R.string.dl_channel), NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.dl_channel_desc) }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "downloads"
        const val NOTIF_ID = 4201
        const val ACTION_START = "com.hossamaldeenhassan.nazzel.START"
        const val ACTION_CANCEL = "com.hossamaldeenhassan.nazzel.CANCEL"
        const val EXTRA_URL = "url"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_AUDIO = "audio"

        fun start(ctx: Context, url: String, height: Int, audio: Boolean) {
            val i = Intent(ctx, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_AUDIO, audio)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            val i = Intent(ctx, DownloadService::class.java).apply { action = ACTION_CANCEL }
            runCatching { ctx.startService(i) }
        }
    }
}
