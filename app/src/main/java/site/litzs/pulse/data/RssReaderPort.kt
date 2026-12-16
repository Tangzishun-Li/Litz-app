package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.flow.Flow
import site.litzs.pulse.widget.SourceSchedule
import site.litzs.pulse.rss.ReaderSchedule

/** Versioned integration boundary for an optional reader module. No reader is loaded by default.
 * Stable IDs are scoped to a user-selected account. Credentials are owned by the implementation.
 */
internal fun interface RssEntrySource {
    suspend fun entries(account: String, query: RssQuery): RssBatch
}

internal interface RssReaderPort : RssEntrySource {
    val api: Int get() = 1
    val extension: ArticleTools? get() = null
    fun observe(account: String): Flow<RssSnapshot>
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
    val summary:String, val unread:Boolean, val starred:Boolean, val content:String?=null, val thumbnail:String?=null,
    val truncated: Boolean = false,
    val author: String = "",
    val sourceIcon: String? = null,
) {
    override fun toString() = "RssEntry(private)"
}
internal data class RssBatch(val items:List<RssEntry>,val next:String?)
internal data class RssMutation(val entryId:String,val read:Boolean?=null,val starred:Boolean?=null){
    init { require(entryId.isNotBlank() && (read!=null||starred!=null)) }
}

internal object RssIntegration {
    @Volatile private var reader: RssReaderPort?=null
    fun installed(ctx: Context):RssReaderPort?=reader?.takeIf{Part.READ_YOU.enabled(ctx)}
    fun current(ctx:Context):RssSnapshot? {
        if(!Part.RSS.enabled(ctx))return null
        val saved=PulseService.cachedFeeds(ctx)?:return null
        return RssSnapshot(saved.categories,saved.feeds,saved.syncedAt)
    }
    fun install(ctx:Context,implementation:RssReaderPort){
        val previous = synchronized(RssRequests) {
            require(implementation.api==1 && Part.READ_YOU.enabled(ctx))
            ReaderSchedule.interrupt()
            synchronized(this) {
                if (reader === implementation) return
                reader.also { reader = implementation }
            }
        }
        previous?.stop()
    }
    fun uninstall(implementation: RssReaderPort) {
        synchronized(this) { if (reader === implementation) reader = null }
        implementation.stop()
    }
    suspend fun process(ctx: Context, preferences: ArticlePolicy, request: ArticleRequest): ArticleOutput {
        val bound = checkNotNull(installed(ctx)) { "尚未接入文章阅读模块" }
        val api = checkNotNull(bound.extension) { "当前阅读模块不支持这项操作" }
        val result = preferences.execute(request, api)
        check(installed(ctx) === bound && bound.extension === api) { "阅读模块已切换" }
        return result
    }
    fun accountChanged(ctx: Context) {
        RssRequests.stop()
        ReaderSchedule.gatewayChanged(ctx)
        dismissChannel(ctx, SourceSchedule.CHANNEL)
        ctx.getSharedPreferences("refresh", 0).edit().putBoolean("rss_grab", false).apply()
        // Only the last server response is ephemeral. Per-account rules remain intact.
        ctx.getSharedPreferences("highlights", 0).edit().remove("feed_state").remove("reader_gateway").apply()
        Highlights.put(ctx, Part.RSS, Glimpse(note = "账号已变化，请重新读取订阅"))
    }

    fun stop() {
        RssRequests.stop()
        stopReading()
    }

    fun stopReading() {
        RssRequests.reading.stop()
        ReaderSchedule.interrupt()
        val previous = synchronized(this) { reader.also { reader = null } }
        previous?.stop()
    }
}
