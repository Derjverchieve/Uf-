package devs.org.ultrafocus.utils

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.UserManager
import devs.org.ultrafocus.services.DeviceAdmin
import devs.org.ultrafocus.services.InstallGuardReceiver

/**
 * Timed install lock. Needs UltraFocus to be the Device Owner.
 *
 *   LOCKED      installs blocked, nothing pending
 *   COOLDOWN    you asked for a window; installs still blocked until it opens
 *   WINDOW_OPEN installs allowed until the window closes, then back to LOCKED
 *
 * LESSONS FROM GATEKEEPER (its cooldown restarted forever and the window never opened):
 *  1. A window closing NEVER starts another cooldown. Only an explicit request does.
 *  2. Every deadline is an absolute timestamp, re-derived from prefs on each evaluate().
 *     Nothing depends on a running timer surviving.
 *  3. Hard caps: a pending wait is clamped to maxCooldownMs, and a FAILSAFE window
 *     opens by itself if none has happened for failsafeMs. You can't be locked out forever.
 *  4. We never touch DISALLOW_DEBUGGING_FEATURES or DISALLOW_FACTORY_RESET,
 *     so adb and a factory reset always remain as last-resort exits.
 *  5. A TEST build (APK flagged android:testOnly, i.e. the debug build) uses minute-long
 *     timers, can drop the guard / Device Owner at any time, and skips the anti-clear-data
 *     protection. The strict build only lets you disable or release during an open window.
 */
object InstallGuardManager {

    enum class Phase { OFF, LOCKED, COOLDOWN, WINDOW_OPEN }

    data class Timing(
        val cooldownMs: Long,
        val windowMs: Long,
        val failsafeMs: Long,
        val maxCooldownMs: Long
    )

    data class Snapshot(
        val phase: Phase,
        val isDeviceOwner: Boolean,
        val isTestBuild: Boolean,
        val timing: Timing,
        val openAt: Long,
        val closeAt: Long,
        val failsafeAt: Long,
        val canDisable: Boolean
    )

    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private const val DAY = 24 * HOUR

    private val TEST_TIMING = Timing(
        cooldownMs = 2 * MIN,
        windowMs = 3 * MIN,
        failsafeMs = 15 * MIN,
        maxCooldownMs = 5 * MIN
    )
    private val STRICT_TIMING = Timing(
        cooldownMs = 1 * DAY,
        windowMs = 15 * MIN,
        failsafeMs = 7 * DAY,
        maxCooldownMs = 3 * DAY
    )

    private const val PREFS = "ultrafocus_install_guard"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_REQUESTED_AT = "requested_at"
    private const val KEY_OPEN_AT = "open_at"
    private const val KEY_CLOSE_AT = "close_at"
    private const val KEY_LAST_WINDOW_AT = "last_window_at"

    const val ACTION_TICK = "devs.org.ultrafocus.INSTALL_GUARD_TICK"
    private const val ALARM_REQUEST_CODE = 7301
    private const val HEARTBEAT_MS = 15 * MIN

    private val INSTALL_RESTRICTIONS = arrayOf(
        UserManager.DISALLOW_INSTALL_APPS,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
    )

    // UserManager.DISALLOW_CONFIG_DATE_TIME (API 28). Literal so minSdk 26 lint stays quiet.
    private const val DISALLOW_CONFIG_DATE_TIME = "no_config_date_time"

    // In-memory only: what we last pushed to the system / alarm manager.
    private var lastApplied: Phase? = null
    private var scheduledAt: Long = 0L

    // ── Config ────────────────────────────────────────────────────────────

    fun isTestBuild(ctx: Context): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_TEST_ONLY) != 0

    fun timing(ctx: Context): Timing = if (isTestBuild(ctx)) TEST_TIMING else STRICT_TIMING

    fun isDeviceOwner(ctx: Context): Boolean = try {
        ctx.getSystemService(DevicePolicyManager::class.java)
            ?.isDeviceOwnerApp(ctx.packageName) == true
    } catch (_: Exception) {
        false
    }

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ── Core: derive the phase from timestamps and enforce it ─────────────

    @Synchronized
    fun evaluate(context: Context): Phase {
        val ctx = context.applicationContext
        val p = prefs(ctx)

        if (!p.getBoolean(KEY_ENABLED, false)) {
            // Guard off: make sure no restrictions are left behind (e.g. after "clear data").
            if (lastApplied != Phase.OFF && applyPolicy(ctx, Phase.OFF)) lastApplied = Phase.OFF
            return Phase.OFF
        }

        val t = timing(ctx)
        val now = System.currentTimeMillis()
        var openAt = p.getLong(KEY_OPEN_AT, 0L)
        var closeAt = p.getLong(KEY_CLOSE_AT, 0L)
        var requestedAt = p.getLong(KEY_REQUESTED_AT, 0L)
        var lastWindowAt = p.getLong(KEY_LAST_WINDOW_AT, 0L)
        var dirty = false

        // Seed, or clock moved backwards.
        if (lastWindowAt <= 0L || lastWindowAt > now) {
            lastWindowAt = now
            dirty = true
        }

        // Hard cap on any pending wait (also covers clock changes / corrupted prefs).
        if (openAt > 0L && openAt - now > t.maxCooldownMs) {
            openAt = now + t.maxCooldownMs
            closeAt = openAt + t.windowMs
            dirty = true
        }
        if (openAt > 0L && closeAt <= openAt) {
            closeAt = openAt + t.windowMs
            dirty = true
        }

        // Failsafe: no window for too long -> open one on our own.
        val windowStarted = openAt > 0L && now >= openAt
        if (!windowStarted && now - lastWindowAt >= t.failsafeMs) {
            openAt = now
            closeAt = now + t.windowMs
            dirty = true
        }

        // Window over -> back to idle LOCKED. Does NOT start a new cooldown.
        if (openAt > 0L && now >= closeAt) {
            lastWindowAt = closeAt
            openAt = 0L
            closeAt = 0L
            requestedAt = 0L
            dirty = true
        }

        if (dirty) {
            p.edit()
                .putLong(KEY_OPEN_AT, openAt)
                .putLong(KEY_CLOSE_AT, closeAt)
                .putLong(KEY_REQUESTED_AT, requestedAt)
                .putLong(KEY_LAST_WINDOW_AT, lastWindowAt)
                .commit()
        }

        val phase = when {
            openAt > 0L && now >= openAt -> Phase.WINDOW_OPEN
            openAt > 0L -> Phase.COOLDOWN
            else -> Phase.LOCKED
        }

        if (phase != lastApplied && applyPolicy(ctx, phase)) lastApplied = phase

        val nextEvent = when (phase) {
            Phase.COOLDOWN -> openAt
            Phase.WINDOW_OPEN -> closeAt
            else -> lastWindowAt + t.failsafeMs
        }
        scheduleAlarm(ctx, nextEvent, now)
        return phase
    }

    // ── User actions ──────────────────────────────────────────────────────

    /** Turn the guard on. Requires Device Owner. Starts LOCKED. */
    @Synchronized
    fun enable(ctx: Context): Boolean {
        if (!isDeviceOwner(ctx)) return false
        prefs(ctx).edit()
            .putBoolean(KEY_ENABLED, true)
            .putLong(KEY_LAST_WINDOW_AT, System.currentTimeMillis())
            .remove(KEY_OPEN_AT)
            .remove(KEY_CLOSE_AT)
            .remove(KEY_REQUESTED_AT)
            .commit()
        lastApplied = null
        evaluate(ctx)
        return true
    }

    /** Ask for an install window. Only works from LOCKED (idle). */
    @Synchronized
    fun requestWindow(ctx: Context): Boolean {
        if (evaluate(ctx) != Phase.LOCKED) return false
        val t = timing(ctx)
        val now = System.currentTimeMillis()
        val openAt = now + t.cooldownMs
        prefs(ctx).edit()
            .putLong(KEY_REQUESTED_AT, now)
            .putLong(KEY_OPEN_AT, openAt)
            .putLong(KEY_CLOSE_AT, openAt + t.windowMs)
            .commit()
        evaluate(ctx)
        return true
    }

    /** Withdraw a pending request (costs nothing). */
    @Synchronized
    fun cancelRequest(ctx: Context): Boolean {
        if (evaluate(ctx) != Phase.COOLDOWN) return false
        prefs(ctx).edit()
            .remove(KEY_OPEN_AT)
            .remove(KEY_CLOSE_AT)
            .remove(KEY_REQUESTED_AT)
            .commit()
        evaluate(ctx)
        return true
    }

    /** Re-lock right now instead of waiting for the window to run out. */
    @Synchronized
    fun closeWindowNow(ctx: Context): Boolean {
        if (evaluate(ctx) != Phase.WINDOW_OPEN) return false
        prefs(ctx).edit()
            .putLong(KEY_LAST_WINDOW_AT, System.currentTimeMillis())
            .remove(KEY_OPEN_AT)
            .remove(KEY_CLOSE_AT)
            .remove(KEY_REQUESTED_AT)
            .commit()
        evaluate(ctx)
        return true
    }

    /** Test build: any time. Strict build: only while a window is open (or guard already off). */
    @Synchronized
    fun canDisable(ctx: Context): Boolean {
        if (isTestBuild(ctx)) return true
        val phase = evaluate(ctx)
        return phase == Phase.OFF || phase == Phase.WINDOW_OPEN
    }

    /** Turn the guard off and remove every restriction it set. */
    @Synchronized
    fun disable(ctx: Context): Boolean {
        if (!canDisable(ctx)) return false
        prefs(ctx).edit().clear().commit()
        cancelAlarm(ctx)
        lastApplied = null
        evaluate(ctx) // OFF path strips restrictions
        return true
    }

    /** Give up Device Owner entirely. Same gate as [canDisable]. */
    @Synchronized
    fun releaseDeviceOwner(ctx: Context): Boolean {
        if (!canDisable(ctx)) return false
        disable(ctx)
        return try {
            val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
            if (!dpm.isDeviceOwnerApp(ctx.packageName)) return false
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(ctx.packageName)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun snapshot(ctx: Context): Snapshot {
        val phase = evaluate(ctx)
        val p = prefs(ctx)
        val t = timing(ctx)
        return Snapshot(
            phase = phase,
            isDeviceOwner = isDeviceOwner(ctx),
            isTestBuild = isTestBuild(ctx),
            timing = t,
            openAt = p.getLong(KEY_OPEN_AT, 0L),
            closeAt = p.getLong(KEY_CLOSE_AT, 0L),
            failsafeAt = p.getLong(KEY_LAST_WINDOW_AT, 0L) + t.failsafeMs,
            canDisable = canDisable(ctx)
        )
    }

    // ── Enforcement ───────────────────────────────────────────────────────

    /** @return true if we are Device Owner and the policy was pushed. */
    private fun applyPolicy(ctx: Context, phase: Phase): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return false
        val admin = ComponentName(ctx, DeviceAdmin::class.java)
        val um = ctx.getSystemService(UserManager::class.java) ?: return false

        val installLocked = phase == Phase.LOCKED || phase == Phase.COOLDOWN
        val timeLocked = phase != Phase.OFF

        for (r in INSTALL_RESTRICTIONS) setRestriction(um, dpm, admin, r, installLocked)

        // Stop "just change the clock forward" from skipping the cooldown.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setRestriction(um, dpm, admin, DISALLOW_CONFIG_DATE_TIME, timeLocked)
        }
        if (timeLocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                if (!dpm.getAutoTimeEnabled(admin)) dpm.setAutoTimeEnabled(admin, true)
            } catch (_: Exception) {
            }
        }

        // Strict build only: block Force stop / Clear data on UltraFocus so the guard
        // can't be reset from Settings. Test builds keep these available on purpose.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val protect = timeLocked && !isTestBuild(ctx)
            try {
                dpm.setUserControlDisabledPackages(
                    admin,
                    if (protect) listOf(ctx.packageName) else emptyList()
                )
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun setRestriction(
        um: UserManager,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        restriction: String,
        on: Boolean
    ) {
        try {
            val has = um.hasUserRestriction(restriction)
            if (on && !has) dpm.addUserRestriction(admin, restriction)
            else if (!on && has) dpm.clearUserRestriction(admin, restriction)
        } catch (_: Exception) {
        }
    }

    // ── Alarms (only a nudge; evaluate() also runs from the watchdog, boot and UI) ──

    private fun alarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        ALARM_REQUEST_CODE,
        Intent(ctx, InstallGuardReceiver::class.java).setAction(ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleAlarm(ctx: Context, nextEvent: Long, now: Long) {
        val target = minOf(nextEvent, now + HEARTBEAT_MS)
        // Reschedule only if the last alarm already fired, or an earlier event is needed.
        if (scheduledAt > now && target >= scheduledAt) return
        try {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(target, now + 1_000L), alarmIntent(ctx))
            scheduledAt = target
        } catch (_: Exception) {
        }
    }

    private fun cancelAlarm(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(ctx))
        } catch (_: Exception) {
        }
        scheduledAt = 0L
    }
}
