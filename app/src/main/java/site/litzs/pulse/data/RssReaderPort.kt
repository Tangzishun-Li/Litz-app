package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

/** Versioned integration boundary for an optional reader module. No reader is loaded by default.
 * Stable IDs are scoped to a user-selected account. Credentials are owned by the implementation.
 */
internal interface RssReaderPort {
    val api: Int get() = 1
    val extension: ArticleTools? get() = null
    fun observe(account: String): Flow<RssSnapshot>
    suspend fun entries(account: String, query: RssQuery): RssBatch
    suspend fun update(account: String, changes: List<RssMutation>): Set<String>
    suspend fun sync(account: String, since: String?): String?
    fun stop()
}

internal data class RssSnapshot(val categories: List<FeedCategory>, val feeds: List<Feed>, val fetchedAt: Long)
internal data class RssQuery(
    val category: Long?=null, val feed: Long?=null, val unreadOnly: Boolean=false, val starredOnly: Boolean=false,
    val search: String="", val cursor: String?=null, val limit: Int=50
) {
    init { require(limit in 1..200) }
}
internal data class RssEntry(
    val id:String, val feed:Long, val title:String, val link:String, val published:Long,
    val summary:String, val unread:Boolean, val starred:Boolean, val content:String?=null, val thumbnail:String?=null
)
internal data class RssBatch(val items:List<RssEntry>,val next:String?)
internal data class RssMutation(val entryId:String,val read:Boolean?=null,val starred:Boolean?=null){
    init { require(entryId.isNotBlank() && (read!=null||starred!=null)) }
}

internal object RssIntegration {
    @Volatile private var reader: RssReaderPort?=null
    fun installed(ctx: Context):RssReaderPort?=reader?.takeIf{Part.RSS.enabled(ctx)}
    fun current(ctx:Context):RssSnapshot? {
        if(!Part.RSS.enabled(ctx))return null
        val saved=PulseService.cachedFeeds(ctx)?:return null
        return RssSnapshot(saved.categories,saved.feeds,Highlights.get(ctx,Part.RSS).at)
    }
    @Synchronized fun install(ctx:Context,implementation:RssReaderPort){
        require(implementation.api==1 && Part.RSS.enabled(ctx))
        if(reader!==implementation){reader?.stop();reader=implementation}
    }
    suspend fun process(ctx: Context, preferences: ArticlePolicy, request: ArticleRequest): ArticleOutput {
        val bound = checkNotNull(installed(ctx)) { "尚未接入文章阅读模块" }
        val api = checkNotNull(bound.extension) { "当前阅读模块不支持这项操作" }
        val result = preferences.execute(request, api)
        check(installed(ctx) === bound && bound.extension === api) { "阅读模块已切换" }
        return result
    }
    @Synchronized fun stop(){reader?.stop();reader=null}
}
