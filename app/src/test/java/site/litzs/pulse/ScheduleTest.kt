package site.litzs.pulse

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.widget.*

class ScheduleTest {
    private fun epoch(iso: String) = Instant.parse(iso).epochSecond
    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test fun nextSundayOrWeekdayHonoursLocalTimeAndSkipsTheJustRunSlot() {
        val sunday = Schedule(1440, 9 * 60 + 5, Schedule.SUNDAY)
        val current = epoch("2026-12-13T01:05:00Z")
        assertEquals(current, sunday.next(current - 1, shanghai))
        assertEquals(current + 7 * 86400, sunday.next(current, shanghai))
        assertEquals(current + 86400, sunday.copy(days = Schedule.WEEKDAYS).next(current, shanghai))
        assertEquals("每周日 09:05", sunday.caption())
        assertEquals("每周一、五", dayText(17))
        assertEquals(current + 95 * 60, Schedule(95).next(current, shanghai))
        assertNull(Schedule(0).next(current, shanghai))
    }

    @Test fun repeatedAndSkippedHoursDoNotDuplicateOrLoseAWeekend() {
        val la = ZoneId.of("America/Los_Angeles")
        val sunday = Schedule(1440, 150, Schedule.SUNDAY)
        val spring = epoch("2026-03-08T10:30:00Z")
        assertEquals(spring, sunday.next(spring - 3600, la))
        val fall = epoch("2026-11-01T08:30:00Z")
        assertEquals(epoch("2026-11-08T09:30:00Z"), sunday.copy(at=90).next(fall, la))
        assertEquals(epoch("2026-03-07T17:05:00Z"), advanceAt(spring, 1, 545, la))
        assertEquals(spring - 86400, advanceAt(spring, 1, -1, la))
    }

    @Test fun secondsNeverTurnIntoSubMinuteBackgroundWork() {
        val live = Schedule(37, priority=Priority.LIVE, seconds=7)
        assertEquals(7, live.periodSeconds)
        assertEquals(37 * 60L, live.next(0))
        assertEquals(live, Schedule.parse(live.encode()))
        assertEquals(0, live.copy(minutes=0).periodSeconds)
        assertEquals(0, live.copy(minutes=1440, at=0).periodSeconds)
        for (raw in listOf("15", "14/-1/127/NORMAL/15", "1440/60/0/NORMAL/15",
            "15/-1/127/LIVE/1", "1440/1440/127/LIVE/5", "0/60/127/NORMAL/15"))
            assertNull(Schedule.parse(raw))
    }
}
