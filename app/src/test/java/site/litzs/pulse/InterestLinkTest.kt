package site.litzs.pulse

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.interests.*

class InterestLinkTest {
    @Test fun onePlatformIdAcrossMessySharesAndOrdinaryUrls() {
        val one = ShareLinks.scan("【山中晨光】 https://www.xiaohongshu.com/explore/demo-note?utm_medium=copy 复制后打开", 1)
        val two = ShareLinks.scan("https://www.xiaohongshu.com/discovery/item/demo-note", 2)
        val short = ShareLinks.scan("木舟 https://xhslink.com/a/synthetic", 3)
        val video = ShareLinks.scan("https://www.bilibili.com/video/BV0000000001?p=5", 2)
        val all = unify(emptyList(), one + two + short + video)
        assertEquals("山中晨光", one.single().title)
        assertFalse(one.single().url.contains("utm_"))
        assertEquals(one.single().key, two.single().key)
        assertEquals(3, all.added)
        assertEquals(1, all.merged)
        assertEquals(Origin.BILI, video.single().origin)
        assertEquals("木舟", short.single().title)
        assertNull(short.single().saved)
    }

    @Test fun extractedTargetsStayWithinKnownDomains() {
        listOf("https://github.com@fake.invalid/demo/repo", "https://fake.invalid@github.com/demo/repo",
            "https://github.com:8443/demo/repo", "https://www.bilibili.com.invalid/video/BV0000000001",
            "file:///note", "https://github.com/../demo", "https://github.com/demo/%2e%2e",
            "https://b23.tv/..", "https://www.xiaohongshu.com/user/profile/demo",
            "https://www.xiaohongshu.com/explore/%2Fadmin").forEach { assertNull(ShareLinks.parse(it, 1)) }
        assertEquals("g:orchard/notes", ShareLinks.parse("https://github.com/Orchard/Notes/issues/1", 3)?.key)
        assertEquals("123", ShareLinks.folder("https://space.bilibili.com/12/favlist?fid=123&ftype=create"))
        assertEquals("123", ShareLinks.folder("https://www.bilibili.com/medialist/play/ml123"))
        assertNull(ShareLinks.folder("https://demo.invalid/?fid=123"))
        assertNull(ShareLinks.folder("0"))
    }

    @Test fun civilDatesUseTheChosenZoneAndNoTimestampIsManufactured() {
        val midnight = LocalDate.of(2025, 1, 1)
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals(midnight, sourceDay("2024-12-31T16:00:00Z", zone))
        assertEquals(midnight, sourceDay("1735660800", zone))
        assertEquals(midnight, sourceDay("1735660800000", zone))
        assertEquals(midnight, sourceDay("2025/01/01 00:00", zone))
        assertNull(sourceDay("not a date", zone))
        assertNull(sourceDay("1900-01-01", zone))
        assertNull(sourceDay("0", zone))
    }
}
