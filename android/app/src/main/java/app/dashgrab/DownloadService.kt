package app.dashgrab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the app alive while the queue runs, so downloads carry on with the
 * screen locked or while you use other apps. Shows progress in a notification.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIFICATION_ID, build("Starting downloads…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DashGrab:download")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "DashGrab:download")
            .apply { acquire() }

        scope.launch {
            combine(Downloads.jobs, Downloads.joins) { j, g -> j to g }.collectLatest { (jobs, joins) ->
                val joining = joins.firstOrNull { it.state == JoinState.RUNNING }
                if (joining != null) {
                    nm.notify(
                        NOTIFICATION_ID,
                        build("Joining clips: ${joining.label} · ${(joining.progress * 100).toInt()}%", 0, 0),
                    )
                    return@collectLatest
                }
                val total = jobs.count { it.state != JobState.CANCELLED }
                val finished = jobs.count { it.state == JobState.DONE || it.state == JobState.FAILED }
                val current = jobs.firstOrNull { it.state == JobState.RUNNING }
                val text = if (current != null) {
                    "${finished + 1} of $total · ${current.req.label} · ${(current.progress * 100).toInt()}%"
                } else {
                    "$finished of $total"
                }
                nm.notify(NOTIFICATION_ID, build(text, finished, total))
            }
        }
    }

    /** Only one worker at a time; touched on the main thread only. */
    private var worker: kotlinx.coroutines.Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startWorker()
        return START_NOT_STICKY
    }

    private fun startWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            Downloads.runQueue(applicationContext)
            withContext(Dispatchers.Main) {
                worker = null
                if (Downloads.hasQueued()) {
                    // Something was added just as we finished: keep going.
                    startWorker()
                } else {
                    val jobs = Downloads.jobs.value
                    showFinished(
                        done = jobs.count { it.state == JobState.DONE },
                        failed = jobs.count { it.state == JobState.FAILED },
                    )
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun build(text: String, done: Int, total: Int): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading dash cam footage")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp())
            .apply { if (total > 0) setProgress(total, done, false) }
            .build()

    private fun showFinished(done: Int, failed: Int) {
        val text = if (failed > 0) "$done saved, $failed failed" else "$done saved to Movies/DashGrab"
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Dash cam downloads finished")
            .setContentText(text)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1
        private const val DONE_ID = 2

        fun start(context: Context) {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        }
    }
}
