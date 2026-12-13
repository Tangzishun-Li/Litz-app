package site.litzs.pulse.reader

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/** Legado's reading feeds live locally. They never modify the separate FreshRSS account. */
internal object ReadingFeeds {
    suspend fun fetch(c: Context, row: RuleItem): List<ShelfHit> = withContext(Dispatchers.IO) {
        require(row.kind=="rss" && row.enabled)
        val url=RuleLinks.parse(row.raw.field("sourceUrl")).url
        val source=ReadingSource(JSONObject().put("bookSourceName",row.name).put("bookSourceUrl",url))
        parse(row,BookNet.document(c,source,url))
    }

    fun parse(row: RuleItem, page: DocumentPage): List<ShelfHit> {
        val rules=row.raw
        if (rules.field("ruleArticles").isNotBlank()) {
            val search=JSONObject().put("bookList",rules.field("ruleArticles")).put("name",rules.field("ruleTitle"))
                .put("bookUrl",rules.field("ruleLink")).put("intro",rules.field("ruleDescription"))
                .put("author",rules.field("rulePubDate"))
            val site=ReadingSource(JSONObject().put("bookSourceName",row.name).put("bookSourceUrl",page.url)
                .put("ruleSearch",search))
            return WebRules.searchResults(page,site).filter { BookNet.mayUse(site,it.url) }
        }
        return Jsoup.parse(page.text,page.url,Parser.xmlParser()).select("item,entry").take(250).mapNotNull { e ->
            val link=e.selectFirst("link[rel=alternate],link:not([rel])") ?: return@mapNotNull null
            val href=absolute(page.url,link.attr("href").ifBlank { link.text() })
            val title=e.selectFirst("title")?.text()?.trim().orEmpty()
            if (title.isBlank() || !(href.startsWith("https://") || href.startsWith("http://"))) return@mapNotNull null
            ShelfHit(title.take(170),e.selectFirst("pubDate,published,updated")?.text().orEmpty().take(60),
                href,Jsoup.parse(e.selectFirst("description,summary")?.text().orEmpty()).text().take(280))
        }
    }
}
