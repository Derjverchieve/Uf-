package devs.org.ultrafocus.utils

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.UserManager
import devs.org.ultrafocus.services.DeviceAdmin

/**
 * Protections shared by every timed Device Owner feature (Install Guard, Away mode).
 * They are ON while ANY feature is active and OFF only when all of them are idle, so one
 * feature ending can never strip the protection another one still needs.
 *
 *  - Date/time settings locked (and auto time forced on): stops "move the clock forward".
 *  - Strict build only: Force stop / Clear data blocked on UltraFocus itself.
 *
 * Never touches adb/debugging or factory reset.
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

        val anyActive = InstallGuardManager.isEnabled(ctx) || AwayModeManager.isActive(ctx)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            InstallGuardManager.setRestriction(um, dpm, admin, DISALLOW_CONFIG_DATE_TIME, anyActive)
        }
        if (anyActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!dpm.getAutoTimeEnabled(admin)) dpm.setAutoTimeEnabled(admin, true)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val protect = anyActive && !InstallGuardManager.isTestBuild(ctx)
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
