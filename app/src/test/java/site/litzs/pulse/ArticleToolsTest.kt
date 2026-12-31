package site.litzs.pulse

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.*
import site.litzs.pulse.ui.ReaderUnit
import site.litzs.pulse.ui.readerInterval
import site.litzs.pulse.ui.readingReturnId

class ArticleToolsTest {
    @Test fun scheduledReaderAlertsUseTheNextLocalSlotWithNoReplayAtMidnight() {
        val morning = java.time.LocalDateTime.of(2026, 12, 31, 8, 0)
        val times = setOf(1200, 480, -1, 1440)
        assertNull(nextReminder(emptySet(), morning))
        assertEquals(morning, nextReminder(times, morning.minusSeconds(1)))
        assertEquals(morning.plusHours(12), nextReminder(times, morning))
        assertEquals(morning.plusDays(1), nextReminder(times, morning.plusHours(12)))
        assertEquals(morning.plusHours(16), nextReminder(setOf(0), morning))
        val note = ReaderNotice("opaque", 7, "source", SourceRule(notify = true, reminders = times))
        assertNotEquals(note.key("first"), note.key("second"))
        assertFalse(note.key("first").contains("opaque"))
    }

    @Test fun customReaderIntervalsKeepExactMinutesAndValidateConvertedBounds() {
        assertEquals(15, ReaderUnit.Minutes.parse("15"))
        assertEquals(47, ReaderUnit.Minutes.parse("47"))
        assertEquals(660, ReaderUnit.Hours.parse("11"))
        assertEquals(12960, ReaderUnit.Days.parse("9"))
        assertEquals(525600, ReaderUnit.Days.parse("365"))
        assertEquals("9 天", readerInterval(12960))
        assertEquals("11 小时", readerInterval(660))
        assertEquals("47 分钟", readerInterval(47))
        assertEquals("仅手动", readerInterval(0))
        for (bad in listOf("14", "0", "-37", "17.5", "", "1 5", "525601", "99999999"))
            assertNull(ReaderUnit.Minutes.parse(bad))
        assertNull(ReaderUnit.Days.parse("366"))
        assertNull(ReaderUnit.Hours.parse("999999"))
        assertTrue(runCatching { ReaderPlan(minutes = 14) }.isFailure)
        assertTrue(runCatching { ReaderPlan(intervals = mapOf(2L to 525601)) }.isFailure)
    }

    @Test fun readerPeriodOnlyIncludesActiveSubscriptionsThatBelongToItsGroup() {
        fun feed(id: Long) = Feed(id, "合成来源", "", 0, false)
        val plan = ReaderPlan(minutes = 47, onStart = true)
            .withInterval(1, 0).withInterval(2, 19).withInterval(3, 19).withInterval(4, 47)
        assertEquals(listOf(19, 47), plan.periods)
        assertEquals(plan.intervals, ReaderPlan.decoded(plan.encoded()))
        assertFalse(plan.toString().contains("19"))
        val custom = ReaderSyncScope(plan, 19)
        val standard = ReaderSyncScope(plan, 47)
        val opening = ReaderSyncScope(plan)
        assertFalse(custom.includes(feed(1)))
        assertFalse(standard.includes(feed(1)))
        assertFalse(opening.includes(feed(1)))
        assertTrue(custom.includes(feed(2)))
        assertFalse(standard.includes(feed(2)))
        assertTrue(standard.includes(feed(4)))
        assertTrue(standard.includes(feed(5)))
        assertTrue(opening.includes(feed(2)))
        assertFalse(custom.includes(feed(3).copy(disabled = true)))
        val manualDefault = plan.copy(minutes = 0).withInterval(4, null)
        assertEquals(listOf(19), manualDefault.periods)
        assertTrue(ReaderSyncScope(manualDefault).includes(feed(4)))
        assertFalse(ReaderSyncScope(manualDefault, 19).includes(feed(4)))
        assertFalse(manualDefault.withInterval(2, null).withInterval(3, null).automatic)
        assertTrue(runCatching { ReaderSyncScope(manualDefault, 47) }.isFailure)
    }

    @Test fun readYouOpmlPreservesSelectionsButNeverResolvesCredentialsOrEntities() {
        val rows = listOf(ReaderSource("山与海 & 树", "https://source.invalid/rss?a=1&b=2", "记录 <图>", true, true),
            ReaderSource("另一份", "https://source.invalid/other", browser = true))
        val withRules = ReaderOpml.write(rows + rows.first(), true)
        val parsed = ReaderOpml.read(withRules)
        assertEquals(rows, parsed.entries)
        assertEquals(0, parsed.skipped)
        assertFalse(rows.first().toString().contains("source.invalid"))
        val stripped = ReaderOpml.read(ReaderOpml.write(rows, false))
        assertTrue(stripped.entries.none { it.notify || it.fullContent || it.browser })
        for (bad in listOf("<!DOCTYPE opml>", "<!ENTITY foo SYSTEM 'file:///blocked'>"))
            assertTrue(runCatching { ReaderOpml.read(bad + withRules) }.isFailure)
        val input = """<opml><body><outline text="A" isDefault="true">
            <outline text="甲" xmlUrl="https://source.invalid/a"/>
            <outline text="乙" xmlUrl="https://source.invalid/a"/>
            <outline xmlUrl="https://user@source.invalid/private"/>
            <outline xmlUrl="file:///tmp/blocked"/>
            <outline xmlUrl="http://source.invalid/clear"/>
            </outline></body></opml>"""
        assertEquals(SourceImport(listOf(ReaderSource("甲", "https://source.invalid/a")), 4), ReaderOpml.read(input))
        assertTrue(runCatching { ReaderOpml.read("<opml/>") }.isFailure)
    }

    @Test fun readYouLocalRssAtomAndDiscoveryKeepStableIdsAndIgnoreActiveContent() {
        val source = ReaderSource("合成", "https://source.invalid/feeds/rss", id = 37)
        val rss = """<rss version="2.0"><channel><title>窗边</title>
            <item><title>图文</title><guid>stable</guid><link>/article</link>
            <author>合成作者</author>
            <pubDate>Sat, 05 Dec 2026 09:05:00 GMT</pubDate>
            <description>短摘要</description><content:encoded><![CDATA[<p>正文 <b>风</b></p>
            <script>hidden()</script><img src="/pic.png"><img src="/pixel" width="1">]]></content:encoded></item>
            <item><title>重复</title><guid>stable</guid></item></channel></rss>"""
        val entry = FeedDocument.parse(rss, source).rows.single()
        assertEquals("https://source.invalid/article", entry.link)
        assertEquals("合成作者", entry.author)
        assertEquals("", articleAuthor("editor@example.invalid"))
        assertEquals("https://source.invalid/pic.png", entry.thumbnail)
        assertTrue(entry.published > 0)
        assertTrue(entry.content.orEmpty().contains("<b>风</b>"))
        assertFalse(entry.content.orEmpty().contains("hidden"))
        assertEquals(entry.id, FeedDocument.parse(rss.replace("图文", "新版图文"), source).rows.single().id)
        assertNotEquals(entry.id, FeedDocument.parse(rss, source.copy(id = 38)).rows.single().id)
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom"><title>风声</title><entry>
            <link rel="self" href="self"/><link href="article"/><id>stable</id>
            <updated>2026-12-05T09:05:00Z</updated><summary>正文</summary></entry></feed>"""
        val second = FeedDocument.parse(atom, source).rows.single()
        assertEquals("https://source.invalid/feeds/article", second.link)
        assertEquals(entry.id, second.id)
        assertEquals(entry.published, second.published)
        assertTrue(runCatching { FeedDocument.parse("<!DOCTYPE rss>" + rss, source) }.isFailure)
        val html = """<html><head><link rel="alternate" type="application/rss+xml" href="/first">
            <link rel="alternate" type="application/atom+xml" href="http://source.invalid/bad"></head></html>"""
        assertEquals("https://source.invalid/first", discoverFeeds(html, source.address).single().address)
        val unsafe = """<base href="https://other.invalid/"><link rel="alternate" type="application/rss+xml"
            href="//user@source.invalid/rss"><link rel="alternate" type="application/atom+xml" href="atom">"""
        assertEquals("https://source.invalid/feeds/atom", discoverFeeds(unsafe, source.address).single().address)
        val media = """<rss><channel><item><guid>item</guid>
            <media:thumbnail url="https://user@source.invalid/thumbnail"/></item></channel></rss>"""
        assertNull(FeedDocument.parse(media, source).rows.single().thumbnail)
    }

    @Test fun readYouFullTextAndDiscoveryEnforceBoundedUnsignedContent() {
        val body = readerContent("""<nav>菜单</nav><article><h2>合成标题</h2>
            <span style="display:none">隐藏正文</span><p>内容</p><iframe src="/frame"></iframe>
            <img src="javascript:bad()"><img src="https://user@source.invalid/x"><img src="picture"></article>
            <aside>推荐</aside>""", "https://source.invalid/story/", true)
        assertEquals("合成标题 内容", body.summary)
        assertEquals(listOf("https://source.invalid/story/picture"), body.images)
        val unsafe = readerContent("""<img data-src="//user@source.invalid/image"><img src="">
            <a href="https://user@source.invalid/story">无链接</a>""", "https://source.invalid/", true)
        assertTrue(unsafe.images.isEmpty())
        assertFalse(unsafe.html.contains("href="))
        assertEquals("https://source.invalid/media", resolveHttpsSource("", "https://source.invalid/media"))
        assertEquals("", resolveHttpsSource("https://source.invalid/", "data:text/plain,body"))
        assertEquals("", resolveHttpsSource("https://source.invalid/", "http://source.invalid/image"))
        assertFalse(body.html.contains("隐藏正文"))
        assertFalse(body.html.contains("iframe"))
        val linked = readerContent("<a href='/safe'>可读</a><a href='javascript:bad'>不可点</a>",
            "https://source.invalid/article", true)
        assertEquals(listOf("https://source.invalid/safe", ""),
            readerText(linked.html, false).flatMap { it.runs }.map { it.link })
        val long = readerContent("文".repeat(380_000), "", true)
        assertTrue(long.truncated)
        assertEquals(360_000, long.html.length)
        assertEquals("https://github.com/example/site/releases.atom", githubFeed("example/site", true))
        assertEquals("https://github.com/example/site/commits.atom", githubFeed("https://github.com/example/site.git", false))
        assertTrue(runCatching { githubFeed("https://example.invalid/a/b", true) }.isFailure)
        val id = "UC" + "A".repeat(22)
        assertEquals(id, youtubeChannelId("<meta itemprop='channelId' content='" + id + "'>"))
        assertTrue(youtubeFeed(id).endsWith("channel_id=" + id))
        assertTrue(runCatching { youtubeFeed(id + "&other=1") }.isFailure)
    }

    @Test fun readYouScoresNeverIncludeAnUnlistedFeedAnotherAccountOrMalformedOpaqueId() {
        val now = InterestEngine.DAY * 100
        val prefix = "tag:google.com,2005:reader/item/"
        val entry = RssEntry(prefix + "000000000000001a", 81, "湿地", "", now / 1000, "", true, false)
        val rows = listOf(entry, entry.copy(id = "57"), entry.copy(id = "58", feed = 82),
            entry.copy(id = prefix.replace('.', 'x') + "000000000000001b"), entry.copy(id = "0001"))
        val events = rows.map { InterestEngine.vote("one", it, "", "湿地", true, 7, now) }
        assertEquals(setOf("26", "57"), publicScores("one", setOf("feed/81", "82"), rows, events, now).keys)
        assertTrue(publicScores("two", setOf("feed/81"), rows, events, now).isEmpty())
        assertTrue(publicScores("one", emptySet(), rows, events, now).isEmpty())
    }

    @Test fun readerReturnsByIdAcrossNewArrivalsRemovedStoriesAndUnreadChanges() {
        fun row(id: String) = Story(RssEntry(id, 81, "标题", "", 123, "", true, false), "河岸观察", "自然", 9, Kind.Article)
        val order = listOf("x", "a", "b", "c", "d")
        val remaining = listOf(row("new"), row("a"), row("d"))
        assertEquals("a", readingReturnId("a", order, remaining))
        assertEquals("d", readingReturnId("b", order, remaining))
        assertEquals("a", readingReturnId("d", order, remaining.dropLast(1)))
        assertEquals("a", readingReturnId("x", order, remaining))
        assertNull(readingReturnId("c", order, listOf(row("new"))))
        assertNull(readingReturnId("missing", order, remaining))
        assertNull(readingReturnId("a", order, emptyList()))
    }

    @Test fun readerSearchShowsALateMatchWithoutExposingHiddenTextOrChangingCards() {
        val body = "<p>" + "沿河而行".repeat(70) + "🚲 雨后 Tide 初涨</p><script>隐藏</script>"
        val card = readerCardExcerpt(body, "清晨", "河岸观察")
        assertEquals(240, card.length)
        assertFalse(card.contains("Tide"))
        val context = readerCardExcerpt(body, "清晨", "河岸观察", "tide")
        assertTrue(context.startsWith("…"))
        assertTrue(context.indexOf("Tide") in 1..12)
        assertFalse(context.contains("隐藏"))
        assertEquals(card, readerCardExcerpt(body, "清晨", "河岸观察", "没有匹配"))
    }

    @Test fun readYouCardFiltersAndNewArticleNoticesRespectPerSourceConsent() {
        val story = Story(RssEntry("a", 11L, "示例", "", 123, "", true, false), "来源", "记录", 8, Kind.Image)
        val feed = Feed(11L, "示例", "", 0, false, 8)
        val directory = RssSnapshot(emptyList(), listOf(feed), 123)
        val before = ReaderShelf(listOf(story), directory)
        val more = listOf(story.copy(entry = story.entry.copy(id = "b")),
            story.copy(entry = story.entry.copy(id = "c", unread = false, starred = true)))
        val current = before.copy(rows = before.rows + more, rules = mapOf(11L to SourceRule(notify = true)))
        assertTrue(ReaderFace().visible(current).isEmpty())
        assertEquals(2, ReaderFace(enabled = true, folder = 8).visible(current).size)
        assertEquals("c", ReaderFace(true, ViewMode.Stars, 11L).visible(current).single().entry.id)
        assertEquals(0, ReaderSchedule.increases(ReaderShelf(), current))
        assertEquals(1, ReaderSchedule.increases(before, current))
        assertEquals(0, ReaderSchedule.increases(before, current.copy(rules = emptyMap())))
        assertEquals(0, ReaderSchedule.increases(before, current.copy(directory =
            directory.copy(feeds = listOf(feed.copy(disabled = true))))))
        assertTrue(runCatching { ReaderPlan(minutes = 5) }.isFailure)
        assertEquals(0, ReaderPlan().minutes)
        val next = feed.copy(id = 12L)
        val sorted = current.copy(directory = directory.copy(feeds = listOf(feed, next)))
        val filter = InboxFilter(source = 11L)
        assertEquals(12L, site.litzs.pulse.ui.nextReaderFeed(sorted, filter)?.id)
        assertNull(site.litzs.pulse.ui.nextReaderFeed(sorted, filter.copy(query = "示例")))
        assertNull(site.litzs.pulse.ui.nextReaderFeed(sorted, filter.copy(mode = ViewMode.Unread)))
        assertNull(site.litzs.pulse.ui.nextReaderFeed(sorted.copy(assigned = mapOf(12L to Kind.Video)), filter))
    }

    @Test fun readYouArticleTextIsSelectableWithoutActiveContentAndKeepsStructure() {
        val blocks = readerText("<h2>晨间观察</h2><blockquote>岸上</blockquote>" +
            "<ol><li>鹭鸟</li><li><b>芦苇</b>与<i>水草</i></li></ol>" +
            "<p hidden>hidden</p><script>blocked()</script><img src='https://example.invalid/image'>" +
            "<pre>one\ntwo</pre><table><tr><th>名称</th><td>示例</td></tr></table>", true)
        assertEquals(listOf("h2","quote","list","list","pre","table"), blocks.map { it.role })
        assertEquals("1.  鹭鸟", blocks[2].runs.single().text)
        assertTrue(blocks[3].runs.first().bold)
        assertTrue(blocks[3].runs.last().italic)
        assertEquals("one\ntwo", blocks[4].runs.single().text)
        val long = "春".repeat(2999) + "🌱" + "江".repeat(45_000)
        val chunks = readerText(long, false)
        assertTrue(chunks.size > 12)
        assertEquals(long, chunks.flatMap { it.runs }.joinToString("") { it.text })
        assertFalse(chunks.any { it.runs.last().text.last().isHighSurrogate() })
        assertEquals("h1", readerText("# 观鸟\n\n**今日**", true).first().role)
    }

    @Test fun readYouMediaIsInDocumentOrderAndCanNeverBecomeAnActiveEmbed() {
        val body = readerContent("""<article><p>第一段</p><base href="https://other.invalid/">
            <figure><img src="../lake.jpg" alt="薄雾" onload="private"><figcaption>日出</figcaption></figure>
            <img style="display: none" src="private"><img width="1px" src="private">
            <video autoplay><source src="/film.mp4"></video><audio src="/track.ogg"></audio>
            <iframe src="private"></iframe><img src="https://localhost/private">
            <img src="javascript:private"><p>末段</p></article>""", "https://news.invalid/a/b", true)
        assertFalse(body.html.contains("private"))
        assertFalse(body.html.contains("autoplay"))
        assertFalse(body.html.contains("<img"))
        assertEquals(listOf("https://news.invalid/lake.jpg"), body.images)
        val rows = readerText(body.html, true)
        assertEquals(listOf("body", "figure", "caption", "figure", "figure", "body"), rows.map { it.role })
        assertEquals(listOf("image", "video", "audio"), rows.mapNotNull { it.figure?.type })
        assertEquals("薄雾", rows[1].figure?.label)
        assertEquals("日出", rows[2].runs.single().text)
        assertEquals("https://news.invalid/film.mp4", rows[3].figure?.url)
        val many = readerContent("<img src='/x'>".repeat(25), "https://news.invalid/")
        assertEquals(16, readerText(many.html, false).count { it.figure != null })
        for (url in listOf("http://news.invalid/p", "https://u@news.invalid/a", "https://[::1]/",
            "https://127.0.0.1/", "https://x.local/", "data:image/png,xxx", "file:///invalid"))
            assertNull(readerFigure("image", url, ""))
    }

    @Test fun readerSearchRecognizesBothBriefingNamesWithoutRenamingTheSource() {
        val entry = RssEntry("a", 11L, "GitHub 项目雷达 · 午刊", "", 123, "", true, false)
        val old = Story(entry, "GitHub 项目雷达", "专栏", 8, Kind.Article)
        val current = old.copy(source = BRIEF_FEED_TITLE, entry = entry.copy(title = "午刊"))
        val other = current.copy(source = "其他来源")
        assertEquals(listOf(old, current), InboxFilter(query = "仓库发现").select(listOf(old, current, other)))
        assertTrue(InboxFilter(query = "仓库发现 · 午刊").includes(old))
        assertTrue(InboxFilter(query = "项目雷达").includes(current))
        assertFalse(InboxFilter(query = "项目雷达", source = 99).includes(current))
        val feed = Feed(11, old.source, "", 0, false, 8)
        assertTrue(feed.matchesReaderTitle("仓库发现"))
        assertTrue(feed.copy(title = current.source).matchesReaderTitle("项目雷达"))
        assertFalse(feed.copy(title = "普通来源").matchesReaderTitle("项目雷达"))
        assertEquals("GitHub 项目雷达", old.source)
    }

    @Test fun sourceSummaryOnlyFoldsABoundedSectionAndKeepsTheOriginalIndices() {
        val translated = readerText("<h2>AI 摘要</h2><p>第一段</p><p>第二段</p>" +
            "<h2>中文译文</h2><p>译文内容</p><h2>原文</h2><p>Original text</p>", false)
        assertEquals(ReaderSummarySection(0, 1..2, true), readerSummarySection(translated))
        assertEquals(listOf(0, 3, 5), readerMatches(translated, "").map { it.first })
        assertEquals(listOf(2 to "第二段"), readerMatches(translated, "第二段"))
        assertTrue(hasStructuredSource("<h2>AI 摘要</h2><p>摘录</p><h2>正文</h2><p>文章内容</p>"))
        for (html in listOf(
            "<h2>Summary</h2><p>Overview</p><h2>Article</h2><p>The story.</p>",
            "<h2>来源摘要</h2><p>已有摘录</p><h2>全文</h2><p>文章内容</p>",
            "<p>AI 摘要</p><p>已有摘录</p><h2>正文</h2><p>文章内容</p>",
        )) {
            val entry = RssEntry("preview", 7L, "合成标题", "https://feeds.invalid/a", 1, "", true, false, html)
            assertNotNull(readerSummarySection(readerText(html, true)))
            assertFalse(needsArticleText(entry))
            assertFalse(improvesArticle(entry, readerContent("<p>" + "更长的网页内容。".repeat(20) + "</p>", entry.link, true)))
        }
        val illustrated = readerText("<figure data-media='image' data-url='https://images.invalid/morning.png'></figure>" +
            "<h2>摘要</h2><p>已有摘录</p><h2>正文</h2><p>文章内容</p>", false)
        assertEquals(ReaderSummarySection(1, 2..2, false), readerSummarySection(illustrated))
        assertEquals(ReaderSummarySection(0, 1..1, false), readerSummarySection(
            readerText("<p>摘要：</p><p>已有摘录</p><p>正文</p><p>文章内容</p>", false)))
        for (html in listOf(
            "<p>第一段</p><h2>摘要</h2><p>故事</p><h2>正文</h2><p>最后一段</p>",
            "<h2>摘要</h2><p>没有下一个标题</p>", "<h2>摘要</h2><h2>正文</h2><p>无摘要</p>",
            "<h2>AI 摘要</h2><p>仅有一段</p><h2>正文</h2>",
            "<h2>摘要</h2><p>段落</p><pre>代码</pre><h2>正文</h2><p>下一段</p>",
            "<h2>摘要</h2><p>段落</p><h2>附录</h2><p>下一段</p>",
        )) assertNull(readerSummarySection(readerText(html, false)))
    }

    @Test fun readYouGuideFindsSplitRunsAndEdgePullOnlySwitchesWhereAllowed() {
        val blocks = readerText("<h2>河边</h2><p>沿着<b>河岸</b>走</p><h3>渡口</h3>", true)
        assertEquals(listOf(0, 2), readerMatches(blocks, "").map { it.first })
        assertEquals(listOf(1 to "沿着河岸走"), readerMatches(blocks, "着河岸"))
        assertTrue(readerMatches(blocks, "山顶").isEmpty())
        assertEquals(0f, articlePull(50f, 30f, false, true), 0f)
        assertEquals(80f, articlePull(50f, 30f, true, false), 0f)
        assertEquals(-20f, articlePull(50f, -20f, true, true), 0f)
        assertEquals(-100f, articlePull(-80f, -20f, false, true), 0f)
        assertEquals(0f, articlePull(-80f, 0f, true, true), 0f)
    }

    @Test fun readYouAutomaticRequestsStripCampaignsRejectTrackersAndCheckEveryResolvedAddress() {
        val base = "https://media.invalid/"
        assertEquals(base + "sea.jpg?w=640", ReaderWeb.address(base + "sea.jpg?w=640&utm_source=demo#route", true))
        assertEquals(base + "story?id=42", ReaderWeb.address(base + "story?id=42&fbclid=test", false))
        assertEquals(base + "f.php?aa35acdf", ReaderWeb.icon(base + "f.php?aa35acdf", null))
        for (query in listOf("af0123BC", "h=af0123BC", "h=af0123BC&t=1700000000",
            "h=q2-Yx7_xo4s", "h=q2-Yx7_xo4s&t=1700000000")) {
            val icon = "/f.php?" + query
            val expected = "https://rss.invalid" + icon
            assertEquals(expected, ReaderWeb.icon(icon, base, "https://rss.invalid/api/greader.php"))
            assertEquals(expected, ReaderWeb.address(expected, true))
        }
        for (bad in listOf("h=test", "h=12345", "h=abc123&t=", "h=abc123&t=1.5", "h=abc123&t=-1",
            "h=abc123&t=1234567890123", "h=abc123&h=abc123", "t=10&h=abc123", "h=abc123&w=128",
            "h=abc123&utm_source=demo", "w=100", "abcdef&t=5", "h=%61bc123", "h=abc123&t=0&key=test",
            "q2-Yx7_xo4s", "h=q2-Yx7_xo4", "h=q2-Yx7_xo4ss", "h=q2-Yx7_xo4s=", "h=q2-Yx7_xo4s&t=1&w=2"))
            assertNull(ReaderWeb.address(base + "f.php?" + bad, true))
        assertNull(ReaderWeb.address(base + "f.php/extra?h=abc123", true))
        val resized = base + "lake.jpg@672w_378h_1c.webp"
        assertEquals(resized, ReaderWeb.address(resized, true))
        assertNull(ReaderWeb.address(resized, false))
        assertNull(ReaderWeb.address(base + "author@name.invalid/pic", true))
        assertEquals(base + "favicon.ico", ReaderWeb.icon(base + "?auth=hidden", base + "page?token=hidden"))
        assertNull(ReaderWeb.icon(null, "https://user@media.invalid/"))
        for (bad in listOf("https://127.1/x", "https://0x7f000001/x", "https://[::1]/",
            "https://user:pass@media.invalid/", "https://host.local/x", "https://intranet/x",
            "https://localhost/x", "http://media.invalid/x", "https://media.invalid:8443/x",
            "https://tracking.invalid/x", base + "capture?%74oken=test", base + "photo?signature=demo",
            base + "token/private", base + "%2574oken/private", base + "unsubscribe/demo",
            base + "open.gif", base + "pixel.jpg", base + "1x1.png", base + "a?id=token/demo")) {
            assertNull(ReaderWeb.address(bad, true))
            assertNull(ReaderWeb.address(bad, false))
        }
        assertNull(ReaderWeb.address(base + "scene?w=1", true))
        assertNull(ReaderWeb.address(base + "scene?w=800", false))

        fun address(vararg parts: Int) = java.net.InetAddress.getByAddress(ByteArray(parts.size) { parts[it].toByte() })
        fun v6(a: Int, b: Int, c: Int = 0, d: Int = 0) = java.net.InetAddress.getByAddress(
            byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()) + ByteArray(12))
        val allowed = address(8, 8, 8, 8)
        val routed = v6(0x26, 0x06, 0x47, 0)
        fun resolver(vararg values: java.net.InetAddress) = ReaderWeb.publicDns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = values.toList()
        })
        assertEquals(listOf(allowed, routed), resolver(allowed, routed).lookup("public.invalid"))
        for (local in listOf(address(0, 0, 0, 0), address(127, 0, 0, 1), address(10, 0, 0, 1),
            address(192, 168, 1, 1), address(172, 16, 1, 1), address(169, 254, 169, 254),
            address(100, 64, 0, 1), address(198, 18, 1, 1), address(192, 0, 2, 1), address(224, 0, 0, 1),
            v6(0xfc, 0), v6(0xfe, 0x80), v6(0x20, 1, 0xd, 0xb8), v6(0x20, 2, 0x7f), v6(0, 0x64, 0xff, 0x9b))) {
            assertFalse(ReaderWeb.routable(local))
            val mixed = resolver(allowed, local)
            assertTrue(runCatching { mixed.lookup("mixed.invalid") }.exceptionOrNull() is java.net.UnknownHostException)
        }
        assertTrue(runCatching { resolver().lookup("empty.invalid") }.isFailure)
    }

    @Test fun opaquePicturesAreNeverPublisherLinksOrThirdPartyMedia() {
        val id = "a4".repeat(32)
        val ref = "litz-rss:" + id
        val base = "https://news.invalid/"
        assertEquals(id, GatewayImages.id(ref))
        assertEquals(ref, GatewayImages.image(ref, gateway = true))
        assertEquals(base + "lake.jpg", GatewayImages.image(base + "lake.jpg", gateway = true))
        for (bad in listOf(id, ref + "0", ref.dropLast(1), ref.uppercase(), "litz-rss:" + id.uppercase(),
            "litz-rss://" + id, ref + "?w=100", " " + ref, ref + "\n", "litz-rss:" + "g".repeat(64))) {
            assertNull(GatewayImages.id(bad))
            assertNull(GatewayImages.image(bad, gateway = true))
        }
        for (link in listOf(ref, base + ref, base + "litz-rss%3A" + id, base + "item?x=" + ref, base + "#" + ref)) {
            assertEquals("", articleUrl(link))
            assertNull(ReaderWeb.address(link, true))
            assertNull(ReaderWeb.address(link, false))
            assertNull(GatewayImages.image(link, gateway = false))
            assertNull(readerFigure("image", link, ""))
            assertNull(readerFigure("video", link, "", gateway = true))
            assertNull(readerFigure("audio", link, "", gateway = true))
        }
        val picture = checkNotNull(readerFigure("image", ref, "湖面" + ref, gateway = true))
        assertEquals("湖面", picture.label)
        val html = picture.element().outerHtml()
        assertTrue(readerContent(html + "<img src='" + ref + "'>", base, true).images.isEmpty())
        assertTrue(readerText(html, true).none { it.figure != null })
        assertTrue(readerText("![外链](" + ref + ")", true, gateway = true).none { it.figure != null })
        assertEquals(picture, readerText(html, true, gateway = true).single().figure)
        val row = RssEntry("1", 7, "湖岸", base, 1, "", true, false, html)
        val foreign = ReaderContent(html, "", listOf(ref), false)
        assertTrue(articleBlocks(row, foreign, true, gateway = true).none { it.figure != null })
        assertEquals(ref, articleBlocks(row.copy(content = "", thumbnail = ref), null, true, gateway = true)
            .single().figure?.url)
    }

    @Test fun readYouShortArticlesPreserveEmbeddedMediaAndOlderCoverOnlyRows() {
        val link = "https://news.invalid/post"
        val old = RssEntry("1", 7, "清晨", link, 1, "河边", true, false, "<p>河边</p>",
            "https://news.invalid/original.jpg")
        assertTrue(needsArticleText(old))
        assertFalse(needsArticleText(old.copy(content = "文章".repeat(260))))
        assertTrue(needsArticleText(old.copy(content = "文章".repeat(260), truncated = true)))
        assertFalse(needsArticleText(old.copy(link = link + "?token=hidden", truncated = true)))
        assertFalse(improvesArticle(old, readerContent("<p>短</p>", link)))
        assertFalse(improvesArticle(old, readerContent("请先登录才能查看完整文章", link)))
        val complete = readerContent("""<article>
            <h2>一条长长的河流，连着远处的水乡和田野。</h2>
            <img data-original="/first.jpg" src="/pixel.gif" alt="远山">
            <picture><source srcset="/second.jpg 1x, /third.jpg 2x"><img></picture>
            <img style="width: 01px;" src="/small"><img src="/pixel.gif">
            <div style="opacity:0"><img src="/secret-image"></div>
            <img data-lazy-src="/last.jpg?utm_source=example">
            </article>""", link, true)
        assertTrue(improvesArticle(old, complete))
        assertEquals(listOf("first", "second", "last").map { "https://news.invalid/" + it + ".jpg" }, complete.images)
        assertEquals(complete.images, articleBlocks(old, complete, true).mapNotNull { it.figure?.url })
        assertEquals(old.thumbnail, articleBlocks(old, null, false).first().figure?.url)
        val textOnly = readerContent("<article>多一段更长的正文</article>", link, true)
        assertEquals(old.thumbnail, articleBlocks(old, textOnly, false).first().figure?.url)
        val cover = readerContent("""<meta property="og:image" content="/lake.jpg"><article>长文</article>""", link, true)
        assertEquals("https://news.invalid/lake.jpg", articleBlocks(old, cover, false).first().figure?.url)
        val channel = """<rss><channel><image><url>/logo.png</url></image><item><guid>1</guid>
            <enclosure type="image/png" url="/lake.jpg"/></item></channel></rss>"""
        val item = FeedDocument.parse(channel, ReaderSource("湖", link, id = 5)).rows.single()
        assertEquals("https://news.invalid/logo.png", item.sourceIcon)
        assertEquals(cover.images.single(), item.thumbnail)
        val video = """<feed><entry><id>preview</id><media:group>
            <media:content type="video/mp4" url="/movie"/>
            <media:thumbnail url="/preview.jpg"/></media:group></entry></feed>"""
        assertEquals("https://news.invalid/preview.jpg",
            FeedDocument.parse(video, ReaderSource("相册", link, id = 6)).rows.single().thumbnail)
    }

    @Test fun readYouDirectConnectionsNeverDowngradeOrReuseTheGatewayNamespace() {
        val base = "https://rss.invalid/sub"
        val endpoint = freshEndpoint(base + "/")
        assertEquals(base + "/api/greader.php", endpoint)
        assertEquals(endpoint, freshEndpoint(endpoint))
        for (invalid in listOf("http://rss.invalid", "https://test@rss.invalid", base + "?user=x",
            base + "#fragment", "file:///bad", base + "\n/header")) {
            assertTrue(runCatching { freshEndpoint(invalid) }.isFailure)
        }
        assertEquals("", articleUrl("javascript:alert(0)"))
        assertEquals("", articleUrl("https://user@rss.invalid"))
        val one = ReaderLogin(endpoint, "a", "fixture-first")
        val two = ReaderLogin(endpoint, "b", "fixture-second")
        assertNotEquals(one.id, two.id)
        assertNotEquals(one.id, readerScope("gateway", endpoint, "a"))
        val rotated = ReaderLogin(endpoint, "a", "fixture-rotated")
        assertEquals(one.id, rotated.id)
        val profiles = ReaderAccounts().withLogin(one).withLogin(two).withLogin(rotated)
        assertEquals(listOf(rotated, two), profiles.direct)
        assertSame(rotated, profiles.login)
        assertNull(profiles.without(one.id).login)
        assertFalse(profiles.toString().contains("fixture-"))
    }

    @Test fun readYouVotesStayLocalExpireAndKeepDiscoveryDiverse() {
        val now = InterestEngine.DAY * 100
        fun article(id: String, text: String, source: Long = 1L) =
            RssEntry(id, source, text, "", now / 1000, "", true, false)
        val seed = article("0", "日常读书")
        val pool = listOf(seed, article("1","湿地观鸟"), article("2","湿地植物"), article("3","湿地记录"),
            article("4","文具世界",2), article("5","湿地",3).copy(published=1))
        val vote = InterestEngine.vote("a",seed,"","湿地",true,7,now)
        val result = InterestEngine.brief("a",pool,listOf(vote),now)
        assertEquals(2,result.count { it.item.feed == 1L })
        assertEquals("4",result.last().item.id)
        assertTrue(result.last().explore)
        assertTrue(result.none { it.item.id in listOf("0","5") })
        assertTrue(InterestEngine.brief("b",pool,listOf(vote),now).isEmpty())
        assertTrue(InterestEngine.brief("a",pool,listOf(vote),vote.expires).isEmpty())
        assertTrue(InterestEngine.brief("a",pool,listOf(vote.copy(positive=false)),now).isEmpty())
    }

    @Test fun readYouShortChineseTopicsSurviveTokenizationWhileRepeatedFootersDoNot() {
        val now = InterestEngine.DAY * 40
        val footer = "加入读者交流群领取资料"
        val rows = listOf("地理地图", "中医药典", "阅读小记", "读者交流群").mapIndexed { i, title ->
            RssEntry(i.toString(), 5, title, "", now / 1000, footer, true, false)
        }
        val seed = rows[0].copy(id = "vote")
        for ((topic, index) in listOf("地理" to 0, "中医" to 1, "读者交流群" to 3)) {
            val vote = InterestEngine.vote("a", seed, "", topic, true, 7, now)
            val scores = InterestEngine.score("a", rows, listOf(vote), now)
            assertEquals(listOf(rows[index].id), scores.filter { it.score > 0 }.map { it.item.id })
            assertTrue(InterestEngine.score("a", rows, listOf(vote), now - 1).isEmpty())
        }
    }

    @Test fun readYouSectionsKeepSingleArticleOverridesSeparateFromSources() {
        val entry = RssEntry("001",3,"河岸观察","",123,"候鸟",true,false)
        val row = Story(entry,"摄影笔记","纪实",9,Kind.Image,Kind.Article,Marker.Jade)
        assertTrue(InboxFilter(kind=Kind.Image).select(listOf(row)).isEmpty())
        assertTrue(InboxFilter(kind=Kind.Article,mode=ViewMode.Marked,query="候鸟").includes(row))
        assertTrue(InboxFilter(kind=Kind.Image,source=3).includes(row))
        assertFalse(InboxFilter(folder=8).includes(row))
        assertFalse(InboxFilter(mode=ViewMode.Stars).includes(row))
        assertTrue(InboxFilter(kind=Kind.Image).includes(row.copy(section=null)))
        assertEquals(Kind.Video, Feed(3,"示例","",0,false,kind="bili").defaultKind())
        assertEquals(Kind.Social, Kind.guess("微博记录", ""))
        assertEquals(Kind.Image, Kind.guess("摄影精选", ""))
        assertEquals(Kind.Article, Kind.guess("城市日记", ""))
    }

    @Test fun readYouMarkdownPreservesRealHtmlAndSupportsPlainTextHeadings() {
        val html = "<pre># source</pre>"
        assertEquals(html, ArticleMarkdown.render(html, true))
        assertTrue(ArticleMarkdown.render("# 湖畔\n\n**小雨**", true).contains("<strong>小雨</strong>"))
        assertEquals("# 湖畔", ArticleMarkdown.render("# 湖畔", false))
    }

    private val access = mapOf(ArticleAction.TRANSLATE to setOf(ArticleRoute.SERVER, ArticleRoute.OFFLINE))
    private val prefs = ArticlePolicy("first", mapOf(12L to access))
    private fun request(account: String="first", id: Long=12, route: ArticleRoute=ArticleRoute.SERVER,
        revision: String="r1", language: String="zh-CN") = ArticleRequest(
        ArticleRef(account,id,"tag:article/alpha"),ArticleAction.TRANSLATE,route,language,
        "a fixture",revision,"fixture-v1")

    @Test fun permissionIsScopedToTheAccountSourceAndRoute(): Unit = runBlocking {
        var calls = 0
        var active = ArticleSupport("first",access)
        val adapter = object: ArticleTools {
            override fun support() = active
            override suspend fun perform(request: ArticleRequest): ArticleOutput {
                calls++
                return ArticleOutput(request.cacheKey(),"示例",10)
            }
        }
        assertFalse(ArticlePolicy("first").allows(request(), active))
        for (other in listOf(request("second"), request(id=17), request(route=ArticleRoute.PHONE_API),
            request(route=ArticleRoute.OFFLINE))) {
            assertTrue(runCatching { prefs.execute(other,adapter) }.isFailure)
        }
        assertEquals(0,calls)
        assertEquals("示例",prefs.execute(request(),adapter).plainText)
        active = active.copy(offline=true)
        assertEquals("示例",prefs.execute(request(route=ArticleRoute.OFFLINE),adapter).plainText)
        assertEquals(2,calls)
        val keys = listOf(request(),request(language="en"),request("second"),request(id=13),
            request(revision="r2"),request(route=ArticleRoute.OFFLINE)).map { it.cacheKey() }
        assertEquals(keys.size,keys.distinct().size)
    }

    @Test fun privateWidgetUsesCountsOnlyAndNeverReusesAnotherAccountsRows() {
        val cap = ArticleSupport("first",cards=ArticleCard.entries.toSet())
        val rows = List(8) { i -> RssEntry(i.toString(),1L,"测试"+i,"https://example.invalid",
            0,"摘要",i != 1,i==1,"hidden","https://example.invalid") }
        fun view(who:String,kind:ArticleCard,text:Boolean) = ArticleGlance.cached(who,cap,kind,text,ArticleSnapshot("first", rows,19))
        assertEquals(0,view("second",ArticleCard.HEADLINES,true).count)
        assertEquals(0,ArticleGlance.cached("first",cap,ArticleCard.HEADLINES,true,ArticleSnapshot("second",rows,19)).count)
        assertTrue(view("first",ArticleCard.HEADLINES,false).titles.isEmpty())
        assertTrue(view("first",ArticleCard.COUNTS,true).titles.isEmpty())
        assertEquals(7,view("first",ArticleCard.COUNTS,false).count)
        assertEquals(5,view("first",ArticleCard.HEADLINES,true).titles.size)
        assertEquals(listOf("测试1"),view("first",ArticleCard.SAVED,true).titles)
    }

    private fun entry(id: String, feed: Long = 12L) =
        RssEntry(id, feed, "合成标题", "", 17, "合成正文", true, false)

    @Test fun latePageCannotCrossAccountOrReviveAfterStop(): Unit = runBlocking {
        val start = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var generation = 1
        val row = entry("tag:opaque/0007")
        val old = ScopedPreview("first", 12, { generation == 1 }) {
            start.complete(Unit)
            release.await()
            PreviewPage("first", 12, RssBatch(listOf(row), "99"))
        }
        val query = RssQuery(feed = 12, cursor = "0012", limit = 12)
        val late = async { old.entries("first", query) }
        start.await()
        generation++
        val active = ScopedPreview("second", 12, { generation == 2 }) {
            PreviewPage("second", 12, RssBatch(listOf(row.copy(title = "新账号")), null))
        }
        val accepted = active.entries("second", query)
        release.complete(Unit)
        assertTrue(runCatching { late.await() }.exceptionOrNull() is CancellationException)
        assertEquals("新账号", accepted.items.single().title)
        assertEquals(row.id, accepted.items.single().id)
        assertNull(accepted.next)
        generation++
        assertTrue(runCatching { active.entries("second", query) }.exceptionOrNull() is CancellationException)
    }

    @Test fun previewValidatesEachPageBeforeMergingOpaqueIds(): Unit = runBlocking {
        var calls = 0
        val a = entry("tag:post/01")
        val b = entry("tag:post/1")
        val query = RssQuery(feed = 12, limit = 12)
        var page = PreviewPage("first", 12, RssBatch(listOf(a, a, b), "001"))
        val reader = ScopedPreview("first", 12, { true }) { calls++; page }
        assertTrue(runCatching { reader.entries("second", query) }.isFailure)
        for (bad in listOf(query.copy(feed = 99), query.copy(cursor = "bad"), query.copy(limit = 13),
            query.copy(search = "query"), query.copy(unreadOnly = true, starredOnly = true))) {
            assertTrue(runCatching { reader.entries("first", bad) }.isFailure)
        }
        assertEquals(0, calls)
        val first = reader.entries("first", query)
        assertEquals(listOf(a, b), first.items)
        val next = query.copy(cursor = first.next)
        page = page.copy(account = "second")
        assertTrue(runCatching { reader.entries("first", next) }.isFailure)
        page = page.copy(account = "first", feed = 13)
        assertTrue(runCatching { reader.entries("first", next) }.isFailure)
        page = page.copy(feed = 12, batch = RssBatch(listOf(a.copy(feed = 13)), null))
        assertTrue(runCatching { reader.entries("first", next) }.isFailure)
        page = page.copy(batch = RssBatch(listOf(a, entry("third")), "001"))
        val second = reader.entries("first", next)
        assertNull(second.next)
        assertEquals(listOf(a, b, entry("third")), PreviewList().append(first).append(second).items)
        val cycle = PreviewList().append(first).append(RssBatch(emptyList(), "2")).append(first)
        assertNull(cycle.next)
    }

    @Test fun unreadTotalsIncludeOrphansButNeverGuessUnknownOrPausedCounts() {
        val groups = (1L..9L).map { FeedCategory(it, "分类 " + it) }
        val feeds = groups.map { Feed(it.id, "合成源", "", 0, false, it.id, it.id.toInt()) }
        val original = FeedIndex(feeds, groups, false, null)
        val many = original.unreadDistribution()
        assertEquals(listOf(9L, 8L, 7L, 21L), many.groups.map { it.count })
        assertEquals("其他 6 类", many.groups.last().label)
        assertEquals(45L, many.total)
        val partial = original.copy(categories = emptyList(), feeds = listOf(
            feeds[0], feeds[1], feeds[2].copy(unread = null), feeds[3].copy(disabled = true),
            feeds[4].copy(unread = 0)))
        val mixed = partial.unreadDistribution()
        assertEquals(4, mixed.enabled)
        assertEquals(1, mixed.unknown)
        assertEquals(listOf(UnreadGroup("未分类", 3)), mixed.groups)
        assertEquals(3L, mixed.total)
        val missing = original.copy(feeds = feeds.map { it.copy(unread = null) }).unreadDistribution()
        assertNull(missing.total)
        assertTrue(missing.groups.isEmpty())
        val zero = original.copy(feeds = feeds.map { it.copy(unread = 0) }).unreadDistribution()
        assertEquals(0L, zero.total)
        assertTrue(zero.groups.isEmpty())
    }

    @Test fun selectiveRetryNeverExpandsIntoAGroupOrFullRefresh() {
        val group = FeedCategory(3, "每日", true)
        val feed = Feed(4, "天气", "", 1, false, categoryId = 3)
        val index = FeedIndex(listOf(feed, feed.copy(id = 5), feed.copy(id = 6, disabled = true),
            feed.copy(id = 7, errors = 0)), listOf(group), false, null)
        val action = FeedAction("selected", "重试", selected = listOf(5, 4))
        assertEquals(listOf("5", "4"), index.commands(action).map { it.path })
        for (bad in listOf(listOf(4L, 4L), listOf(6L), listOf(7L), listOf(8L), emptyList())) {
            assertTrue(index.commands(action.copy(selected = bad)).isEmpty())
        }
        for (blocked in listOf(index.copy(feedUnavailable = true), index.copy(busy = true),
            index.copy(cached = true), index.copy(capabilities = setOf("refresh", "group", "retry")))) {
            assertTrue(blocked.commands(action).isEmpty())
        }
        for (bad in listOf("all/", "category/99", "move/4/99", "move/4/3", "pause/6",
            "rename/4", "0", "04", "6", "99", "add/bili/0/3", "add/youtube/invalid/3")) {
            assertFalse(bad, index.allows(FeedAction(bad, "无效")))
        }
        assertFalse(index.supports("preview"))
        assertFalse(index.supports("renameCategory"))
        val scoped = index.copy(capabilities = setOf("preview", "renameCategory"), account = "a".repeat(64))
        assertTrue(scoped.supports("preview"))
        assertTrue(scoped.allows(FeedAction("rename-category/3", "分类", "晨报")))
        assertFalse(scoped.allows(FeedAction("rename-category/3", "分类", "每日")))
        assertFalse(scoped.allows(FeedAction("rename-category/3", "分类", "早/晚")))
        assertFalse(scoped.copy(account = null).supports("preview"))
        val report = FeedReport(200, "4", 1, 2, 0, false)
        assertNull(index.copy(report = report).reportFor("4", report))
        assertNull(index.copy(report = report).reportFor("5", null))
        assertEquals(report, index.copy(report = report).reportFor("4", null))
        assertEquals(FeedResult.SUBMITTED, FeedAction("4", "抓取").outcome(index, index).result)
        val rename = FeedAction("rename/4", "修改名称", "周末天气")
        val renamed = index.copy(feeds = listOf(feed.copy(title = "周末天气")))
        assertEquals(FeedResult.CONFIRMED, rename.outcome(index, renamed).result)
        assertEquals(FeedResult.SUBMITTED, rename.outcome(index, renamed.copy(busy = true)).result)
        assertEquals(FeedResult.SUBMITTED, rename.outcome(index, index).result)
    }

    @Test fun readYouSiteImagePatternsStayDomainScopedAndCarryOnlySameSiteReferer() {
        val gcoresThumb = "https://image.gcores.com/b82a05556ecda314944d85d86f22ce87-1920-1080.jpg?" +
            "x-oss-process=image/resize,limit_1,m_fill,w_626,h_292/quality,q_90"
        val gcoresBody = "https://image.gcores.com/778f1638df1df285a0f8581bd1729812-1920-1080.jpg?" +
            "x-oss-process=image/resize,limit_1,m_lfit,w_700,h_2000/quality,q_90/" +
            "watermark,image_d2F0ZXJtYXJrLnBuZw,g_se,x_10,y_10"
        val sspaiBody = "https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png?" +
            "imageView2/2/w/1120/q/90/interlace/1/ignore-error/1"
        val sspaiCover = "https://cdnfile.sspai.com/2026/12/08/675a4e4259d127a2126f7bae72f93113.png?" +
            "imageMogr2/auto-orient/thumbnail/!1374x/gravity/center/crop/1374x/ignore-error/1"
        val sspaiAvatar = "https://cdnfile.sspai.com/2026/11/30/efea39a1f11e271d7c02fc8f7c8c0440.png?" +
            "imageMogr2/auto-orient/thumbnail/!72x72r/gravity/center/crop/72x72/ignore-error/1"
        for (url in listOf(gcoresThumb, gcoresBody, sspaiBody, sspaiCover, sspaiAvatar))
            assertEquals(url, ReaderWeb.address(url, true))
        val encodedGcores = "https://image.gcores.com/778f1638df1df285a0f8581bd1729812-1920-1080.jpg?" +
            "x-oss-process=image%2Fresize%2Climit_1%2Cm_lfit%2Cw_700%2Ch_2000%2Fquality%2Cq_90%2F" +
            "watermark%2Cimage_d2F0ZXJtYXJrLnBuZw%2Cg_se%2Cx_10%2Cy_10"
        assertEquals(encodedGcores, ReaderWeb.address(encodedGcores, true))
        assertEquals(encodedGcores, ReaderWeb.address(encodedGcores + "&utm_source=demo#frag", true))
        assertNull(ReaderWeb.address(encodedGcores.replaceFirst("%2F", "%252F"), true))
        assertNull(ReaderWeb.address(sspaiBody, false))
        assertNull(ReaderWeb.address(gcoresBody, false))
        // Ordinary hosts keep the baseline generic transform rules; new host-specific syntax does not leak.
        assertNotNull(ReaderWeb.address("https://static.invalid/a.jpg?x-oss-process=image/resize,w_100", true))
        assertNotNull(ReaderWeb.address("https://static.invalid/a.jpg?imageview2=2/w/640/q/90", true))
        for (bad in listOf(
            "https://image.gcores.com/a.jpg?token=private",
            "https://image.gcores.com/a.jpg?x-oss-process=image/resize&next=private",
            "https://image.gcores.com/a.jpg?x-oss-process=image/resize&x-oss-process=image/resize",
            "https://image.gcores.com/a.jpg?x-oss-process=image/resize,w_1/quality,q_90",
            "https://image.gcores.com/a.jpg?x-oss-process=image/resize%2F..%2Fprivate",
            "https://image.gcores.com/a.jpg?x-oss-process=javascript:alert(1)",
            "https://evil.invalid/a.jpg?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1",
            "https://static.invalid/a.jpg?x-oss-process=image/resize,w_1/quality,q_90",
            "https://static.invalid/a.jpg?x-oss-process=image%2Fresize%2F..%2Fprivate",
            "https://static.invalid/a.jpg?x-oss-process=image/resize&x-oss-process=image/resize",
            "https://static.invalid/a.jpg?x-oss-process=" + "a".repeat(120),
            "https://static.invalid/a.jpg?imageMogr2/auto-orient/thumbnail/!72x72r",
            "https://cdnfile.sspai.com/a.png?imageView2/2/w/1120/q/90&token=private",
            "https://cdnfile.sspai.com/a.png?imageView2/2/w/1120/q/90/../private",
            "https://cdnfile.sspai.com/a.png?imageView2/2/w/1/q/90",
            "https://cdnfile.sspai.com/a.png?imageMogr2/auto-orient/thumbnail/!1x/gravity/center",
            "https://cdnfile.sspai.com/a.png?" + "imageMogr2/" + "a".repeat(200),
            "https://icon.zhiding.cn/beian/icon.png",
            "https://icon.solidot.org/images/btn/php.gif",
            "https://icon.solidot.org/images%2Fbtn%2Fphp.gif",
            "https://icon.solidot.org/images%2Fa7c7.png",
            "https://static.invalid/site/beian/icon.png",
            "https://static.invalid/site%2Fbeian%2Ficon.png",
            "https://static.invalid/be%69an/icon.png"
        )) assertNull(bad, ReaderWeb.address(bad, true))
        assertEquals("https://sspai.com/", imageReferer(sspaiBody, "https://sspai.com/post/119798"))
        assertEquals("https://sspai.com/",
            imageReferer("https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png",
                "https://sspai.com/post/119798"))
        assertEquals("https://sspai.com/", imageReferer(sspaiBody, "https://www.sspai.com/post/1"))
        assertNull(imageReferer(sspaiBody, null))
        assertNull(imageReferer(sspaiBody, "https://sspai.com.evil.invalid/post/1"))
        assertNull(imageReferer(sspaiBody, "https://evilsspai.com/post/1"))
        assertNull(imageReferer(sspaiBody, "http://sspai.com/post/1"))
        assertNull(imageReferer(sspaiBody, "https://news.invalid/post/1"))
        assertNull(imageReferer(sspaiBody, "https://sspai.com/post/1?token=private"))
        assertNull(imageReferer(sspaiBody, "https://sspai.com/post/1#frag"))
        assertNull(imageReferer("https://cdnfile.sspai.com.evil.invalid/a.png", "https://sspai.com/post/1"))
        assertNull(imageReferer("http://cdnfile.sspai.com/a.png", "https://sspai.com/post/1"))
        assertNull(imageReferer(gcoresBody, "https://sspai.com/post/1"))
        assertEquals("https://cdn-static.sspai.com/favicon/sspai.ico",
            ReaderWeb.icon(null, "https://sspai.com/post/1"))
        assertEquals("https://cdn-static.sspai.com/favicon/sspai.ico",
            ReaderWeb.icon("https://sspai.com/favicon.ico", null))
    }

    @Test fun readYouSiteBodiesKeepRealPicturesAndSolidotSourceParagraphs() {
        val solidotLink = "https://www.solidot.org/story?sid=1"
        val page = """<div id="main"><div class="combined_log">关注我们 首页 登录</div>
            <div class="ct_tittle"><h2>标题</h2><img src="https://icon.solidot.org/images/topics/topicGreat%20Wall.png?123"></div>
            <div class="p_mainnew"><p>第一段正文，保留原段落。</p>
            <figure><img src="https://images.invalid/real.jpg" alt="真实配图"></figure>
            <img src="https://static.invalid/site%2Fbeian%2Ficon.png">
            <img src="https://icon.solidot.org/images%2Fbtn%2Fphp.gif">
            <p>第二段正文。</p></div>
            <div class="e_reply">回复</div>
            <div id="footer"><div class="btmnav">首页 至顶网</div>
            <p>京ICP备15039648号-15</p><img src="//icon.zhiding.cn/beian/icon.png">
            <img src="https://icon.solidot.org/images/btn/php.gif"></div></div>"""
        for (full in listOf(false, true)) {
            val article = readerContent(page, solidotLink, full)
            assertEquals(listOf("https://images.invalid/real.jpg"), article.images)
            assertEquals("第一段正文，保留原段落。 第二段正文。", article.summary)
            assertFalse(article.html.contains("首页") || article.html.contains("京ICP") ||
                article.html.contains("beian") || article.html.contains("topicGreat"))
        }
        val article = readerContent(page, solidotLink, true)
        val blocks = readerText(article.html, true)
        assertEquals(listOf("body", "figure", "body"), blocks.map { it.role })
        assertEquals("第一段正文，保留原段落。", blocks[0].runs.joinToString("") { it.text })
        assertEquals("第二段正文。", blocks[2].runs.joinToString("") { it.text })

        val structured = RssEntry("1", 7L, "摘要", solidotLink, 1, "", true, false,
            "<h2>摘要</h2><p>摘要内容。</p><h2>正文</h2><p>正文第一段。</p>")
        val translated = structured.copy(content =
            "<h2>摘要</h2><p>实际摘要</p><h2>中文译文</h2><p>实际译文</p><h2>原文</h2><p>未改动英文</p>")
        val complete = structured.copy(content = "<p>完整 RSS 正文，原段落保留。</p>")
        assertTrue(hasStructuredSource(structured.content.orEmpty()))
        assertTrue(hasStructuredSource(translated.content.orEmpty()))
        assertTrue(hasStructuredSource("<h2>摘要</h2><p>只有摘要块的正文。</p>"))
        assertTrue(hasStructuredSource("<p>摘要：上游摘要块</p><p>后面的正文段落。</p>"))
        assertFalse(hasStructuredSource("<p>摘要 / 正文</p>"))
        assertFalse(hasStructuredSource("<h2>正文</h2><p>只有正文。</p>"))
        assertFalse(needsArticleText(structured))
        assertFalse(needsArticleText(translated))
        assertFalse(needsArticleText(structured.copy(content = "<h2>摘要</h2><p>只有摘要块的正文。</p>")))
        assertFalse(needsArticleText(complete))
        assertTrue(needsArticleText(complete.copy(truncated = true)))
        assertFalse(improvesArticle(structured, readerContent(
            "<h2>摘要</h2><p>摘要内容。</p><h2>正文</h2><p>正文第一段。</p>" +
                "<p>补全的更长正文足够超过阈值以检查是否重复补全。</p>", solidotLink, true)))

        val gcoresLink = "https://www.gcores.com/articles/1"
        val gcoresPage = """<div><nav>菜单</nav><div class="story-show"><div class="public-DraftEditor-content">
            <p>第一段。</p><figure><img src="https://image.gcores.com/a.jpg?x-oss-process=image/resize,limit_1,m_lfit,w_700,h_2000/quality,q_90/watermark,image_d2F0ZXJtYXJrLnBuZw,g_se,x_10,y_10" alt="图一"></figure>
            <p>第二段。</p><figure><img src="https://image.gcores.com/b.jpg?x-oss-process=image/resize,limit_1,m_fill,w_626,h_292/quality,q_90" alt="图二"></figure>
            </div></div><footer>页脚</footer></div>"""
        val gcores = readerContent(gcoresPage, gcoresLink, true)
        assertEquals(2, gcores.images.size)
        assertTrue(gcores.images[0].startsWith("https://image.gcores.com/a.jpg?x-oss-process="))
        assertTrue(gcores.images[1].startsWith("https://image.gcores.com/b.jpg?x-oss-process="))
        assertEquals("第一段。 第二段。", gcores.summary)
        assertFalse(gcores.html.contains("菜单") || gcores.html.contains("页脚"))
        val feedEntry = RssEntry("g", 7L, "摘要图文", gcoresLink, 1, "", true, false,
            "<p>摘要导语。</p><figure data-media=\"image\" data-url=\"https://image.gcores.com/a.jpg\" data-label=\"\"></figure>" +
                "<figure data-media=\"image\" data-url=\"https://image.gcores.com/b.jpg\" data-label=\"\"></figure>")
        assertFalse(improvesArticle(feedEntry, readerContent(
            "<div class='story-show'><p>摘要导语。补全的正文更长，足够超过自动补全阈值。</p></div>", gcoresLink, true)))

        val sspaiLink = "https://sspai.com/post/1"
        val sspaiPage = """<html><body><header>菜单</header><article class="normal-article">
            <div class="article__header"><img src="https://cdnfile.sspai.com/avatar.png?imageMogr2/auto-orient/thumbnail/!72x72r/gravity/center/crop/72x72/ignore-error/1"></div>
            <div class="article__main__content"><p>导语。</p>
            <img src="https://cdnfile.sspai.com/1.png?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1">
            <p>正文。</p>
            <img src="https://cdnfile.sspai.com/2.png?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1"></div>
            </article><footer>页脚</footer></body></html>"""
        val sspai = readerContent(sspaiPage, sspaiLink, true)
        assertEquals(listOf(
            "https://cdnfile.sspai.com/1.png?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1",
            "https://cdnfile.sspai.com/2.png?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1"), sspai.images)
        assertEquals("导语。 正文。", sspai.summary)
        assertFalse(sspai.html.contains("菜单") || sspai.html.contains("页脚"))
    }
}
