package site.litzs.pulse

import site.litzs.pulse.data.*
import org.junit.Assert.*
import org.junit.Test

class QuotaStorageTest {
    @Test fun oldAndNewRecordsRoundTrip(){
        val old=decodeSubscriptions("""[{"id":"old","name":"订阅","expireDate":"2027-01-10","note":"原备注"}]""").single()
        assertEquals("原备注",old.note)
        assertTrue(old.windows.isEmpty())
        val record=old.copy(windows=listOf(QuotaWindow("5h",0.0,123L),QuotaWindow("7d",74.0)),balance="78.80",currency="CNY",measuredAt=100L)
        assertEquals(record,decodeSubscriptions(encodeSubscriptions(listOf(record))).single())
    }
    @Test fun rejectsPartialOrFutureFormatWithoutCommitting(){
        for(raw in listOf(
            """{"version":2,"subscriptions":[]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","windows":[{"label":"7d","remaining":101}],"measuredAt":10}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","balance":"5","currency":"CNY"}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"one"},{"id":"a","name":"two"}]}"""
        )) assertTrue(runCatching{importQuotaSnapshot(raw)}.isFailure)
    }
}
