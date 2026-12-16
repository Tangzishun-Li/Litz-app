package site.litzs.pulse

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.*

class ArticleToolsTest {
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
}
