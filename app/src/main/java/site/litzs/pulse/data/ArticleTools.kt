package site.litzs.pulse.data

import java.security.MessageDigest

/** Reserved contract for article reading. Nothing registers an implementation at startup.
 * IDs are opaque and scoped to the binding; a local database key must never double as an API token.
 */
internal data class ArticleRef(val account: String, val feed: Long, val nativeId: String) {
    init {
        require(account.length in 1..96 && account.isNotBlank() && account.none(Char::isISOControl))
        require(feed > 0 && nativeId.length in 1..1024 && nativeId.isNotBlank())
    }
    override fun toString() = "ArticleRef(private)"
}

internal enum class ArticleAction { FETCH_BODY, TRANSLATE, SUMMARIZE }
internal enum class ArticleRoute { SERVER, PHONE_API, OFFLINE }
internal enum class ArticleCard { COUNTS, HEADLINES, COVER, SAVED, SUMMARY }

internal data class ArticleSupport(
    val account: String,
    val routes: Map<ArticleAction, Set<ArticleRoute>> = emptyMap(),
    val cards: Set<ArticleCard> = setOf(ArticleCard.COUNTS),
    val offline: Boolean = false,
    val syncRead: Boolean = false,
    val syncStars: Boolean = false,
)

internal class ArticleRequest(
    val ref: ArticleRef,
    val action: ArticleAction,
    val route: ArticleRoute,
    val language: String = "zh-CN",
    val text: String = "",
    val sourceRevision: String,
    val engineRevision: String,
) {
    init {
        require(language.matches(Regex("[a-zA-Z]{2,8}(-[a-zA-Z0-9]{1,8})*")) && language.length <= 40)
        require(text.length <= 64_000 && if (action == ArticleAction.FETCH_BODY) text.isEmpty() else text.isNotBlank())
        require(sourceRevision.length in 1..128 && engineRevision.length in 1..128)
    }
    // Scope cache hits to the article version, language, preset and execution site. Storage is optional.
    fun cacheKey(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (s in listOf(ref.account,ref.feed.toString(),ref.nativeId,action.name,route.name,
                sourceRevision,engineRevision,language,text)) {
            val b = s.toByteArray()
            digest.update((b.size.toString() + ":").toByteArray())
            digest.update(b)
        }
        return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') }
    }
}

internal class ArticleOutput(val key: String, val plainText: String, val generatedAt: Long) {
    init { require(plainText.length in 1..200_000 && generatedAt >= 0) }
}

internal interface ArticleTools {
    fun support(): ArticleSupport
    suspend fun perform(request: ArticleRequest): ArticleOutput
}

/** The host and the reader must both permit this action, for this feed and this route.
 * An offline operation never falls back to a remote API. */
internal class ArticlePolicy(
    private val account: String,
    private val allowed: Map<Long, Map<ArticleAction, Set<ArticleRoute>>> = emptyMap()
) {
    fun allows(item: ArticleRequest, caps: ArticleSupport): Boolean =
        account == item.ref.account && account == caps.account &&
        (item.route != ArticleRoute.OFFLINE || caps.offline) &&
        item.route in allowed[item.ref.feed]?.get(item.action).orEmpty() &&
        item.route in caps.routes[item.action].orEmpty()

    suspend fun execute(item: ArticleRequest, tools: ArticleTools): ArticleOutput {
        check(allows(item, tools.support())) { "未授权此订阅或处理方式" }
        val result = tools.perform(item)
        check(allows(item, tools.support()) && result.key == item.cacheKey()) { "文章或处理配置已变更" }
        return result
    }
}

/** Desktop surfaces consume cached data only. No article HTML, link or credential crosses
 * this projection. A locked or otherwise private view falls back to counts on-device. */
internal class ArticleSnapshot(val account: String, val rows: List<RssEntry>, val fetchedAt: Long)
internal data class ArticleGlance(val count: Int, val titles: List<String>, val at: Long) {
    override fun toString() = "ArticleGlance(count=" + count + ")"
    companion object {
        fun cached(binding: String, caps: ArticleSupport, card: ArticleCard, allowText: Boolean,
            snapshot: ArticleSnapshot, feed: Long? = null): ArticleGlance {
            if (binding != caps.account || snapshot.account != binding || card !in caps.cards) return ArticleGlance(0,emptyList(),0)
            val rows = snapshot.rows.filter { (feed == null || it.feed == feed) &&
                (if (card == ArticleCard.SAVED) it.starred else it.unread) }.distinctBy { it.id }
            val titles = if (card == ArticleCard.COUNTS || !allowText) emptyList() else rows.take(5).map {
                it.title.filterNot(Char::isISOControl).trim().take(100)
            }
            return ArticleGlance(rows.size, titles, snapshot.fetchedAt)
        }
    }
}
