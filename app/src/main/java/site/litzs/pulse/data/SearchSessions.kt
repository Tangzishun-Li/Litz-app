package site.litzs.pulse.data

import kotlinx.coroutines.*

internal data class MusicTarget(val scope: MusicScope, val provider: String = "mix") {
    val title get() = if (scope == MusicScope.ONLINE) Track.origins[provider] ?: "在线" else scope.label
}
internal data class SearchHit(val from: MusicTarget, val page: MusicPage? = null, val error: String = "")
internal data class SongEdition(val id: String, val items: List<Track>)

internal object SearchSessions {
    private val suffix = Regex("""\s*(?:\(|\[|【| - )\s*(?:live\b|remix\b|现场|录音室|演唱会|伴奏|不插电|重制)[^)\]】]*(?:\)|\]|】)?\s*$""")
    fun versions(tracks: List<Track>): List<SongEdition> {
        val map = linkedMapOf<String, MutableList<Track>>()
        val unique = hashSetOf<Pair<String, String>>()
        for (t in tracks) {
            if (!t.song || !unique.add(t.source to t.key)) continue
            val title = t.name.musicKey().replace(suffix, "").trim().ifEmpty { t.name.musicKey() }
            val id = title + "\n" + t.artist.musicKey()
            map.getOrPut(id) { mutableListOf() }.add(t)
        }
        return map.map { SongEdition(it.key, it.value) }
    }

    fun targets(scope: MusicOrigin, nas: Boolean, online: Boolean, provider: String): List<MusicTarget> = buildList {
        if (scope == MusicOrigin.ALL || scope == MusicOrigin.PHONE) add(MusicTarget(MusicScope.PHONE))
        if (nas && (scope == MusicOrigin.ALL || scope == MusicOrigin.NAS)) add(MusicTarget(MusicScope.NAS))
        // One-tap "all" is deliberately limited to NetEase's own source, never the aggregate mix.
        val onlineSource = if (scope == MusicOrigin.ALL) "netease" else provider
        if (online && (scope == MusicOrigin.ALL || scope == MusicOrigin.ONLINE) && onlineSource in Track.origins)
            add(MusicTarget(MusicScope.ONLINE, onlineSource))
    }

    /** Results are published independently on the caller's dispatcher. Cancelling an old search
     * invalidates every delivery, even if its HTTP client couldn't interrupt an in-flight read. */
    suspend fun collect(
        targets: List<MusicTarget>, term: String, timeout: Long = 12_000,
        lookup: suspend (SongQuery) -> MusicPage, show: (SearchHit) -> Unit
    ) = supervisorScope {
        val query = term.trim()
        require(query.length <= 72 && (query.isNotBlank() || targets.all { it.scope == MusicScope.PHONE }))
        suspend fun request(source: MusicTarget) {
            val job = async(Dispatchers.IO) { lookup(SongQuery(query, source.scope, provider = source.provider)) }
            val result = try {
                val page = withTimeoutOrNull(timeout) { job.await() }
                if (page != null) SearchHit(source, page)
                else {
                    job.cancel()
                    SearchHit(source, error = "响应超时")
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                SearchHit(source, error = "查询中断")
            } catch (e: Exception) {
                SearchHit(source, error = if (e is NasError) e.hint else "暂时不可用")
            }
            currentCoroutineContext().ensureActive()
            show(result)
        }
        val sources = targets.distinct()
        sources.firstOrNull { it.scope == MusicScope.PHONE }?.let { request(it) }
        sources.filterNot { it.scope == MusicScope.PHONE }.forEach { launch { request(it) } }
    }
}

/** Source shown beside a cross-library search result, never inferred from its title. */
internal fun Track.searchSourceLabel(): String = when {
    onNas -> "飞牛"
    phoneAudio -> "手机"
    provider.isNotBlank() -> provider
    source.isNotBlank() -> source
    else -> "本机"
}

/** Full credit plus origin bucket; multi-artist credits stay whole and names from different sources stay separate. */
internal fun Track.artistOriginKey(): String = when {
    onNas -> "飞牛"
    source == "netease" -> "网易云"
    phoneAudio -> "手机"
    source.isNotBlank() -> provider
    else -> "本机"
}
