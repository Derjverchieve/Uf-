package devs.org.ultrafocus.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import devs.org.ultrafocus.activities.AwayModeActivity
import devs.org.ultrafocus.utils.AwayModeManager
import devs.org.ultrafocus.utils.InstallGuardManager
import devs.org.ultrafocus.utils.TimerKeepAlive

/**
 * Always-on (foreground) clock watcher for the timed Device Owner features. Every 5 s it
 * re-evaluates Install Guard and Away mode (including starting due schedules). Stops itself
 * when nothing needs it (no schedules, Away off, Install Guard off).
 */
class TimerKeepAliveService : Service() {

    companion object {
        @Volatile
        var running = false
        private const val CHANNEL = "timer_keepalive"
        private const val NOTIF_ID = 7303
        private const val TICK_MS = 5_000L

        // ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE (API 34), as a literal so older SDKs compile.
        private const val TYPE_SPECIAL_USE = 0x40000000
    }

    private var thread: HandlerThread? = null
    private var bg: Handler? = null

    private val tick = object : Runnable {
        override fun run() {
            val app = applicationContext
            AwayModeManager.noteHeartbeat()
            try {
                InstallGuardManager.evaluate(app)
            } catch (e: Exception) {
                AwayModeManager.noteError("InstallGuard", e)
            }
            try {
                AwayModeManager.evaluate(app)
            } catch (e: Exception) {
                AwayModeManager.noteError("AwayMode", e)
            }
            if (!TimerKeepAlive.isNeeded(app)) {
                stopSelf()
                return
            }
            bg?.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        thread = HandlerThread("ultrafocus-timers").also { it.start() }
        bg = Handler(thread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startAsForeground()
        } catch (e: Exception) {
            AwayModeManager.noteError("KeepAlive foreground", e)
        }
        bg?.removeCallbacks(tick)
        bg?.post(tick)
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Timers", NotificationManager.IMPORTANCE_MIN)
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, AwayModeActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("UltraFocus timers are armed")
            .setContentText("Schedules, Away mode and Install Guard")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
    }

    override fun onDestroy() {
        running = false
        bg?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        super.onDestroy()
    }
}
