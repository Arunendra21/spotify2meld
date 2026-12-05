package app.spotify2meld

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * Keeps the transfer running while the app is in the background, with a progress notification
 * (and a Stop button). Stops itself when the work finishes, then posts a "done" or
 * "needs a quick check" notification that opens the app.
 */
class TransferService : Service() {
    private lateinit var nm: NotificationManager
    private var wake: PowerManager.WakeLock? = null
    private val main = Handler(Looper.getMainLooper())
    private var lastUpdate = 0L
    private val listener: (Transfer.State) -> Unit = { s -> main.post { onState(s) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        Transfer.init(this)
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Transfer progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Transfer finished", NotificationManager.IMPORTANCE_DEFAULT))
        val n = progressNotification(Transfer.state)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID_PROGRESS, n)
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spotify2meld:transfer").apply { acquire(6 * 60 * 60 * 1000L) }
        nm.cancel(ID_DONE)
        Transfer.addListener(listener)
        onState(Transfer.state)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) Transfer.cancel()
        return START_NOT_STICKY
    }

    private fun onState(s: Transfer.State) {
        if (s.phase in Transfer.BUSY) {
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 700 || s.done == s.total) {
                lastUpdate = now
                nm.notify(ID_PROGRESS, progressNotification(s))
            }
            return
        }
        if (Transfer.running) return // a new step already started; keep going
        val (title, text) = when (s.phase) {
            Transfer.Phase.REVIEW -> "Almost done: check ${Transfer.uncertain.size} songs" to "Tap to tick the right matches and finish."
            Transfer.Phase.DONE -> "Your Meld backup is ready" to
                ((Transfer.savedName?.let { "Saved to $it. " } ?: "") + "Open Meld → Settings → Backup & restore → Restore.")
            Transfer.Phase.ERROR -> "Transfer stopped" to s.message
            else -> null to null
        }
        if (title != null) {
            nm.notify(ID_DONE, Notification.Builder(this, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp()).setAutoCancel(true).build())
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun progressNotification(s: Transfer.State): Notification {
        val title = when (s.phase) {
            Transfer.Phase.READING -> "Reading your Spotify library"
            Transfer.Phase.BUILDING -> "Writing the Meld backup"
            else -> "Finding songs on YouTube Music"
        }
        val text = if (s.total > 0) "${s.done} of ${s.total}" + (if (s.detail.isNotEmpty()) " · ${s.detail}" else "") else s.message
        val stop = PendingIntent.getService(this, 1, Intent(this, TransferService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(text)
            .setProgress(s.total, s.done, s.total == 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Transfer.openAppIntent(this),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    override fun onDestroy() {
        running = false
        Transfer.removeListener(listener)
        main.removeCallbacksAndMessages(null)
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        @Volatile var running = false
        private const val CH_PROGRESS = "progress"
        private const val CH_DONE = "done"
        private const val ID_PROGRESS = 1
        private const val ID_DONE = 2
        private const val ACTION_STOP = "app.spotify2meld.STOP"

        fun ensureRunning(ctx: Context) {
            if (running) return
            running = true // set early so a burst of progress updates starts it only once
            try {
                ctx.startForegroundService(Intent(ctx, TransferService::class.java))
            } catch (_: Exception) {
                running = false // Android refused (app fully in background); work still continues
            }
        }
    }
}
