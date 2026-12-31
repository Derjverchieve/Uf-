package devs.org.ultrafocus.utils

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.UserManager
import devs.org.ultrafocus.services.DeviceAdmin

/**
 * The ONE place that decides every Device Owner restriction, from the combined state of
 * Install Guard and Away mode, so one feature ending can never strip protection the other
 * still needs.
 *
 *  - App installs blocked: while Install Guard is locked, and (strict build) during Away mode.
 *  - STRICT BUILD ONLY, while a timed lock is holding: USB debugging / adb is switched off
 *    (DISALLOW_DEBUGGING_FEATURES). Every lock is time-bounded (Away max 10 days, Install Guard
 *    window or 7-day failsafe), the restriction lifts with it, and you re-enable USB debugging
 *    in Developer options afterwards. The test build NEVER touches this: adb is your way out.
 *  - Date/time locked and auto time/time zone forced on, while anything is active.
 *  - STRICT BUILD ONLY: Force stop / Clear data blocked on UltraFocus itself.
 *
 * Never touches factory reset.
 */
object DoProtection {

    // UserManager.DISALLOW_CONFIG_DATE_TIME (API 28). Literal so minSdk 26 lint stays quiet.
    private const val DISALLOW_CONFIG_DATE_TIME = "no_config_date_time"

    @Synchronized
    fun sync(context: Context) {
        val ctx = context.applicationContext
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return
        val admin = ComponentName(ctx, DeviceAdmin::class.java)
        val um = ctx.getSystemService(UserManager::class.java) ?: return

        val test = InstallGuardManager.isTestBuild(ctx)
        val guardLocked = InstallGuardManager.installsLockedByGuard(ctx)
        val awayActive = AwayModeManager.isActive(ctx)
        val anyActive = InstallGuardManager.isEnabled(ctx) || awayActive

        // Installs: Install Guard decides; in the strict build Away also locks them, so a
        // modified build can't be sideloaded to cut a session short.
        val installLocked = guardLocked || (awayActive && !test)
        for (r in InstallGuardManager.INSTALL_RESTRICTIONS) {
            InstallGuardManager.setRestriction(um, dpm, admin, r, installLocked)
        }

        // adb off while a timed lock holds (strict only). Always lifted when the lock ends.
        val debugBlocked = !test && (guardLocked || awayActive)
        InstallGuardManager.setRestriction(um, dpm, admin, UserManager.DISALLOW_DEBUGGING_FEATURES, debugBlocked)

        // Stop "just change the clock forward" from skipping a timer.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            InstallGuardManager.setRestriction(um, dpm, admin, DISALLOW_CONFIG_DATE_TIME, anyActive)
        }
        if (anyActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!dpm.getAutoTimeEnabled(admin)) dpm.setAutoTimeEnabled(admin, true)
                if (!dpm.getAutoTimeZoneEnabled(admin)) dpm.setAutoTimeZoneEnabled(admin, true)
            } catch (_: Exception) {
            }
        }

        // As Device Owner we can grant ourselves the notification permission (Android 13+),
        // so the Away mode countdown notification always shows.
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                dpm.setPermissionGrantState(
                    admin,
                    ctx.packageName,
                    "android.permission.POST_NOTIFICATIONS",
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            } catch (_: Exception) {
            }
        }

        // Strict build only: block Force stop / Clear data on UltraFocus.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val protect = anyActive && !test
            try {
                dpm.setUserControlDisabledPackages(
                    admin,
                    if (protect) listOf(ctx.packageName) else emptyList()
                )
            } catch (_: Exception) {
            }
        }
    }
}
