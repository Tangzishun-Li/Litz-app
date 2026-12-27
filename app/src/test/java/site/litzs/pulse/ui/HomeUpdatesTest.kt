package site.litzs.pulse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeUpdatesTest {
    private fun article(id: String, feed: Long = 1) = HomeUpdateTarget.Article("selected", feed, id)
    private val repository = HomeUpdateTarget.Repository("", "g:sample/tool", "v2.0+demo")

    @Test fun newestDailyIssueIsChosenBySourceEvenWithoutABody() {
        val news = HomeUpdates()
        val sources = listOf("每日邮件汇总", "每日邮件摘要", "每日简报", "每日摘要", "每日简要摘要")
        for ((index, source) in sources.withIndex()) {
            news.article(article("digest$index"), "星期一", source, index.toLong(), "article", "")
            assertEquals(source, news.rows().single().source)
        }
        news.article(article("radar"), "午刊", "GitHub 项目雷达", 10, "article", "", radar = true)
        news.article(article("previous"), "昨日", "GitHub 项目雷达", 2, "article", "", radar = true)
        news.article(article("wrong"), "每日摘要", "转载每日摘要", 999, "article", "")
        news.article(article("ordinary"), "GitHub 项目雷达", "其他新闻", 999, "article", "")
        assertEquals(listOf(article("radar"), article("digest4")), news.rows().map { it.target })
    }

    @Test fun exactReleaseAndCommitFeedsMergeWithTrackedReleasesByProjectAndTag() {
        val news = HomeUpdates()
        val watched = HomeUpdates()
        watched.tracked(repository, "Sample/Tool", "版本", 10)
        val unknownDay = HomeUpdateTarget.Repository("local", "g:other/project", "v2.0+demo")
        watched.tracked(unknownDay, "other/project", "", 0)
        val repo = "https://github.com/Sample/Tool"
        val release = article("release", 12)
        news.article(release, "版本消息", "Release notes from sample/tool", 20, "article",
            "$repo/releases/tag/v2.0%2Bdemo")
        val commit = article("commit", 13)
        news.article(commit, "修复显示", "Recent Commits to Sample/Tool:main", 21, "article",
            "$repo/commit/" + "a".repeat(40))
        val rows = news.snapshot().rows(watched.snapshot())
        assertEquals(listOf(commit, unknownDay, release), rows.map { it.target })
        assertTrue(rows.all { it.kind == HomeUpdateKind.Repository })
        assertEquals(0L, rows[1].published)
        assertEquals("Sample/Tool", rows.first().source)
    }

    @Test fun thirdPartyMentionsAndWrongProjectIdentitiesDoNotBecomeUpdates() {
        val news = HomeUpdates()
        val link = "https://github.com/sample/tool/releases/tag/v2"
        news.article(article("other"), "分享", "普通新闻", 1, "article", link)
        news.article(article("other-project"), "分享", "Releases from sample/tools", 1, "article", link)
        news.article(article("issue"), "分享", "sample/tool", 1, "article", "https://github.com/sample/tool/issues/1")
        news.article(article("invalid"), "分享", "sample/tool", 1, "article", "https://github.com/sample/tool/commit/abc")
        news.article(article("lookalike"), "分享", "sample/tool", 1, "article",
            "https://github.com.example.invalid/sample/tool/releases/tag/v2")
        news.tracked(repository, "sample/different", "版本", 1)
        news.tracked(repository.copy(tag = ""), "sample/tool", "版本", 1)
        assertTrue(news.rows().isEmpty())
    }

    @Test fun bothVideoPlatformsRotateCreatorsBeforeTakingAnotherFromTheSameChannel() {
        val news = HomeUpdates()
        for (n in 0..12) {
            val creator = when (n) { 0 -> "乙"; 1 -> "丙"; else -> "甲" }
            val id = n.toString().padStart(10, '0')
            news.article(article("yt$n"), "影片 $n", "YouTube · 频道", n.toLong(), "video",
                "https://www.youtube.com/watch?v=A$id", creator)
            news.article(article("bv$n"), "投稿 $n", creator, n.toLong(), "bili",
                "https://www.bilibili.com/video/BV$id/?p=2")
        }
        news.article(article("mirror"), "相同影片", "备用源", 4, "youtube", "https://youtu.be/A0000000012")
        val rows = news.snapshot().rows()
        for (kind in listOf(HomeUpdateKind.Bilibili, HomeUpdateKind.YouTube)) {
            val group = rows.filter { it.kind == kind }
            assertEquals(8, group.size)
            assertEquals(listOf("甲", "丙", "乙", "甲"), group.take(4).map { it.source })
            assertEquals(12L, group.first().published)
        }
        assertFalse(rows.any { it.target == article("mirror") })
    }

    @Test fun videoSubscriptionAndCanonicalItemAddressMustAgree() {
        val news = HomeUpdates()
        val watch = "https://www.youtube.com/watch?v=abc123_XYz0"
        news.article(article("wrong-host"), "稿件", "频道", 3, "bili", watch)
        news.article(article("wrong-source"), "稿件", "图文", 3, "article", watch)
        news.article(article("wrong-kind"), "稿件", "YouTube · 频道", 3, "video",
            "https://www.bilibili.com/video/BV0000000001")
        news.article(article("redirect"), "稿件", "频道", 3, "video", "https://example.invalid/?to=$watch")
        news.article(article("ambiguous"), "稿件", "频道", 3, "video", "$watch&v=xyz123_XYz0")
        news.article(article("bad-id", 0), "稿件", "频道", 3, "youtube", watch)
        assertTrue(news.rows().isEmpty())
    }

    @Test fun genericFreshRssSourcesNeedAnIdentifiableChannelOrCorroboratingPosts() {
        val news = HomeUpdates()
        val watch = "https://www.youtube.com/watch?v=abc123_XYz0"
        val first = article("first", 10)
        news.article(first, "第一期", "频道甲", 10, "article", watch)
        news.article(article("mirror", 10), "镜像", "频道甲", 9, "article", "https://youtu.be/abc123_XYz0")
        news.article(article("other", 11), "不同源", "频道甲", 12, "rss", "https://youtu.be/abc123_XYz1")
        news.article(first.copy(account = "another"), "不同账号", "频道甲", 13, "rss", "https://youtu.be/abc123_XYz2")
        assertTrue(news.rows().isEmpty())
        news.article(article("second", 10), "第二期", "频道甲", 11, "article", "https://youtu.be/abc123_XYz1")
        assertEquals(2, news.rows().size)
        assertEquals(first, news.snapshot(first).rows().single().target)
        news.article(article("bili", 12), "投稿", "作者乙", 14, "rss",
            "https://www.bilibili.com/video/BV0000000001", author = "作者乙")
        news.article(article("channel", 13), "直播", "UC1234567890123456789012", 15, "article",
            "https://youtube.com/live/abc123_XYz2")
        assertEquals(setOf(first, article("second", 10), article("bili", 12), article("channel", 13)),
            news.rows().map { it.target }.toSet())
    }

    @Test fun mixedAuthorsAndPlatformsCannotPromoteAnOrdinaryFeed() {
        val news = HomeUpdates()
        news.article(article("a"), "甲", "新闻", 1, "rss", "https://youtu.be/abc123_XYz0", author = "甲")
        news.article(article("b"), "乙", "新闻", 2, "rss", "https://youtu.be/abc123_XYz1", author = "乙")
        news.article(article("c", 2), "稿件", "聚合", 3, "article", "https://youtu.be/abc123_XYz2")
        news.article(article("d", 2), "视频", "聚合", 4, "article", "https://m.bilibili.com/video/av123")
        assertTrue(news.rows().isEmpty())
    }

    @Test fun snapshotsRetainExactTargetsAndOnlyTheAllowedMediaReferences() {
        val news = HomeUpdates()
        val item = article("opaque/item", 500)
        news.article(item, "合成视频", "频道", 42, "video", "https://youtube.com/shorts/abc123_XYz0",
            thumbnail = "allowed", avatar = "omit")
        val snapshot = news.snapshot { it?.takeIf { raw -> raw == "allowed" } }
        val row = snapshot.rows().single()
        assertEquals(item, row.target)
        assertEquals("allowed", row.thumbnail)
        assertEquals(null, row.avatar)
        assertFalse(row.toString().contains(row.title))
        assertFalse(item.toString().contains(item.entryId))
        news.article(article("later"), "合成视频", "其他", 50, "youtube", "https://youtube.com/live/abc123_XYz1")
        assertEquals(1, snapshot.rows().size)
    }
}
