package site.litzs.pulse

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class ArticleToolsTest {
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
}
