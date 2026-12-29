package site.litzs.pulse.widget

import java.time.*
import java.util.Locale

internal enum class Priority { NORMAL, SAVER, LIVE }

/** The weekday mask starts at Monday. A wall-clock date resolves in the current
 * zone, once even on a repeated DST hour. A skipped time rolls past the gap. */
internal data class Schedule(
    val minutes: Int,
    val at: Int = -1,
    val days: Int = EVERY_DAY,
    val priority: Priority = Priority.NORMAL,
    val seconds: Int = 15,
) {
    init {
        require(minutes == 0 || minutes in 15..10080)
        require(at == -1 || at in 0..1439 && minutes == 1440)
        require(days in 1..EVERY_DAY && seconds in 5..300)
    }

    val manual get() = minutes == 0
    val fixed get() = at >= 0
    val live get() = !manual && !fixed && priority == Priority.LIVE
    val periodSeconds get() = if (manual || fixed) 0 else if (live) seconds else minutes * 60
    fun next(after: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        if (manual) return null
        if (!fixed) return after + minutes * 60L
        val today = Instant.ofEpochSecond(after).atZone(zone).toLocalDate()
        for (offset in 0L..7L) {
            val date = today.plusDays(offset)
            if (days and (1 shl (date.dayOfWeek.value - 1)) == 0) continue
            val epoch = date.atTime(at / 60, at % 60).atZone(zone).toEpochSecond()
            if (epoch > after) return epoch
        }
        error("Invalid weekday")
    }
    fun encode() = listOf(minutes, at, days, priority.name, seconds).joinToString("/")
    companion object {
        const val EVERY_DAY = 127
        const val WEEKDAYS = 31
        const val WEEKEND = 96
        const val SUNDAY = 64

        fun parse(raw: String?): Schedule? = runCatching {
            val x = raw?.split('/') ?: return null
            require(x.size == 5)
            Schedule(x[0].toInt(), x[1].toInt(), x[2].toInt(), Priority.valueOf(x[3]), x[4].toInt())
        }.getOrNull()
    }
}

internal fun clockText(minute: Int) = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)
internal const val DAY_NAMES = "一二三四五六日"
internal fun dayText(days: Int) = when (days) {
    127 -> "每天"
    31 -> "工作日"
    96 -> "周末"
    else -> "每周" + DAY_NAMES.filterIndexed { index, _ -> days and (1 shl index) != 0 }
        .toList().joinToString("、")
}

internal fun Schedule.caption() = when {
    fixed -> dayText(days) + " " + clockText(at)
    live -> "查看时每 " + seconds + " 秒"
    else -> interval(minutes)
}

/** The notification clock is independent of the check frequency. A negative minute uses
 * the original exact lead time. A late notification never supplants an expiry notice. */
internal fun advanceAt(expiry: Long, lead: Int, minute: Int, zone: ZoneId = ZoneId.systemDefault()): Long {
    if (minute !in 0..1439) return expiry - lead * 86400L
    return Instant.ofEpochSecond(expiry).atZone(zone).toLocalDate().minusDays(lead.toLong())
        .atTime(minute / 60, minute % 60).atZone(zone).toEpochSecond()
}
