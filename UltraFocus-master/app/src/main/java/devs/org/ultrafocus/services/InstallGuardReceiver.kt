package devs.org.ultrafocus.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import devs.org.ultrafocus.utils.AwayModeManager
import devs.org.ultrafocus.utils.InstallGuardManager

/**
 * Re-checks the timed Device Owner features (Install Guard + Away mode) on: our own alarm
 * ticks, boot, app update, and clock/timezone changes. evaluate() is idempotent, so firing
 * for any of these is harmless.
 */
class InstallGuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        AwayModeManager.noteAlarm(app)
        InstallGuardManager.evaluate(app)
        AwayModeManager.evaluate(app)
    }
}
