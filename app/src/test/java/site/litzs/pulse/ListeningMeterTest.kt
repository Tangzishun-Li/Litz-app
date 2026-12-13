package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.ListeningMeter

class ListeningMeterTest {
    @Test fun onlyProgressCounts() {
        val saved = mutableListOf<Long>()
        val meter = ListeningMeter { saved += it }
        meter.tick(1_000,12_000,true)
        meter.tick(1_850,12_850,true)
        meter.tick(2_850,12_850,true)
        meter.tick(3_850,83_000,true)
        meter.tick(4_850,84_003,true)
        meter.tick(5_850,43_000,true)
        meter.tick(6_850,43_000,false)
        meter.tick(100_000,43_000,true)
        meter.tick(125_000,68_000,true)
        meter.tick(126_000,68_900,true)
        meter.stop()
        meter.stop()
        assertEquals(listOf(1850L,900L), saved)
    }

    @Test fun flushesRegularlyThenSavesFinalSeconds() {
        val saved = mutableListOf<Long>()
        val meter = ListeningMeter { saved += it }
        for (index in 0..35) meter.tick(index*1000L,index*1000,true)
        meter.stop()
        assertEquals(listOf(15000L,15000L,5000L),saved)
    }
}
