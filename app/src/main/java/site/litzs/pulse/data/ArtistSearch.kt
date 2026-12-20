package site.litzs.pulse.data

import android.content.Context

/** Artist lookup target. A stable source id wins when provided; otherwise the full credit is compared. */
internal data class ArtistRef(val name: String, val stableId: String? = null)

/** One page for a single source: exact credits and merely similar names stay separate.
 * `more` fetches the next page where the source supports continuation. */
internal data class ArtistTracksPage(
    val heading: String,
    val exact: List<Track> = emptyList(),
    val possible: List<Track> = emptyList(),
    val stableId: String? = null,
    val more: (suspend () -> ArtistTracksPage)? = null,
) {
    val size get() = exact.size + possible.size

    fun append(next: ArtistTracksPage) = ArtistTracksPage(
        heading,
        (exact + next.exact).distinctBy { it.source to it.key },
        (possible + next.possible).distinctBy { it.source to it.key },
        stableId ?: next.stableId,
        next.more,
    )
}

internal data class ArtistHit(
    val from: MusicTarget,
    val page: ArtistTracksPage? = null,
    val error: String = "",
)

/** Exact performer credit vs a merely similar name; song titles never decide an artist match. */
internal fun Track.artistExactCredit(artist: String): Boolean {
    val target = artist.musicKey()
    if (target.isEmpty() || !song) return false
    return this.artist.musicKey() == target ||
        CreditRules.artists(this.artist).any { it.musicKey() == target }
}

internal fun Track.artistPossibleCredit(artist: String): Boolean {
    val target = artist.musicKey()
    if (target.isEmpty() || !song || artistExactCredit(artist)) return false
    if (this.artist.musicKey().contains(target)) return true
    return CreditRules.artists(this.artist).any { it.musicKey().contains(target) }
}

/** The same three sources as the home "全部" search: phone, connected NAS, and paired NetEase. */
internal object ArtistTracks {
    fun targets(c: Context, pairing: Pairing?): List<MusicTarget> = SearchSessions.targets(
        MusicOrigin.ALL,
        runCatching { NasAccess.read(c) != null }.getOrDefault(false),
        pairing != null,
        "netease",
    )

    suspend fun collect(
        targets: List<MusicTarget>,
        artist: String,
        timeout: Long = 12_000,
        lookup: suspend (MusicTarget, String) -> ArtistTracksPage,
        show: (ArtistHit) -> Unit,
    ) {
        val query = artist.trim()
        require(query.isNotEmpty() && query.length <= 200)
        SearchSessions.fanout(
            targets, query, timeout,
            lookup = { source, name -> lookup(source, name) },
            show = { source, page, error -> show(ArtistHit(source, page, error)) },
        )
    }
}
