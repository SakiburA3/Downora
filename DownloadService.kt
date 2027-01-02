package app.trisave

import android.app.*
import android.content.Intent
import android.os.*

// Keeps the app alive and shows progress while a download runs.
class DownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lock: PowerManager.WakeLock? = null
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(i: Intent?): IBinder? = null

    private fun note(title: String, progress: Int?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
        if (progress != null) b.setProgress(100, progress, progress == 0).setOngoing(true)
        else b.setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true)
        return b.build()
    }

    private val tick = object : Runnable {
        var last: Job? = null
        override fun run() {
            val job = Jobs.map.values.firstOrNull { it.status == "running" }
            if (job != null) {
                last = job
                manager.notify(1, note("Downora: ${job.progress}%", job.progress))
                handler.postDelayed(this, 1000)
            } else {
                when (last?.status) {
                    "done" -> manager.notify(2, note("Download complete", null))
                    "error" -> manager.notify(2, note("Download failed", null))
                }
                stopSelf()
            }
        }
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        manager.createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note("Downora", 0))
        if (lock == null) lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "downora:download").apply { acquire(60 * 60 * 1000L) }
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        lock?.let { if (it.isHeld) it.release() }
    }
}
