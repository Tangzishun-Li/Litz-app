package site.litzs.pulse

import java.time.*
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class TimeReportTest {
    private val today = LocalDate.of(2026, 12, 14)

    @Test fun midnightAndHoursSplitWithoutDoubleCounting() {
        val z = ZoneId.of("Asia/Shanghai")
        val now = today.atStartOfDay(z).toInstant().toEpochMilli()
        assertEquals(listOf(TimeSlice(today.minusDays(1),23,2800),TimeSlice(today,0,1100)),
            timeSlices(now + 1100, 3900, z))
        assertEquals(listOf(TimeSlice(today,7,500),TimeSlice(today,8,2500)),
            timeSlices(now + 8*3600000 + 2500, 3000, z))
        val spring = Instant.parse("2026-03-08T10:00:05Z").toEpochMilli()
        val change = timeSlices(spring,10000,ZoneId.of("America/Los_Angeles"))
        assertEquals(listOf(1,3), change.map { it.hour })
        assertEquals(10000L, change.sumOf { it.millis })
    }

    @Test fun calendarsAndRollingRangesHaveCorrectDayCounts() {
        val leap = LocalDate.of(2024,2,29)
        assertEquals(29, DateWindow.calendar(TimeSpan.MONTH, leap).count)
        assertEquals(366, DateWindow.calendar(TimeSpan.YEAR, leap).count)
        val week = DateWindow.calendar(TimeSpan.WEEK, leap)
        assertEquals(DayOfWeek.MONDAY, week.first.dayOfWeek)
        assertEquals(DayOfWeek.SUNDAY, week.last.dayOfWeek)
        assertTrue(runCatching { DateWindow(today, today.plusDays(366)) }.isFailure)
        assertTrue(runCatching { DateWindow(today, today.minusDays(1)) }.isFailure)
        for (count in listOf(1,7,30,45,97,99,365,366)) {
            val last = today.plusDays(count.toLong()-1)
            val data = TimeReport.build(DateWindow(today,last), { TimePair(5000,7000) }, { emptyList() })
            assertEquals(count,data.active)
            assertEquals(12000L * count, data.total.all)
            assertEquals(data.total,data.previous)
            assertEquals(data.total.all,data.days.sumOf { it.value.all })
            assertEquals(data.total.all,data.weekdays.sumOf { it.value.all })
            assertEquals(data.total,data.unplaced)
        }
    }

    @Test fun historicalTotalsStaySeparateFromMeasuredHours() {
        val interval = DateWindow(today.minusDays(1),today)
        val report = TimeReport.build(interval,
            { if (it == today) TimePair(12000,5000) else if (it == interval.first) TimePair(39000,2000) else TimePair() },
            { if (it==today) List(24) { h -> if (h==11) TimePair(7000,5000) else TimePair() } else emptyList() })
        assertEquals(58000L,report.total.all)
        assertEquals(0L,report.previous.all)
        assertEquals(TimePair(44000,2000),report.unplaced)
        assertEquals(TimePair(7000,5000),report.hourly[11].value)
        assertEquals(1,report.hourly.count { it.value.all > 0 })
    }
}
