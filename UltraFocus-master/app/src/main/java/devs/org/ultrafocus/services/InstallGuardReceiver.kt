package devs.org.ultrafocus.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import devs.org.ultrafocus.utils.InstallGuardManager

/**
 * Re-checks the install guard on: our own alarm tick, boot, app update, and clock/timezone
 * changes. evaluate() is idempotent, so firing for any of these is harmless.
 */
class InstallGuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        InstallGuardManager.evaluate(context.applicationContext)
    }
}
