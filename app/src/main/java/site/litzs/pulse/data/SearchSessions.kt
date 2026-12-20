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
    ) {
        val query = term.trim()
        require(query.length <= 72 && (query.isNotBlank() || targets.all { it.scope == MusicScope.PHONE }))
        fanout(targets, query, timeout,
            lookup = { source, name -> lookup(SongQuery(name, source.scope, provider = source.provider)) },
            show = { source, page, error -> show(SearchHit(source, page, error)) },
        )
    }

    /** Phone is delivered before remote targets launch; each remote result, failure or timeout
     * is published independently. Shared by song search and artist track search. */
    internal suspend fun <T> fanout(
        targets: List<MusicTarget>, term: String, timeout: Long = 12_000,
        lookup: suspend (MusicTarget, String) -> T,
        show: (MusicTarget, T?, String) -> Unit,
    ) = supervisorScope {
        val query = term.trim()
        suspend fun request(source: MusicTarget) {
            val job = async(Dispatchers.IO) { lookup(source, query) }
            val result: Pair<T?, String> = try {
                val page = withTimeoutOrNull(timeout) { job.await() }
                if (page != null) page to ""
                else {
                    job.cancel()
                    null to "响应超时"
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                null to "查询中断"
            } catch (e: Exception) {
                null to if (e is NasError) e.hint else "暂时不可用"
            }
            currentCoroutineContext().ensureActive()
            show(source, result.first, result.second)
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
