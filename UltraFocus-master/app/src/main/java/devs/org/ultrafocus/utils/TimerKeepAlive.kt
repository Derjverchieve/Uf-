package devs.org.ultrafocus.utils

import android.content.Context
import android.content.Intent
import devs.org.ultrafocus.services.TimerKeepAliveService

/**
 * Decides when the always-on timer service is needed and starts it. It does NOT depend on the
 * accessibility service or on alarms (ROMs cancel/delay those), so schedules, Away mode and
 * Install Guard windows fire on time. Safe to call as often as you like.
 */
object TimerKeepAlive {

    private const val ENSURE_EVERY_MS = 20_000L
    private var lastEnsureAt = 0L

    /** Anything that needs a clock watcher right now? */
    fun isNeeded(ctx: Context): Boolean =
        AwayModeManager.isActive(ctx) ||
            InstallGuardManager.isEnabled(ctx) ||
            AwayModeManager.hasEnabledSchedules(ctx)

    @Synchronized
    fun ensure(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastEnsureAt < ENSURE_EVERY_MS) return
        lastEnsureAt = now
        val ctx = context.applicationContext
        if (!isNeeded(ctx) || TimerKeepAliveService.running) return
        try {
            ctx.startForegroundService(Intent(ctx, TimerKeepAliveService::class.java))
        } catch (e: Exception) {
            // e.g. started from the background where Android refuses. Retried on the next call.
            AwayModeManager.noteError("KeepAlive start", e)
        }
    }
}
