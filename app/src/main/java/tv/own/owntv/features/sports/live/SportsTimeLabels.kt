package tv.own.owntv.features.sports.live

import java.util.Calendar
import java.util.TimeZone

/** Pure date helpers for event cards (unit-tested; no java.time on minSdk 24). */
internal object SportsTimeLabels {

    /** Calendar-day difference between [startMs] and [nowMs] in [zone]: 0 today, 1 tomorrow, -1 yesterday… */
    fun dayOffset(startMs: Long, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Int {
        val a = Calendar.getInstance(zone).apply { timeInMillis = nowMs; truncateToDay() }
        val b = Calendar.getInstance(zone).apply { timeInMillis = startMs; truncateToDay() }
        // Count whole days between local midnights (DST-safe: compare calendar fields, not millis/24h).
        var offset = 0
        val step = if (b.before(a)) -1 else 1
        while (a.get(Calendar.YEAR) != b.get(Calendar.YEAR) || a.get(Calendar.DAY_OF_YEAR) != b.get(Calendar.DAY_OF_YEAR)) {
            a.add(Calendar.DAY_OF_YEAR, step)
            offset += step
            if (offset > 400 || offset < -400) break
        }
        return offset
    }

    /**
     * "Today 7:30 PM" / "Tomorrow 1:00 PM" / "Sat, Oct 4 1:00 PM": [dayTime] (`%1$s %2$s`) of the local day word or
     * [date], and [time]. [zone] must be the zone [time] and [date] format in (the device's zone in the app).
     */
    fun startLabel(
        startMs: Long, nowMs: Long, zone: TimeZone,
        time: (Long) -> String, date: (Long) -> String,
        today: String, tomorrow: String, dayTime: String,
    ): String {
        val day = when (dayOffset(startMs, nowMs, zone)) {
            0 -> today
            1 -> tomorrow
            else -> date(startMs)
        }
        return String.format(dayTime, day, time(startMs))
    }

    /**
     * R1: a provider listing time, never presented as the start. One listed time → [single] (`TV listing %1$s`); listings
     * that disagree ([range] earliest → latest) on the same local day → [rangeFormat] (`TV listing %1$s – %2$s`, the
     * day on the first only); on different days → the latest listed time.
     */
    fun listingLabel(
        range: LongRange, nowMs: Long, zone: TimeZone,
        time: (Long) -> String, date: (Long) -> String,
        today: String, tomorrow: String, dayTime: String,
        single: String, rangeFormat: String,
    ): String {
        fun label(ms: Long) = startLabel(ms, nowMs, zone, time, date, today, tomorrow, dayTime)
        return when {
            range.first == range.last -> String.format(single, label(range.first))
            dayOffset(range.first, range.last, zone) == 0 -> String.format(rangeFormat, label(range.first), time(range.last))
            else -> String.format(single, label(range.last))
        }
    }

    /** BUG-031: milliseconds until the next local midnight (the next moment "Today" / "Tomorrow" can change). */
    fun millisUntilNextDay(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val next = Calendar.getInstance(zone).apply { timeInMillis = nowMs; truncateToDay(); add(Calendar.DAY_OF_YEAR, 1) }
        return (next.timeInMillis - nowMs).coerceAtLeast(1L)
    }

    /** BUG-031: the local calendar day of [nowMs], as a key that changes exactly at midnight. */
    fun dayKey(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Int {
        val c = Calendar.getInstance(zone).apply { timeInMillis = nowMs }
        return c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
    }

    private fun Calendar.truncateToDay() {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
}
