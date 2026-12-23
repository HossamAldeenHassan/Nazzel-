package com.hossamaldeenhassan.nazzel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

enum class BatchItemStatus { QUEUED, RUNNING, DONE, FAILED, SKIPPED, CANCELLED }

data class BatchItemState(
    val index: Int,
    val host: String,
    val title: String = "",
    val status: BatchItemStatus = BatchItemStatus.QUEUED,
    val progress: Int = 0,
    val approxBytes: Long = 0L,
    val doneName: String? = null,
    val sizeBytes: Long = 0L,
    val errorRes: Int? = null,
    val errorDetail: String? = null
)

data class DlState(
    val running: Boolean = false,
    val progress: Int = 0,
    val stageRes: Int = R.string.dl_starting,
    val errorRes: Int? = null,
    val errorDetail: String? = null,
    val doneName: String? = null,
    val items: List<BatchItemState> = emptyList(),
    val finished: Boolean = false
) {
    val doneCount: Int get() = items.count { it.status == BatchItemStatus.DONE }
    val failedCount: Int get() = items.count { it.status == BatchItemStatus.FAILED }
    val skippedCount: Int get() = items.count { it.status == BatchItemStatus.SKIPPED }
    val cancelledCount: Int get() = items.count { it.status == BatchItemStatus.CANCELLED }
}

/** Single source of truth the UI watches while downloads run. */
object DownloadBus {
    val state = MutableStateFlow(DlState())
}

/**
 * Foreground download service. One link and a batch share this path: items
 * run one after another at one quality, a failed item is marked and the
 * rest continue, "skip current" cancels only the running item, and
 * "cancel all" stops the batch. Links themselves are never logged or put
 * in notifications/history — only the host and the resulting file name.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var currentItemJob: Job? = null
    @Volatile private var skipCurrentRequested = false
    @Volatile private var cancelAllRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        runCatching { HistoryStore.init(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelAllRequested = true
                job?.cancel()
                if (job?.isActive != true) {
                    DownloadBus.state.value = DownloadBus.state.value.copy(
                        running = false, finished = true,
                        items = DownloadBus.state.value.items.map {
                            if (it.status == BatchItemStatus.QUEUED ||
                                it.status == BatchItemStatus.RUNNING
                            ) it.copy(status = BatchItemStatus.CANCELLED) else it
                        }
                    )
                    stopSelfSafely()
                }
                return START_NOT_STICKY
            }
            ACTION_SKIP_CURRENT -> {
                skipCurrentRequested = true
                currentItemJob?.cancel()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val urls = intent.getStringArrayListExtra(EXTRA_URLS)
                    ?: intent.getStringExtra(EXTRA_URL)?.let { arrayListOf(it) }
                    ?: arrayListOf()
                val names = intent.getStringArrayListExtra(EXTRA_NAMES) ?: arrayListOf()
                val titles = intent.getStringArrayListExtra(EXTRA_TITLES) ?: arrayListOf()
                val approx = intent.getLongArrayExtra(EXTRA_APPROX) ?: LongArray(0)
                val skip = intent.getBooleanArrayExtra(EXTRA_SKIP) ?: BooleanArray(0)
                val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
                val audio = intent.getBooleanExtra(EXTRA_AUDIO, false)
                if (urls.isNotEmpty()) {
                    startBatch(urls, names, titles, approx, skip, height, audio)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun updateItem(index: Int, transform: (BatchItemState) -> BatchItemState) {
        val st = DownloadBus.state.value
        val items = st.items.map { if (it.index == index) transform(it) else it }
        val overall = if (items.isEmpty()) st.progress else {
            items.sumOf {
                when (it.status) {
                    BatchItemStatus.DONE, BatchItemStatus.FAILED,
                    BatchItemStatus.SKIPPED, BatchItemStatus.CANCELLED -> 100
                    BatchItemStatus.RUNNING -> it.progress
                    BatchItemStatus.QUEUED -> 0
                }
            } / items.size
        }
        DownloadBus.state.value = st.copy(items = items, progress = overall.coerceIn(0, 100))
    }

    private fun startBatch(
        urls: List<String>,
        names: List<String>,
        titles: List<String>,
        approx: LongArray,
        skip: BooleanArray,
        height: Int,
        audio: Boolean
    ) {
        if (job?.isActive == true) return
        skipCurrentRequested = false
        cancelAllRequested = false
        val initial = urls.mapIndexed { i, url ->
            BatchItemState(
                index = i,
                host = Uri.parse(url).host ?: "?",
                title = titles.getOrNull(i).orEmpty(),
                status = if (skip.getOrElse(i) { false }) {
                    BatchItemStatus.SKIPPED
                } else BatchItemStatus.QUEUED,
                approxBytes = approx.getOrElse(i) { 0L }
            )
        }
        DownloadBus.state.value = DlState(
            running = true, progress = 0, stageRes = R.string.dl_starting,
            items = initial, finished = false
        )
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(0, getString(R.string.dl_starting), true),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        job = scope.launch {
            var lastDoneName: String? = null
            var lastErrorRes: Int? = null
            var lastErrorDetail: String? = null
            try {
                urls.forEachIndexed { i, url ->
                    if (cancelAllRequested) {
                        updateItem(i) {
                            if (it.status == BatchItemStatus.QUEUED) {
                                it.copy(status = BatchItemStatus.CANCELLED)
                            } else it
                        }
                        return@forEachIndexed
                    }
                    if (initial[i].status == BatchItemStatus.SKIPPED) {
                        HistoryStore.add(
                            "download",
                            initial[i].title.ifBlank { initial[i].host },
                            "duplicate skipped", initial[i].approxBytes, "skipped"
                        )
                        return@forEachIndexed
                    }
                    skipCurrentRequested = false
                    updateItem(i) { it.copy(status = BatchItemStatus.RUNNING, progress = 0) }
                    val itemJob = launch {
                      try {
                        val outcome = Engine.download(
                            this@DownloadService, url, Quality(height, audio, 0L),
                            displayNameBase = names.getOrNull(i)?.takeIf { it.isNotBlank() },
                            sourceTitle = initial[i].title.takeIf { it.isNotBlank() }
                        ) { pct ->
                            updateItem(i) { it.copy(progress = pct) }
                            val overall = DownloadBus.state.value.progress
                            notify(
                                buildNotification(
                                    overall,
                                    getString(R.string.dl_progress, overall), false
                                )
                            )
                        }
                        lastDoneName = outcome.name
                        updateItem(i) {
                            it.copy(
                                status = BatchItemStatus.DONE, progress = 100,
                                doneName = outcome.name, sizeBytes = outcome.sizeBytes
                            )
                        }
                        HistoryStore.add(
                            "download", outcome.name, initial[i].host,
                            outcome.sizeBytes, "done"
                        )
                        AppLog.add("DL", "done " + outcome.name)
                      } catch (e: CancellationException) {
                        throw e
                      } catch (e: NazzelError) {
                        // A failed link is skipped, never fatal to the batch.
                        lastErrorRes = e.msgRes
                        lastErrorDetail = e.detail
                        AppLog.error("DL", "item failed res=" + e.msgRes, e)
                        updateItem(i) {
                            it.copy(
                                status = BatchItemStatus.FAILED,
                                errorRes = e.msgRes, errorDetail = e.detail
                            )
                        }
                        HistoryStore.add(
                            "download",
                            initial[i].title.ifBlank { initial[i].host },
                            initial[i].host, initial[i].approxBytes, "failed"
                        )
                      } catch (t: Throwable) {
                        lastErrorRes = R.string.err_generic
                        lastErrorDetail = t.message
                        AppLog.error("DL", "item failed unexpected", t)
                        updateItem(i) {
                            it.copy(
                                status = BatchItemStatus.FAILED,
                                errorRes = R.string.err_generic,
                                errorDetail = t.message
                            )
                        }
                        HistoryStore.add(
                            "download",
                            initial[i].title.ifBlank { initial[i].host },
                            initial[i].host, initial[i].approxBytes, "failed"
                        )
                      }
                    }
                    currentItemJob = itemJob
                    try {
                        itemJob.join()
                    } catch (e: CancellationException) {
                        // The batch job itself was cancelled; per-item state
                        // is settled in the outer catch below.
                        throw e
                    }
                    if (itemJob.isCancelled) {
                        val status = if (cancelAllRequested) {
                            BatchItemStatus.CANCELLED
                        } else BatchItemStatus.SKIPPED
                        updateItem(i) { it.copy(status = status) }
                        HistoryStore.add(
                            "download",
                            initial[i].title.ifBlank { initial[i].host },
                            initial[i].host, initial[i].approxBytes,
                            if (status == BatchItemStatus.CANCELLED) "cancelled" else "skipped"
                        )
                    }
                }
            } catch (e: CancellationException) {
                val st = DownloadBus.state.value
                DownloadBus.state.value = st.copy(
                    items = st.items.map {
                        if (it.status == BatchItemStatus.QUEUED ||
                            it.status == BatchItemStatus.RUNNING
                        ) it.copy(status = BatchItemStatus.CANCELLED) else it
                    }
                )
            } finally {
                currentItemJob = null
                val st = DownloadBus.state.value
                val anyDone = st.items.any { it.status == BatchItemStatus.DONE }
                val firstFailed = st.items.firstOrNull { it.status == BatchItemStatus.FAILED }
                DownloadBus.state.value = st.copy(
                    running = false,
                    finished = true,
                    progress = if (st.items.isEmpty()) st.progress else 100,
                    stageRes = if (anyDone) R.string.dl_done else R.string.dl_starting,
                    doneName = lastDoneName
                        ?: st.items.lastOrNull { it.doneName != null }?.doneName,
                    // Single-link callers (compress-from-link) rely on
                    // errorRes when nothing succeeded.
                    errorRes = if (!anyDone) firstFailed?.errorRes ?: lastErrorRes else null,
                    errorDetail = if (!anyDone) firstFailed?.errorDetail ?: lastErrorDetail else null
                )
                val summary = DownloadBus.state.value
                notify(
                    buildNotification(
                        100,
                        if (summary.doneCount > 0) {
                            getString(R.string.dl_done) + " " +
                                summary.doneCount + "/" + summary.items.size
                        } else getString(summary.errorRes ?: R.string.err_generic),
                        false, true
                    )
                )
                ServiceCompat.stopForeground(
                    this@DownloadService, ServiceCompat.STOP_FOREGROUND_DETACH
                )
                stopSelf()
            }
        }
        job?.invokeOnCompletion { cause ->
            if (cause != null && cause !is CancellationException) {
                AppLog.error("DL", "batch ended unexpectedly", cause)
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

    private fun buildNotification(
        progress: Int, text: String, ongoing: Boolean, finished: Boolean = false
    ): Notification {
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
        const val ACTION_SKIP_CURRENT = "com.hossamaldeenhassan.nazzel.SKIP_CURRENT"
        const val EXTRA_URL = "url"
        const val EXTRA_URLS = "urls"
        const val EXTRA_NAMES = "names"
        const val EXTRA_TITLES = "titles"
        const val EXTRA_APPROX = "approx"
        const val EXTRA_SKIP = "skip"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_AUDIO = "audio"

        fun start(ctx: Context, url: String, height: Int, audio: Boolean) {
            startBatch(ctx, listOf(url), emptyList(), emptyList(), LongArray(0),
                BooleanArray(0), height, audio)
        }

        fun startBatch(
            ctx: Context,
            urls: List<String>,
            names: List<String>,
            titles: List<String>,
            approx: LongArray,
            skip: BooleanArray,
            height: Int,
            audio: Boolean
        ) {
            val i = Intent(ctx, DownloadService::class.java).apply {
                action = ACTION_START
                putStringArrayListExtra(EXTRA_URLS, ArrayList(urls))
                putStringArrayListExtra(EXTRA_NAMES, ArrayList(names))
                putStringArrayListExtra(EXTRA_TITLES, ArrayList(titles))
                putExtra(EXTRA_APPROX, approx)
                putExtra(EXTRA_SKIP, skip)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_AUDIO, audio)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            val i = Intent(ctx, DownloadService::class.java).apply { action = ACTION_CANCEL }
            runCatching { ctx.startService(i) }
        }

        fun skipCurrent(ctx: Context) {
            val i = Intent(ctx, DownloadService::class.java).apply {
                action = ACTION_SKIP_CURRENT
            }
            runCatching { ctx.startService(i) }
        }
    }
}
