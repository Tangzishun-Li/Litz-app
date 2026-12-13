package site.litzs.pulse

import site.litzs.pulse.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuotaProvidersTest {
    @Test fun parsesPublishedGoMetersIncludingMonthly() {
        val data="""{"usage":{"rolling":{"percent":30,"resetsAt":"2026-11-21T15:00:00Z"},"weekly":{"percent":100},"monthly":{"percent":50}}}"""
        val r=providerReading(AiProvider.GO,JSONObject(data),10)
        assertEquals(listOf(70.0,0.0,50.0),r.windows.map{it.remaining})
        assertEquals(r,decodeSubscriptions(encodeSubscriptions(listOf(r))).single())
    }
    @Test fun keepsSeparateCurrenciesAndCredits(){
        val b=providerReading(AiProvider.DEEPSEEK,JSONObject("""{"balance_infos":[{"currency":"USD","total_balance":"2.50"},{"currency":"CNY","total_balance":"78.80"}]}"""),10)
        assertEquals("78.80",b.balance);assertEquals("CNY",b.currency);assertEquals("2.50 USD",b.providerDetail)
        val credits=providerReading(AiProvider.MIMO,JSONObject("""{"quota":{"total_credits":1000,"remaining_credits":850},"period":{"end_at":"2026-12-10 00:00:00"}}"""),10)
        assertEquals(85.0,credits.windows.single().remaining,0.01);assertTrue(credits.balance.isBlank())
        assertTrue(credits.providerDetail.contains("850 / 1000"))
    }
    @Test fun readsProviderWindowsWithoutManualCycles(){
        val mm=providerReading(AiProvider.MINIMAX,JSONObject("""{"model_remains":[{"current_interval_remaining_percent":80,"current_weekly_remaining_percent":90,"end_time":1796688000000}]}"""),12)
        assertEquals(listOf(80.0,90.0),mm.windows.map{it.remaining})
        assertEquals(1796688000L,mm.windows.first().resetsAt)
        val c=providerReading(AiProvider.CODEX,JSONObject("""{"id":"codex-local","name":"Codex","measuredAt":123,"windows":[{"label":"7d","remaining":36,"resetsAt":456}]}"""),199)
        assertEquals(123L,c.measuredAt)
        assertEquals(36.0,c.windows.single().remaining,0.01)
    }
    @Test fun handlesGlmAndHidingWithoutDeleting(){
        val glm=providerReading(AiProvider.GLM,JSONObject("""{"data":{"limits":[{"type":"TOKENS_LIMIT","percentage":30},{"type":"TIME_LIMIT","percentage":1}]}}"""),10)
        assertEquals(listOf(70.0,99.0),glm.windows.map{it.remaining})
        val all=AiProvider.entries.map{Subscription(it.id,it.title,"")}
        val state=SettingsState(subscriptions=all,hiddenSubscriptions=setOf("mimo","glm"))
        assertEquals(5,state.visibleSubscriptions.size)
        assertEquals(7,state.copy(hiddenSubscriptions=emptySet()).visibleSubscriptions.size)
        assertEquals(0,state.copy(hiddenSubscriptions=all.map{it.id}.toSet()).visibleSubscriptions.size)
    }
}
