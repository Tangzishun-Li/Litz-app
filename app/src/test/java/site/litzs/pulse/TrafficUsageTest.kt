package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.OwnedFace

class TrafficUsageTest {
    @Test fun ownedTrafficExpiresPerNodeAtFiveMinutesOrShanghaiMidnight() {
        val midnight = java.time.Instant.parse("2026-03-01T16:00:00Z").epochSecond
        val a = OwnedNode("alpha", "测试甲", midnight - 1, "2026-03-01", 1234, 1234)
        val b = OwnedNode("beta", "测试乙", midnight, "2026-03-02", 0, 0)
        assertTrue(a.fresh(midnight - 1))
        assertFalse(a.fresh(midnight))
        assertEquals(midnight, a.expires)
        assertFalse(b.fresh(midnight - 1))
        assertTrue(b.fresh(midnight + 300))
        assertFalse(b.fresh(midnight + 301))
        assertFalse(b.copy(day = a.day).fresh(midnight))
        assertEquals("03/02 00:00", b.sampled)
        assertEquals(Long.MAX_VALUE, b.copy(upload = Long.MAX_VALUE, download = 1).total)
        val face = OwnedFace(listOf(a, b), midnight + 60)
        assertTrue(face.description.contains("测试甲，等待新采样"))
        assertFalse(face.description.contains(volume(a.total)))
        assertTrue(face.description.contains("合计 0 B"))
        assertFalse(face.copy(failed = true).description.contains("合计"))
    }

    @Test fun ownedChoicesKeepTheirOrderAndNeverFallBackAcrossAccounts() {
        val a = OwnedNode("alpha", "测试甲", 1, "1970-01-01", 0, 1)
        val b = a.copy(id = "beta", label = "测试乙")
        val c = a.copy(id = "gamma", label = "测试丙")
        assertEquals(listOf(a, b), ownedRows(listOf(a, b, c), emptyList()))
        assertEquals(listOf(b, a), ownedRows(listOf(a, b, c), listOf("beta", "alpha")))
        assertEquals(listOf(null, a), ownedRows(listOf(c, a), listOf("beta", "alpha")))
        assertFalse(validOwnedIds(listOf("alpha", "alpha")))
        assertFalse(validOwnedIds(listOf("alpha", "beta", "gamma")))
        assertFalse(validOwnedIds(listOf("a".repeat(33))))
        assertFalse(validOwnedIds(listOf("../account")))
        val routes = ServiceRoutes("https://test.invalid/pulse", "https://test.invalid/edge")
        val owner = ownedScope(routes, "device-a", "pair-a")
        assertNotEquals(owner, ownedScope(routes, "device-b", "pair-a"))
        assertNotEquals(owner, ownedScope(routes, "device-a", "pair-b"))
        assertNotEquals(owner, ownedScope(routes.copy(edge = routes.edge + "-b"), "device-a", "pair-a"))
        assertNotEquals(owner, ownedScope(routes.copy(hub = routes.hub + "-b"), "device-a", "pair-a"))
    }

    @Test fun datedTermDoesNotGetOverwritten() {
        val z=java.time.ZoneId.of("Asia/Shanghai")
        val end=endOfTerm(java.time.LocalDate.of(2024,2,1),29,z)
        assertEquals("2024-02-29T23:59:59",java.time.Instant.ofEpochSecond(end).atZone(z).toLocalDateTime().toString())
        val stored=TrafficLine("t","plan",TrafficRoute.PHONE,3,manualExpiry=end)
        assertEquals(end,stored.copy(usage=TrafficUsage(expire=99)).expires)
        assertNull(stored.copy(manualExpiry=null).expires)
        assertEquals(26L,TrafficUsage.parse(listOf("total=50.00; upload=2.0; download=22"))?.remaining)
        assertNull(TrafficUsage.parse(listOf("total=50.5")))
    }
    @Test
    fun fieldsAreBytesAndUnixSeconds() {
        val u =
            TrafficUsage.parse(
                listOf(" Upload=1 ; DOWNLOAD = 23 ; total=50", "expire=1900000000000,other=secret")
            )!!
        assertEquals(24L, u.used)
        assertEquals(26L, u.remaining)
        assertEquals(1900000000L, u.expire)
        assertEquals(.52f, u.fraction!!, .0001f)
        assertEquals("26 B", u.remainingText)
        assertEquals("10 GiB", volume(10737418240L))
        assertEquals("160 GiB", volume(160L * 1024 * 1024 * 1024))
        assertEquals("0 B", volume(0))
    }

    @Test
    fun missingAndInvalidAreNotFreeOrExhausted() {
        assertNull(TrafficUsage.parse(emptyList()))
        assertNull(TrafficUsage.parse(listOf("upload=3;upload=7")))
        assertNull(
            TrafficUsage.parse(
                listOf("upload=9999999999999999999;download=-1;expire=9999999999999999")
            )
        )
        val missing = TrafficUsage.parse(listOf("total=900;upload=1;download=-5"))!!
        assertNull(missing.remaining)
        assertNull(missing.fraction)
        assertEquals("未提供", missing.remainingText)
        val unlimited = TrafficUsage.parse(listOf("total=0;expire=0"))!!
        assertEquals("不限流量", unlimited.remainingText)
        assertNull(unlimited.fraction)
        assertEquals("无固定期限", expiryLabel(unlimited.expire, 999))
        assertEquals("已到期", expiryLabel(400, 401))
        assertEquals("剩 1 天", expiryLabel(86500, 100))
    }

    @Test
    fun usageClampsWithoutOverflow() {
        assertEquals(Long.MAX_VALUE, TrafficUsage(Long.MAX_VALUE, 1L, 8192).used)
        assertEquals(0L, TrafficUsage(Long.MAX_VALUE, 2L, 8192).remaining)
        assertEquals(0f, TrafficUsage(80, 10, 89).fraction)
        assertEquals(1f, TrafficUsage(0, 0, 768).fraction)
    }

    @Test
    fun useOnlyUnambiguousHttpsLinks() {
        for (s in
            listOf(
                "http://example.org/path",
                "https://u:p@example.org",
                "https://@example.org",
                "https://example.org/foo#token",
                "https://example.org/\nfoo",
                "https://example.org\\path",
                "https://example.org//url",
                "vmess://abc",
                "https://example.org/" + "a".repeat(3001),
            )) assertNull(s, subscriptionAddress(s))
        val address = "https://example.org:8443/api/v1/a?token=t%2Fe%3D&lang=1"
        assertEquals(address, subscriptionAddress(address)?.toString())
    }

    @Test
    fun leadAndExpiryAreIndependentOfNetwork() {
        assertEquals(emptyList<Long>(), reminderAt(null, 7, 10))
        assertEquals(emptyList<Long>(), reminderAt(0, 7, 10))
        assertEquals(emptyList<Long>(), reminderAt(200, 0, 10))
        assertEquals(listOf(10L, 200L), reminderAt(200, 3, 10))
        assertEquals(listOf(200L), reminderAt(200, 3, 203))
        assertEquals(listOf(13600L, 100000L), reminderAt(100000, 1, 10))
    }
}
