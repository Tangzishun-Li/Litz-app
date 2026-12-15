// SPDX-License-Identifier: GPL-3.0-only
// Derived from PlayerQueueOrderPolicy.kt by the NeriPlayer contributors.
// https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/main/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerQueueOrderPolicy.kt
// Modified for Litz on 2026-12-15. Occurrences survive duplicate songs, edits and process death.
package site.litzs.pulse.data

internal fun resolvePlayerSequentialShuffleOrder(
    queueSize: Int,
    currentIndex: Int,
    shuffleRemaining: (MutableList<Int>) -> Unit = { it.shuffle() }
): List<Int> {
    if (queueSize <= 0) return emptyList()
    val resolvedCurrentIndex = currentIndex.takeIf { it in 0 until queueSize } ?: 0
    val remainingIndices = MutableList(queueSize) { it }
    remainingIndices.remove(resolvedCurrentIndex)
    shuffleRemaining(remainingIndices)
    return listOf(resolvedCurrentIndex) + remainingIndices
}

/** The canonical deck stays in playlist order, crucial for chapter positions. The service,
 * queue surface, and paused controls all read the same independent permutation of its IDs. */
internal object PlayerQueueOrder {
    fun restore(ids: List<Long>, index: Int, saved: List<Long>): List<Long> {
        if (saved.size == ids.size && saved.isNotEmpty()) {
            val remaining = ids.toHashSet()
            if (saved.all { remaining.remove(it) }) return saved
        }
        return resolvePlayerSequentialShuffleOrder(ids.size, index).map(ids::get)
    }

    fun indices(ids: List<Long>, shuffled: List<Long>): List<Int> {
        if (shuffled.isEmpty()) return ids.indices.toList()
        val lookup = HashMap<Long, Int>(ids.size)
        ids.forEachIndexed { index, id -> lookup[id] = index }
        return shuffled.map(lookup::getValue)
    }
}

internal fun Deck.prepared(to: QueueMode = mode): Deck {
    val order = if (to != QueueMode.RANDOM) emptyList()
        else PlayerQueueOrder.restore(ids, index, shuffled)
    return if (mode == to && order === shuffled) this else copy(mode = to, shuffled = order)
}

internal fun Deck.playbackIndices() = PlayerQueueOrder.indices(ids, shuffled)

internal fun Deck.moveVisible(from: Int, to: Int): Deck {
    if (shuffled.isEmpty()) return move(from, to)
    if (from !in shuffled.indices || to !in shuffled.indices || from == to) return this
    return copy(shuffled = shuffled.toMutableList().apply { add(to, removeAt(from)) })
}
