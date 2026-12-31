package devs.org.ultrafocus.utils

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import devs.org.ultrafocus.activities.AwayModeActivity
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
 *  6. Strict build: no instant exit, but an EMERGENCY EXIT that ends the session after a
 *     short waiting period (cancelable), so a real emergency never traps you.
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
        val canEndNow: Boolean,
        val exitAt: Long,
        val exitWaitMs: Long,
        val exitsLeft: Int // -1 = unlimited (test build)
    )

    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN

    private val TEST_TIMING = Timing(1 * MIN, 240 * HOUR, listOf(2, 5, 30, 60))
    private val STRICT_TIMING = Timing(5 * MIN, 240 * HOUR, listOf(30, 60, 120, 240, 480, 720, 1440, 2880, 4320, 7200, 10080, 14400))

    private const val PREFS = "ultrafocus_away_mode"
    private const val KEY_ACTIVE = "active"
    private const val KEY_START_AT = "start_at"
    private const val KEY_END_AT = "end_at"
    private const val KEY_DURATION = "duration"
    private const val KEY_SERVED = "served"
    private const val KEY_LAST_ELAPSED = "last_elapsed"
    private const val KEY_EXTRA_ALLOWED = "extra_allowed"
    private const val KEY_SUSPENDED = "suspended"
    private const val KEY_FAILED = "failed"
    private const val KEY_PAUSED_COUNT = "paused_count"
    private const val KEY_EXIT_AT = "exit_at"
    private const val KEY_LAST_ALARM_AT = "last_alarm_at"
    private const val KEY_HISTORY = "history"
    private const val HISTORY_MAX = 200

    // Strict build: emergency exits are rationed.
    private const val EXIT_LIMIT_PER_WEEK = 2
    private const val WEEK_MS = 7 * 24 * HOUR


    private const val NOTIF_CHANNEL = "away_mode"
    private const val NOTIF_ID = 7302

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

    // Diagnostics (in memory; the accessibility service lives in this same process).
    @Volatile private var lastHeartbeatAt = 0L
    @Volatile private var lastError: String? = null
    private var notifPosted = false
    private var legacyCleaned = false

    // ── Config / state ────────────────────────────────────────────────────

    fun timing(ctx: Context): Timing =
        if (InstallGuardManager.isTestBuild(ctx)) TEST_TIMING else STRICT_TIMING

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ACTIVE, false)

    fun startedAt(ctx: Context): Long = prefs(ctx).getLong(KEY_START_AT, 0L)

    fun canEndNow(ctx: Context): Boolean = InstallGuardManager.isTestBuild(ctx)

    /** How long an emergency exit waits before it ends the session (short in the test build). */
    fun exitWaitMs(ctx: Context): Long =
        if (InstallGuardManager.isTestBuild(ctx)) 1 * MIN else 20 * MIN

    /** Emergency exits still available this week (-1 = unlimited, test build). */
    fun exitsLeft(ctx: Context): Int {
        if (InstallGuardManager.isTestBuild(ctx)) return -1
        val used = AwayStatsMath.countRecent(
            readHistory(prefs(ctx)), "emergency", System.currentTimeMillis(), WEEK_MS
        )
        return (EXIT_LIMIT_PER_WEEK - used).coerceAtLeast(0)
    }


    fun getExtraAllowed(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_EXTRA_ALLOWED, emptySet())?.toSet() ?: emptySet()

    // ── Core ──────────────────────────────────────────────────────────────

    /** Call often (accessibility-service heartbeat, boot, alarm, UI). Idempotent. @return true while Away mode is on. */
    @Synchronized
    fun evaluate(context: Context): Boolean {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val now = System.currentTimeMillis()

        TimerKeepAlive.ensure(ctx)
        if (!legacyCleaned) {
            legacyCleaned = true
            if (p.contains("schedules")) p.edit().remove("schedules").apply() // removed scheduler's data
        }


        if (!p.getBoolean(KEY_ACTIVE, false)) {
            // Not active: make sure nothing is left suspended (once per process).
            if (!cleanedThisProcess && InstallGuardManager.isDeviceOwner(ctx)) {
                DoProtection.sync(ctx)
                if (releaseAll(ctx)) cleanedThisProcess = true
                else scheduleNext(ctx, now, now + MIN, 0L)
            }
            return false
        }

        val t = timing(ctx)
        var endAt = p.getLong(KEY_END_AT, 0L)
        if (endAt <= 0L) endAt = now // corrupted -> end immediately

        // Second timer that ignores the wall clock. It can only under-count (phone off),
        // so it never ends a session early, but it stops a clock rollback extending it.
        val elapsed = SystemClock.elapsedRealtime()
        val last = p.getLong(KEY_LAST_ELAPSED, elapsed)
        val delta = if (elapsed >= last) elapsed - last else elapsed // smaller = rebooted
        val served = p.getLong(KEY_SERVED, 0L) + delta
        if (!p.contains(KEY_LAST_ELAPSED) || elapsed < last || delta >= 30_000L) {
            p.edit().putLong(KEY_SERVED, served).putLong(KEY_LAST_ELAPSED, elapsed).commit()
        }
        val duration = p.getLong(KEY_DURATION, endAt - p.getLong(KEY_START_AT, 0L))
            .coerceIn(0L, t.maxMs)
        val remaining = duration - served
        if (remaining <= 0L) {
            endAt = now
        } else if (endAt > now + remaining + 5_000L) {
            endAt = now + remaining
            p.edit().putLong(KEY_END_AT, endAt).commit()
        }
        if (now >= endAt) {
            finish(ctx, "done")
            return false
        }
        val exitAt = p.getLong(KEY_EXIT_AT, 0L)
        if (exitAt > 0L && now >= exitAt) {
            finish(ctx, "emergency")
            return false
        }

        if (now - lastApplyAt >= APPLY_EVERY_MS) {
            if (applyPolicy(ctx)) lastApplyAt = now
        }
        if (!notifPosted) {
            postNotification(ctx, endAt)
            notifPosted = true
        }
        scheduleNext(ctx, now, endAt, exitAt)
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
        startInternal(ctx, now, now + d)
        evaluate(ctx)
        return true
    }

    private fun startInternal(ctx: Context, now: Long, endAt: Long) {
        prefs(ctx).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong(KEY_START_AT, now)
            .putLong(KEY_END_AT, endAt)
            .putLong(KEY_DURATION, endAt - now)
            .putLong(KEY_SERVED, 0L)
            .putLong(KEY_LAST_ELAPSED, SystemClock.elapsedRealtime())
            .remove(KEY_EXIT_AT)
            .commit()
        lastApplyAt = 0L
        notifPosted = false
        DoProtection.sync(ctx)
    }

    /** Test build only. */
    @Synchronized
    fun endNow(ctx: Context): Boolean {
        if (!canEndNow(ctx) || !isActive(ctx)) return false
        finish(ctx, "ended_early")
        return true
    }

    /** Ask to leave early. The session ends by itself after [exitWaitMs]; cancelable meanwhile. */
    @Synchronized
    fun requestEmergencyExit(ctx: Context): Boolean {
        if (!isActive(ctx)) return false
        if (exitsLeft(ctx) == 0) return false
        val p = prefs(ctx)
        if (p.getLong(KEY_EXIT_AT, 0L) > 0L) return false
        p.edit().putLong(KEY_EXIT_AT, System.currentTimeMillis() + exitWaitMs(ctx)).commit()
        evaluate(ctx)
        return true
    }

    @Synchronized
    fun cancelEmergencyExit(ctx: Context): Boolean {
        if (!isActive(ctx)) return false
        prefs(ctx).edit().remove(KEY_EXIT_AT).commit()
        evaluate(ctx)
        return true
    }

    /** Unconditional stop + un-suspend (used before giving up Device Owner). */
    @Synchronized
    fun shutdown(ctx: Context) {
        if (isActive(ctx)) finish(ctx, "released") else releaseAll(ctx)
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
            canEndNow = canEndNow(ctx),
            exitAt = p.getLong(KEY_EXIT_AT, 0L),
            exitWaitMs = exitWaitMs(ctx),
            exitsLeft = exitsLeft(ctx)
        )
    }

    // ── Diagnostics ───────────────────────────────────────────────────────

    fun noteHeartbeat() {
        lastHeartbeatAt = System.currentTimeMillis()
    }

    /** The system alarm reached us (persisted, so it survives the process being killed). */
    fun noteAlarm(ctx: Context) {
        prefs(ctx).edit().putLong(KEY_LAST_ALARM_AT, System.currentTimeMillis()).apply()
    }

    fun noteError(where: String, e: Throwable) {
        lastError = "$where: ${e.javaClass.simpleName}: ${e.message ?: ""} at " +
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    }

    private fun ago(ts: Long, now: Long): String =
        if (ts <= 0L) "never" else "${(now - ts) / 1000}s ago"

    fun isAccessibilityEnabled(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(
            ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains(ctx.packageName, ignoreCase = true)
    }

    /** One screenshot-able report of the state that decides whether Away mode can run and end on time. */
    fun diagnose(context: Context): String {
        val ctx = context.applicationContext
        val now = System.currentTimeMillis()
        val p = prefs(ctx)
        val fmt = SimpleDateFormat("EEE yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()

        val pi = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0) } catch (_: Exception) { null }
        @Suppress("DEPRECATION")
        sb.append("Build: ").append(if (InstallGuardManager.isTestBuild(ctx)) "TEST" else "STRICT")
            .append("  v").append(pi?.versionName ?: "?").append(" (code ").append(pi?.versionCode ?: 0).append(")\n")
        sb.append("Time: ").append(fmt.format(Date(now))).append("  ").append(java.util.TimeZone.getDefault().id).append("\n")
        sb.append("Device Owner: ").append(if (InstallGuardManager.isDeviceOwner(ctx)) "YES" else "NO  <-- Away mode needs this").append("\n")
        sb.append("Accessibility service: ").append(if (isAccessibilityEnabled(ctx)) "ON" else "OFF (optional now; only needed for app blocking)").append("\n")
        sb.append("Timer service: ").append(
            if (devs.org.ultrafocus.services.TimerKeepAliveService.running) "RUNNING"
            else if (devs.org.ultrafocus.utils.TimerKeepAlive.isNeeded(ctx)) "NOT running yet (should start within seconds)"
            else "not needed (Away and Install Guard are off)"
        ).append("\n")
        sb.append("Heartbeat (5 s loop): last tick ").append(ago(lastHeartbeatAt, now)).append("\n")
        sb.append("Last system alarm received: ").append(ago(p.getLong(KEY_LAST_ALARM_AT, 0L), now)).append("\n")

        val exactOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true } catch (_: Exception) { false }
        } else true
        sb.append("Exact alarms allowed: ").append(if (exactOk) "yes" else "no (using inexact)").append("\n")
        sb.append("Next alarm set for: ").append(
            if (scheduledAt > 0L) fmt.format(Date(scheduledAt)) + " (in ${(scheduledAt - now) / 1000}s)" else "none"
        ).append("\n")
        sb.append("Away active now: ").append(if (isActive(ctx)) "yes" else "no").append("\n")

        sb.append("\nLast hidden error: ").append(lastError ?: "none")
        return sb.toString()
    }

    // ── History / stats ───────────────────────────────────────────────────

    private fun readHistory(p: SharedPreferences): List<AwaySession> {
        val raw = p.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AwaySession(o.getLong("s"), o.getLong("e"), o.optLong("p", 0L), o.optString("r", "done"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun recordSession(p: SharedPreferences, session: AwaySession) {
        val all = (readHistory(p) + session).takeLast(HISTORY_MAX)
        val arr = JSONArray()
        all.forEach {
            arr.put(JSONObject().put("s", it.start).put("e", it.end).put("p", it.planned).put("r", it.reason))
        }
        p.edit().putString(KEY_HISTORY, arr.toString()).commit()
    }

    fun stats(ctx: Context): AwayStats =
        AwayStatsMath.stats(readHistory(prefs(ctx)), System.currentTimeMillis())

    private fun finish(ctx: Context, reason: String) {
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val startAt = p.getLong(KEY_START_AT, 0L)
        val planned = p.getLong(KEY_END_AT, 0L)

        // 1) END THE SESSION FIRST. Nothing below can keep it alive: even if every cleanup step
        //    fails, the session is over and the not-active path keeps retrying the un-suspend.
        p.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_START_AT)
            .remove(KEY_END_AT)
            .remove(KEY_DURATION)
            .remove(KEY_SERVED)
            .remove(KEY_LAST_ELAPSED)
            .remove(KEY_EXIT_AT)
            .putInt(KEY_PAUSED_COUNT, 0)
            .commit()
        cleanedThisProcess = false

        // 2) Cleanup, each step guarded on its own.
        try {
            if (startAt > 0L) {
                val actualEnd = if (planned > 0L) minOf(now, planned) else now
                recordSession(p, AwaySession(startAt, maxOf(actualEnd, startAt), planned, reason))
            }
        } catch (_: Exception) {
        }
        try {
            cleanedThisProcess = releaseAll(ctx)
        } catch (_: Exception) {
        }
        if (cleanedThisProcess) p.edit().remove(KEY_SUSPENDED).remove(KEY_FAILED).commit()
        try { cancelNotification(ctx) } catch (_: Exception) { }
        try { cancelAlarm(ctx) } catch (_: Exception) { }
        if (!cleanedThisProcess) scheduleNext(ctx, now, now + MIN, 0L)
        try { DoProtection.sync(ctx) } catch (_: Exception) { }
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

    // ── Alarm (only a nudge; evaluate() also runs from the accessibility service, boot and UI) ──

    private fun alarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        ALARM_REQUEST_CODE,
        Intent(ctx, InstallGuardReceiver::class.java).setAction(ACTION_TICK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** One alarm, aimed at the soonest thing that matters (end, emergency exit, heartbeat). */
    private fun scheduleNext(ctx: Context, now: Long, activeEndAt: Long?, exitAt: Long) {
        val candidates = mutableListOf<Long>()
        if (activeEndAt != null) {
            candidates += activeEndAt
            if (exitAt > 0L) candidates += exitAt
            candidates += now + HEARTBEAT_MS
        }
        val target = candidates.minOrNull() ?: return
        if (scheduledAt > now && target >= scheduledAt) return
        try {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val at = maxOf(target, now + 1_000L)
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            try {
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(ctx))
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(ctx))
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(ctx))
            }
            scheduledAt = target
        } catch (_: Exception) {
        }
    }

    // ── Ongoing notification with a live countdown (the system ticks it, not us) ──

    private fun postNotification(ctx: Context, endAt: Long) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(NOTIF_CHANNEL, "Away mode", NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                ctx,
                0,
                Intent(ctx, AwayModeActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(ctx, NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Away mode is on")
                .setContentText("Calls, SMS and WhatsApp still work")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setWhen(endAt)
                .setShowWhen(true)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (_: Exception) {
        }
    }

    private fun cancelNotification(ctx: Context) {
        try {
            ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
        notifPosted = false
    }

    private fun cancelAlarm(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(ctx))
        } catch (_: Exception) {
        }
        scheduledAt = 0L
    }
}
