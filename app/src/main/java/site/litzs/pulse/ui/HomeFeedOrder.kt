package site.litzs.pulse.ui

internal val HomeUpdate.daily: Boolean
    get() = kind == HomeUpdateKind.Radar || kind == HomeUpdateKind.Digest

/** Keep a place for each platform before giving any one of them a second turn. */
internal fun followOrder(items: List<HomeUpdate>): List<HomeUpdate> {
    val channels = items.filterNot { it.daily }.groupBy { it.kind }.values
    return buildList {
        repeat(channels.maxOfOrNull { it.size } ?: 0) { index ->
            addAll(channels.mapNotNull { it.getOrNull(index) }.sortedByDescending { it.published })
        }
    }
}
