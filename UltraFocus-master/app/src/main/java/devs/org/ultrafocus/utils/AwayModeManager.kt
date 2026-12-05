package devs.org.ultrafocus.utils

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.AlarmClock
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import devs.org.ultrafocus.services.DeviceAdmin
import devs.org.ultrafocus.services.InstallGuardReceiver

/**
 * Away mode ("phone in another room, but still reachable").
 * Needs UltraFocus to be the Device Owner.
 *
 * While active, every launchable app is SUSPENDED by Android itself (can't be opened,
 * notifications hidden, audio stopped) EXCEPT:
 *   - always allowed: UltraFocus, launcher, phone/dialer, SMS app, contacts, clock/alarms,
 *     WhatsApp, the keyboard(s) and enabled accessibility services
 *   - your own extras, picked in the Away mode screen
 *
 * Safety (same lessons as Install Guard):
 *  1. The end time is an ABSOLUTE timestamp; evaluate() re-derives everything from prefs.
 *  2. A hard cap on duration is enforced on every evaluate().
 *  3. Cleanup: whenever Away mode is not active we sweep and un-suspend anything we
 *     suspended, so a crash or cleared prefs can never leave apps stuck paused.
 *  4. The test build (android:testOnly) has an End-now button; the strict build has none,
 *     but the hard cap guarantees it ends.
 *  5. Emergency calls are never affected, and adb / factory reset are never blocked.
 */
object AwayModeManager {

    data class Timing(val minMs: Long, val maxMs: Long, val presetsMin: List<Int>)

    data class AppEntry(val label: String, val pkg: String)

    data class Status(
        val active: Boolean,
        val endAt: Long,
        val isDeviceOwner: Boolean,
        val isTestBuild: Boolean,
        val timing: Timing,
        val pausedCount: Int,
        val failed: List<String>,
        val canEndNow: Boolean
    )

    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN

    private val TEST_TIMING = Timing(1 * MIN, 6 * HOUR, listOf(2, 5, 30, 60))
    private val STRICT_TIMING = Timing(5 * MIN, 12 * HOUR, listOf(30, 60, 120, 240, 480, 720))

    private const val PREFS = "ultrafocus_away_mode"
    private const val KEY_ACTIVE = "active"
    private const val KEY_START_AT = "start_at"
    private const val KEY_END_AT = "end_at"
    private const val KEY_EXTRA_ALLOWED = "extra_allowed"
    private const val KEY_SUSPENDED = "suspended"
    private const val KEY_FAILED = "failed"
    private const val KEY_PAUSED_COUNT = "paused_count"

    const val ACTION_TICK = "devs.org.ultrafocus.AWAY_MODE_TICK"
    private const val ALARM_REQUEST_CODE = 7302
    private const val HEARTBEAT_MS = 15 * MIN
    private const val APPLY_EVERY_MS = 30_000L

    // Always allowed, whether or not they are launchable on this phone.
    private val ALWAYS_ALLOWED = arrayOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency"
    )

    // In-memory only.
    private var lastApplyAt = 0L
    private var cleanedThisProcess = false
    private var scheduledAt = 0L

    // ── Config / state ────────────────────────────────────────────────────

    fun timing(ctx: Context): Timing =
        if (InstallGuardManager.isTestBuild(ctx)) TEST_TIMING else STRICT_TIMING

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ACTIVE, false)

    fun canEndNow(ctx: Context): Boolean = InstallGuardManager.isTestBuild(ctx)

    fun getExtraAllowed(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_EXTRA_ALLOWED, emptySet())?.toSet() ?: emptySet()

    // ── Core ──────────────────────────────────────────────────────────────

    /** Call often (watchdog, boot, alarm, UI). Idempotent. @return true while Away mode is on. */
    @Synchronized
    fun evaluate(context: Context): Boolean {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val now = System.currentTimeMillis()

        if (!p.getBoolean(KEY_ACTIVE, false)) {
            // Not active: make sure nothing is left suspended (once per process).
            if (!cleanedThisProcess && InstallGuardManager.isDeviceOwner(ctx)) {
                if (releaseAll(ctx)) cleanedThisProcess = true
            }
            return false
        }

        val t = timing(ctx)
        var endAt = p.getLong(KEY_END_AT, 0L)
        if (endAt <= 0L) endAt = now // corrupted -> end immediately
        if (endAt - now > t.maxMs) { // clock tampering / corrupted prefs: clamp
            endAt = now + t.maxMs
            p.edit().putLong(KEY_END_AT, endAt).commit()
        }
        if (now >= endAt) {
            finish(ctx)
            return false
        }

        if (now - lastApplyAt >= APPLY_EVERY_MS) {
            if (applyPolicy(ctx)) lastApplyAt = now
        }
        scheduleAlarm(ctx, endAt, now)
        return true
    }

    /** Start Away mode for [durationMs] (clamped to the allowed range). */
    @Synchronized
    fun start(ctx: Context, durationMs: Long): Boolean {
        if (!InstallGuardManager.isDeviceOwner(ctx)) return false
        if (isActive(ctx)) return false
        val t = timing(ctx)
        val d = durationMs.coerceIn(t.minMs, t.maxMs)
        val now = System.currentTimeMillis()
        prefs(ctx).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong(KEY_START_AT, now)
            .putLong(KEY_END_AT, now + d)
            .commit()
        lastApplyAt = 0L
        DoProtection.sync(ctx)
        evaluate(ctx)
        return true
    }

    /** Test build only. */
    @Synchronized
    fun endNow(ctx: Context): Boolean {
        if (!canEndNow(ctx) || !isActive(ctx)) return false
        finish(ctx)
        return true
    }

    /** Unconditional stop + un-suspend (used before giving up Device Owner). */
    @Synchronized
    fun shutdown(ctx: Context) {
        finish(ctx)
    }

    @Synchronized
    fun setExtraAllowed(ctx: Context, packages: Set<String>) {
        prefs(ctx).edit().putStringSet(KEY_EXTRA_ALLOWED, HashSet(packages)).commit()
        if (isActive(ctx)) {
            lastApplyAt = 0L
            evaluate(ctx)
        }
    }

    fun status(ctx: Context): Status {
        val active = evaluate(ctx)
        val p = prefs(ctx)
        return Status(
            active = active,
            endAt = p.getLong(KEY_END_AT, 0L),
            isDeviceOwner = InstallGuardManager.isDeviceOwner(ctx),
            isTestBuild = InstallGuardManager.isTestBuild(ctx),
            timing = timing(ctx),
            pausedCount = p.getInt(KEY_PAUSED_COUNT, 0),
            failed = p.getStringSet(KEY_FAILED, emptySet())?.sorted() ?: emptyList(),
            canEndNow = canEndNow(ctx)
        )
    }

    private fun finish(ctx: Context) {
        val released = releaseAll(ctx)
        cleanedThisProcess = released
        prefs(ctx).edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_START_AT)
            .remove(KEY_END_AT)
            .remove(KEY_SUSPENDED)
            .remove(KEY_FAILED)
            .putInt(KEY_PAUSED_COUNT, 0)
            .commit()
        cancelAlarm(ctx)
        DoProtection.sync(ctx)
    }

    // ── Which apps ────────────────────────────────────────────────────────

    private fun launchablePackages(ctx: Context): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            ctx.packageManager.queryIntentActivities(intent, 0)
                .map { it.activityInfo.packageName }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** Apps that must never be paused. Resolved fresh each time (default apps can change). */
    fun essentialPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val out = linkedSetOf(ctx.packageName)
        out.addAll(ALWAYS_ALLOWED)

        fun addAll(intent: Intent) {
            try {
                pm.queryIntentActivities(intent, 0).forEach { out.add(it.activityInfo.packageName) }
            } catch (_: Exception) {
            }
        }

        // Launcher(s), messaging, contacts, clock/alarms.
        addAll(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        addAll(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING))
        addAll(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS))
        addAll(Intent(AlarmClock.ACTION_SHOW_ALARMS))

        // Default dialer and SMS app. If no default dialer is known, allow every dialer.
        var dialerFound = false
        try {
            val d = ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
            if (d != null) {
                out.add(d)
                dialerFound = true
            }
        } catch (_: Exception) {
        }
        if (!dialerFound) addAll(Intent(Intent.ACTION_DIAL))
        try {
            Telephony.Sms.getDefaultSmsPackage(ctx)?.let { out.add(it) }
        } catch (_: Exception) {
        }

        // Keyboards and accessibility services: pausing them can break typing / the blocker.
        try {
            ctx.getSystemService(InputMethodManager::class.java)
                ?.enabledInputMethodList?.forEach { out.add(it.packageName) }
        } catch (_: Exception) {
        }
        try {
            ctx.getSystemService(AccessibilityManager::class.java)
                ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.forEach { info ->
                    info.resolveInfo?.serviceInfo?.packageName?.let { out.add(it) }
                }
        } catch (_: Exception) {
        }
        out.remove("android")
        return out
    }

    private fun labelOf(ctx: Context, pkg: String): String? = try {
        val pm = ctx.packageManager
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    } catch (_: Exception) {
        null
    }

    /** Launchable apps the user can choose to ALLOW (everything except the essentials). */
    fun selectableApps(ctx: Context): List<AppEntry> {
        val ess = essentialPackages(ctx)
        return launchablePackages(ctx)
            .filter { it !in ess }
            .mapNotNull { pkg -> labelOf(ctx, pkg)?.let { AppEntry(it, pkg) } }
            .sortedBy { it.label.lowercase() }
    }

    /** Essential apps that actually exist on this phone, for display. */
    fun essentialApps(ctx: Context): List<AppEntry> {
        val ess = essentialPackages(ctx)
        return launchablePackages(ctx)
            .filter { it in ess }
            .mapNotNull { pkg -> labelOf(ctx, pkg)?.let { AppEntry(it, pkg) } }
            .sortedBy { it.label.lowercase() }
    }

    // ── Enforcement ───────────────────────────────────────────────────────

    private fun isSuspendedByUs(dpm: DevicePolicyManager, admin: ComponentName, pkg: String): Boolean =
        try {
            dpm.isPackageSuspended(admin, pkg)
        } catch (_: Exception) {
            false
        }

    /** @return true if we are Device Owner and the policy was pushed. */
    private fun applyPolicy(ctx: Context): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return false
        val admin = ComponentName(ctx, DeviceAdmin::class.java)

        val allowed = essentialPackages(ctx) + getExtraAllowed(ctx)
        val launchable = launchablePackages(ctx)
        val wanted = launchable.filter { it !in allowed }

        // Suspend only what isn't already suspended (avoids needless churn).
        val toSuspend = wanted.filter { !isSuspendedByUs(dpm, admin, it) }
        val failed = mutableSetOf<String>()
        if (toSuspend.isNotEmpty()) {
            try {
                failed.addAll(dpm.setPackagesSuspended(admin, toSuspend.toTypedArray(), true))
            } catch (_: Exception) {
                failed.addAll(toSuspend)
            }
        }

        // Anything suspended earlier that is allowed now (user added it mid-session).
        val toRelease = launchable.filter { it in allowed && isSuspendedByUs(dpm, admin, it) }
        if (toRelease.isNotEmpty()) {
            try {
                dpm.setPackagesSuspended(admin, toRelease.toTypedArray(), false)
            } catch (_: Exception) {
            }
        }

        val reallySuspended = wanted.filter { it !in failed }
        prefs(ctx).edit()
            .putStringSet(KEY_SUSPENDED, HashSet(reallySuspended))
            .putStringSet(KEY_FAILED, HashSet(failed))
            .putInt(KEY_PAUSED_COUNT, reallySuspended.size)
            .commit()
        return true
    }

    /** Un-suspend everything we may have suspended. @return true when nothing is left. */
    private fun releaseAll(ctx: Context): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!dpm.isDeviceOwnerApp(ctx.packageName)) return true // nothing we can do / nothing ours
        val admin = ComponentName(ctx, DeviceAdmin::class.java)
        val candidates = launchablePackages(ctx) +
            (prefs(ctx).getStringSet(KEY_SUSPENDED, emptySet()) ?: emptySet())
        val stuck = candidates.filter { isSuspendedByUs(dpm, admin, it) }
        if (stuck.isEmpty()) return true
        return try {
            val failed = dpm.setPackagesSuspended(admin, stuck.toTypedArray(), false)
            failed.isEmpty()
        } catch (_: Exception) {
            false
        }
    }

    // ── Alarm (only a nudge; evaluate() also runs from the watchdog, boot and UI) ──

    private fun alarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        ALARM_REQUEST_CODE,
        Intent(ctx, InstallGuardReceiver::class.java).setAction(ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleAlarm(ctx: Context, endAt: Long, now: Long) {
        val target = minOf(endAt, now + HEARTBEAT_MS)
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
