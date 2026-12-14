package site.litzs.pulse.data

import java.time.*
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** All numbers in the reporting layer are milliseconds. Stored reading days remain in seconds. */
internal data class TimeSlice(val day: LocalDate, val hour: Int, val millis: Long)
internal fun timeSlices(end: Long, elapsed: Long, zone: ZoneId): List<TimeSlice> {
    require(elapsed in 1..300_000L)
    val rows = mutableListOf<TimeSlice>()
    var cursor = end - elapsed
    while (cursor < end) {
        val local = Instant.ofEpochMilli(cursor).atZone(zone)
        val nextHour = local.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant().toEpochMilli()
        val stop = minOf(end, nextHour.coerceAtLeast(cursor + 1))
        rows += TimeSlice(local.toLocalDate(), local.hour, stop - cursor)
        cursor = stop
    }
    return rows
}

internal enum class TimeSpan(val label: String) {
    DAY("日"), WEEK("周"), MONTH("月"), YEAR("年"), CUSTOM("自定")
}
internal data class DateWindow(val first: LocalDate, val last: LocalDate) {
    init { require(ChronoUnit.DAYS.between(first, last) in 0L..365L) }
    val count get() = ChronoUnit.DAYS.between(first, last).toInt() + 1
    fun dates() = List(count) { first.plusDays(it.toLong()) }
    fun shift(offset: Long) = DateWindow(first.plusDays(offset), last.plusDays(offset))
    companion object {
        fun calendar(span: TimeSpan, day: LocalDate): DateWindow = when (span) {
            TimeSpan.DAY -> DateWindow(day, day)
            TimeSpan.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { DateWindow(it, it.plusDays(6)) }
            TimeSpan.MONTH -> DateWindow(day.withDayOfMonth(1), day.withDayOfMonth(day.lengthOfMonth()))
            TimeSpan.YEAR -> DateWindow(day.withDayOfYear(1), day.withDayOfYear(day.lengthOfYear()))
            TimeSpan.CUSTOM -> DateWindow(day.minusDays(29), day)
        }
    }
}

internal data class TimePair(val read: Long = 0, val music: Long = 0) {
    val all get() = read + music
    operator fun plus(other: TimePair) = TimePair(read + other.read, music + other.music)
    operator fun minus(other: TimePair) = TimePair(read - other.read, music - other.music)
}
internal data class TimeBar(val label: String, val value: TimePair)
internal data class TimeReport(
    val window: DateWindow, val days: List<TimeBar>, val hourly: List<TimeBar>,
    val weekdays: List<TimeBar>, val total: TimePair, val previous: TimePair,
    val active: Int, val unplaced: TimePair, val unit: String,
) {
    companion object {
        fun build(window: DateWindow, dayValue: (LocalDate) -> TimePair,
            hours: (LocalDate) -> List<TimePair>): TimeReport {
            val dates = window.dates()
            val totals = dates.map(dayValue)
            val daily = totals.fold(TimePair(), TimePair::plus)
            val previous = window.shift(-window.count.toLong()).dates().map(dayValue).fold(TimePair(), TimePair::plus)
            val sums = MutableList(24) { TimePair() }
            val weekdays = MutableList(7) { TimePair() }
            for ((i, date) in dates.withIndex()) {
                val offset = date.dayOfWeek.value - 1
                weekdays[offset] = weekdays[offset] + totals[i]
                val detail = hours(date)
                if (detail.isEmpty()) continue
                require(detail.size == 24)
                val captured = detail.fold(TimePair(), TimePair::plus)
                // A partial restore can lack either clock. Never rescale or fabricate its bars.
                for ((hour, reading) in detail.withIndex()) {
                    sums[hour] = sums[hour] + TimePair(
                        if (captured.read <= totals[i].read) reading.read else 0,
                        if (captured.music <= totals[i].music) reading.music else 0)
                }
            }
            val bars = when {
                dates.size <= 31 -> totals.mapIndexed { i, n -> TimeBar(dates[i].caption(), n) }
                dates.size <= 98 -> dates.indices.chunked(7).map { group ->
                    TimeBar(dates[group.first()].caption() + "–" + dates[group.last()].caption(),
                        group.fold(TimePair()) { n,i -> n + totals[i] })
                }
                else -> dates.indices.groupBy { YearMonth.from(dates[it]) }.map { (month,group) ->
                    TimeBar(if (dates.first().year == dates.last().year) month.monthValue.toString() + "月"
                        else month.year.toString() + "." + month.monthValue, group.fold(TimePair()) { n,i -> n + totals[i] })
                }
            }
            return TimeReport(window, bars, sums.mapIndexed { h,t -> TimeBar(h.toString().padStart(2,'0') + ":00",t) },
                weekdays.mapIndexed { i,t -> TimeBar("周" + "一二三四五六日"[i],t) }, daily,
                previous, totals.count { it.all > 0 }, daily - sums.fold(TimePair(),TimePair::plus),
                if (dates.size <= 31) "每日" else if (dates.size <= 98) "每七天" else "每月")
        }
        private fun LocalDate.caption() = monthValue.toString() + "/" + dayOfMonth
    }
}
