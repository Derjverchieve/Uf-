package devs.org.ultrafocus.utils

import java.util.Calendar

/** One finished Away session, for stats. [reason]: done, ended_early, emergency, released. */
data class AwaySession(val start: Long, val end: Long, val planned: Long, val reason: String)

data class AwayStats(val todayMin: Int, val weekMin: Int, val streakDays: Int, val sessions: Int)

/** No Android classes in here on purpose: this file is tested on a plain JVM. */
object AwayStatsMath {

    private const val MIN = 60_000L
    private const val DAY = 86_400_000L

    /** A day only counts toward the streak with at least this many minutes away. */
    const val STREAK_MIN_MINUTES = 30

    /** How many sessions with [reason] ended within the last [windowMs]. */
    fun countRecent(history: List<AwaySession>, reason: String, now: Long, windowMs: Long): Int =
        history.count { it.reason == reason && it.end >= now - windowMs }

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

    private fun nextMidnight(midnight: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = midnight
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    /** Minutes of [e] that fall inside [from, to). Sessions can now run up to 10 days. */
    private fun overlapMin(e: AwaySession, from: Long, to: Long): Int {
        val a = maxOf(e.start, from)
        val b = minOf(e.end, to)
        return if (b > a) ((b - a) / MIN).toInt() else 0
    }

    fun stats(history: List<AwaySession>, now: Long): AwayStats {
        val startOfToday = midnight(now)
        val today = history.sumOf { overlapMin(it, startOfToday, now) }
        val week = history.sumOf { overlapMin(it, now - 7 * DAY, now) }

        // Minutes per calendar day, splitting a session across every day it covers.
        val perDay = HashMap<Long, Int>()
        for (e in history) {
            var dayStart = midnight(e.start)
            while (dayStart < e.end) {
                val dayEnd = nextMidnight(dayStart)
                val m = overlapMin(e, dayStart, dayEnd)
                if (m > 0) perDay[dayStart] = (perDay[dayStart] ?: 0) + m
                dayStart = dayEnd
            }
        }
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
