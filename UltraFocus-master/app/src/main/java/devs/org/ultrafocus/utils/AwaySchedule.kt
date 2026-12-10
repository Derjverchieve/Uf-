package devs.org.ultrafocus.utils

import java.util.Calendar

/**
 * A recurring Away mode window.
 * [daysMask]: bit (Calendar.DAY_OF_WEEK - 1) per day, so Sun=bit0 ... Sat=bit6.
 * [startMin]: minutes after local midnight. [durMin]: length in minutes (may run past midnight).
 * [lastHandled]: start time of the last occurrence we already started, so an occurrence the user
 * ended early (or that already ran) is never restarted.
 */
data class AwaySchedule(
    val id: String,
    val daysMask: Int,
    val startMin: Int,
    val durMin: Int,
    val enabled: Boolean = true,
    val lastHandled: Long = 0L,
    /** Strict build: deleting a schedule only takes effect at this time (0 = not pending). */
    val removeAt: Long = 0L
)

/** One finished Away session, for stats. [reason]: done, ended_early, emergency, released. */
data class AwaySession(val start: Long, val end: Long, val planned: Long, val reason: String)

data class AwayStats(val todayMin: Int, val weekMin: Int, val streakDays: Int, val sessions: Int)

/** No Android classes in here on purpose: this file is tested on a plain JVM. */
object AwayScheduleMath {

    private const val MIN = 60_000L
    private const val DAY = 86_400_000L

    /** A day only counts toward the streak with at least this many minutes away. */
    const val STREAK_MIN_MINUTES = 30

    fun dayBit(dayOfWeek: Int): Int = 1 shl (dayOfWeek - 1)

    /** How many sessions with [reason] ended within the last [windowMs]. */
    fun countRecent(history: List<AwaySession>, reason: String, now: Long, windowMs: Long): Int =
        history.count { it.reason == reason && it.end >= now - windowMs }

    /** Ids of schedules whose delayed removal is due. */
    fun dueForRemoval(list: List<AwaySchedule>, now: Long): List<String> =
        list.filter { it.removeAt > 0L && now >= it.removeAt }.map { it.id }

    private fun startOn(base: Long, dayOffset: Int, startMin: Int): Calendar {
        val cal = Calendar.getInstance()
        cal.timeInMillis = base
        cal.add(Calendar.DAY_OF_YEAR, dayOffset)
        cal.set(Calendar.HOUR_OF_DAY, startMin / 60)
        cal.set(Calendar.MINUTE, startMin % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal
    }

    /** The occurrence (start, end) that contains [now], looking at today's and yesterday's start. */
    fun occurrenceContaining(s: AwaySchedule, now: Long): LongArray? {
        if (s.daysMask == 0 || s.durMin <= 0) return null
        for (offset in 0 downTo -1) {
            val cal = startOn(now, offset, s.startMin)
            val dow = cal.get(Calendar.DAY_OF_WEEK)
            if ((s.daysMask and dayBit(dow)) == 0) continue
            val start = cal.timeInMillis
            val end = start + s.durMin * MIN
            if (now >= start && now < end) return longArrayOf(start, end)
        }
        return null
    }

    /**
     * The occurrence that should be started right now, or null. A schedule only starts a session
     * at (or shortly after, up to [graceMs]) its start time. Never mid-window: otherwise ending a
     * manual session, or adding a schedule, inside a window would instantly start Away mode again.
     */
    fun occurrenceToStart(s: AwaySchedule, now: Long, graceMs: Long): LongArray? {
        if (!s.enabled) return null
        val occ = occurrenceContaining(s, now) ?: return null
        if (occ[0] == s.lastHandled) return null
        if (now - occ[0] > graceMs) return null
        return occ
    }

    /** Plain-English reason a schedule is or isn't starting right now (for the diagnostics screen). */
    fun explain(s: AwaySchedule, now: Long, graceMs: Long): String {
        if (!s.enabled) return "switched off"
        if (s.daysMask == 0 || s.durMin <= 0) return "no days or zero length"
        val occ = occurrenceContaining(s, now)
        if (occ == null) {
            return if (nextStartAfter(s, now) == null) "no upcoming start" else "waiting for its next start"
        }
        if (occ[0] == s.lastHandled) return "this window already started once, so it won't start again"
        val late = (now - occ[0]) / 60_000L
        if (now - occ[0] > graceMs) {
            return "inside its window but started ${late} min ago (past the ${graceMs / 60_000L} min " +
                "grace), so it won't start mid-window"
        }
        return "READY: should start right now"
    }

    /** The next occurrence start strictly after [now], or null if the schedule has no days. */
    fun nextStartAfter(s: AwaySchedule, now: Long): Long? {
        if (s.daysMask == 0 || s.durMin <= 0) return null
        for (offset in 0..7) {
            val cal = startOn(now, offset, s.startMin)
            val dow = cal.get(Calendar.DAY_OF_WEEK)
            if ((s.daysMask and dayBit(dow)) == 0) continue
            if (cal.timeInMillis > now) return cal.timeInMillis
        }
        return null
    }

    fun midnight(ts: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ts
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun previousMidnight(midnight: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = midnight
        cal.add(Calendar.DAY_OF_YEAR, -1)
        return cal.timeInMillis
    }

    private fun minutesOf(e: AwaySession): Int = ((e.end - e.start) / MIN).toInt().coerceAtLeast(0)

    fun stats(history: List<AwaySession>, now: Long): AwayStats {
        val startOfToday = midnight(now)
        val today = history.filter { it.start >= startOfToday }.sumOf { minutesOf(it) }
        val week = history.filter { it.start >= now - 7 * DAY }.sumOf { minutesOf(it) }

        val perDay = history.groupBy { midnight(it.start) }
            .mapValues { entry -> entry.value.sumOf { minutesOf(it) } }
        var day = startOfToday
        // Today not having enough yet must not break a running streak.
        if ((perDay[day] ?: 0) < STREAK_MIN_MINUTES) day = previousMidnight(day)
        var streak = 0
        while ((perDay[day] ?: 0) >= STREAK_MIN_MINUTES) {
            streak++
            day = previousMidnight(day)
        }
        return AwayStats(today, week, streak, history.size)
    }
}
