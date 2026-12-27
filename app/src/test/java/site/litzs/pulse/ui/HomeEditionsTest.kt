package site.litzs.pulse.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeEditionsTest {
    private val today = LocalDate.of(2027, 1, 1)
    private val radar = HomeUpdateKind.Radar
    private val digest = HomeUpdateKind.Digest
    private fun target(id: String, feed: Long = 1) = HomeUpdateTarget.Article("sample", feed, id)

    @Test fun bothIssuesSurviveTheCacheAndKeepTheirOwnExactArticle() {
        val news = HomeUpdates(today)
        val noon = target("noon")
        val evening = target("evening")
        val title = "GitHub 项目雷达 · 2027 年 1 月 1 日 · "
        val source = "GitHub 项目雷达"
        news.article(noon, title + "午间版", source, 12, "article", "", radar = true, unread = true)
        news.article(evening, title + "晚间版", source, 22, "article", "", radar = true)
        news.article(target("alert"), title + "晚间版未通过送达检查", source, 23, "article", "",
            radar = true, unread = true)
        news.article(target("older"), "2026-12-31 晚间版", source, 25, "article", "", radar = true, unread = true)
        val rows = news.snapshot().rows(HomeUpdates(today))
        val editions = homeEditions(rows, radar, today)
        assertEquals(listOf("今天晚间", "今天午间"), editions.map { it.label })
        assertEquals(listOf(false, true), editions.map { it.unread })
        assertEquals(listOf(evening, noon), editions.map { it.item.target })
        assertSame(rows.last(), editions.last().item)
        assertEquals(noon, news.snapshot(noon).rows().single().target)
        assertTrue(news.snapshot(noon.copy(account = "another")).rows().isEmpty())
        assertTrue(news.snapshot(noon.copy(feedId = 2)).rows().isEmpty())
        assertTrue(followOrder(rows).isEmpty())
    }

    @Test fun reissuedNoonReportDoesNotReplaceLastNightsEveningReport() {
        val news = HomeUpdates(today)
        fun publish(id: String, edition: String, at: Long) =
            news.article(target(id), "2026-12-31 · $edition", "GitHub 项目雷达", at, "article", "", radar = true)
        publish("night", "晚间版", 21)
        publish("correction", "晚间版", 22)
        publish("noon", "午间版", 23)
        assertEquals(target("correction"), news.snapshot().rows().single().target)
    }

    @Test fun aNewCopyOfTodaysMailReplacesTheOldOneAndLeavesRoomForOneUnreadDay() {
        val news = HomeUpdates(today)
        fun mail(id: String, date: String, published: Long, unread: Boolean) =
            news.article(target(id, 2), "每日邮件汇总 · " + date, "每日邮件汇总", published, "article", "",
                unread = unread)
        mail("old", "2026-12-30", 10, true)
        mail("yesterday", "2026-12-31", 20, true)
        mail("first", "2027-01-01", 30, true)
        mail("new", "2027-01-01", 31, false)
        news.article(target("other", 3), "每日邮件汇总 · 2027-01-01", "其他订阅", 40, "article", "", unread = true)
        val editions = homeEditions(news.snapshot().rows(), digest, today)
        assertEquals(listOf("今天", "昨天"), editions.map { it.label })
        assertEquals(listOf(target("new", 2), target("yesterday", 2)), editions.map { it.item.target })
        assertFalse(editions.first().unread)
        assertTrue(editions.last().unread)
    }

    @Test fun aReadLatestIssueCanReopenAndEarlierReadIssuesStayQuiet() {
        val news = HomeUpdates(today)
        val source = "每日邮件摘要"
        news.article(target("earlier"), "2026-12-30", source, 10, "article", "")
        news.article(target("latest"), "2026-12-31", source, 20, "article", "")
        val latest = homeEditions(news.snapshot().rows(), digest, today).single()
        assertEquals("昨天", latest.label)
        assertEquals(target("latest"), latest.item.target)
        assertFalse(latest.unread)
    }

    @Test fun oldHeadingsUseDeviceTimeButPrintedDatesAndEditionsSurviveDelayedDelivery() {
        val stamp = Instant.parse("2026-12-31T16:30:00Z").epochSecond
        val item = HomeUpdate(radar, "旧版日报", "GitHub 项目雷达", stamp, null, null, target("legacy"))
        fun label(row: HomeUpdate, offset: Int) =
            homeEditions(listOf(row), radar, today, ZoneOffset.ofHours(offset)).single().label
        assertEquals("今天", label(item, 8))
        assertEquals("昨天晚间", label(item, 2))
        assertEquals("今天午间", label(item.copy(published = stamp + 12 * 3600), 8))
        assertEquals("昨天晚间", label(item.copy(title = "2026-12-31 晚间版"), 8))
        assertEquals("今天午间", label(item.copy(title = "2026-02-30 午间版"), 8))
        assertEquals("最新一期", label(item.copy(published = 0), 8))
    }
}
