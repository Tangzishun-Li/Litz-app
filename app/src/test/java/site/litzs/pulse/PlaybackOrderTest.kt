// SPDX-License-Identifier: GPL-3.0-only
// First sequential shuffle case adapted on 2026-12-15 from the NeriPlayer contributors.
// https://github.com/cwuom/NeriPlayer/blob/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299/modules/playback/logic/src/test/java/moe/ouom/neriplayer/core/player/queue/policy/PlayerManagerShuffleQueueRemapTest.kt
package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class PlaybackOrderTest {
    private val a = Track("a", "风", "晨", "季节", "本机", 187, "song", "", "", 0, "")
    private val b = a.copy(key = "b", name = "雨")
    private val original = Deck(listOf(a, b, a, b, a), 2, 83_000)

    @Test fun sequentialShuffleKeepsTheExactOccurrenceFirst() {
        val indices = resolvePlayerSequentialShuffleOrder(5, 2) { it.reverse() }
        assertEquals(listOf(2, 4, 3, 1, 0), indices)
        assertEquals(listOf(0), resolvePlayerSequentialShuffleOrder(1, -1))
        assertEquals(emptyList<Int>(), resolvePlayerSequentialShuffleOrder(0, 2))
    }

    @Test fun savedOrderIsValidOnlyIfEveryOccurrenceAppearsExactlyOnce() {
        val ids = original.ids
        val shuffled = ids.reversed()
        assertEquals(shuffled, PlayerQueueOrder.restore(ids, 2, shuffled))
        for (partial in listOf(ids.drop(1), ids.dropLast(1) + ids.first(), ids.drop(1) + -1L)) {
            val fixed = PlayerQueueOrder.restore(ids, 2, partial)
            assertEquals(ids[2], fixed.first())
            assertEquals(ids.toSet(), fixed.toSet())
        }
    }

    @Test fun nextDragSubstituteDeleteUndoAndModeChangesAgreeWithTheMediaWindow() {
        val random = original.prepared(QueueMode.RANDOM)
        assertEquals(original.currentId, random.shuffled.first())
        val next = random.insert(listOf(a, b), true)!!
        assertEquals(next.ids[3], next.shuffled[1])
        assertEquals(next.ids[4], next.shuffled[2])
        assertEquals(3, PlaybackWindow(next).skip(2, 1))
        val moved = next.moveVisible(2, 1)
        assertEquals(4, PlaybackWindow(moved).skip(2, 1))
        assertEquals(original.currentId, moved.currentId)
        val changed = moved.substitute(b, 5000)
        assertNotEquals(original.currentId, changed.currentId)
        assertEquals(changed.currentId, changed.shuffled.first())
        assertEquals(changed.ids.toSet(), changed.shuffled.toSet())
        val reduced = moved.without(2)
        assertEquals(next.ids[4], reduced.currentId)
        val undo = moved.undoAgainst(reduced.copy(position = 9900))
        assertEquals(reduced.currentId, undo.currentId)
        assertEquals(9900L, undo.position)
        assertEquals(moved.shuffled, undo.shuffled)
        val sequential = undo.prepared(QueueMode.ORDERED)
        assertTrue(sequential.shuffled.isEmpty())
        assertEquals(next.ids, sequential.ids)
        assertEquals(4, sequential.index)
    }

    @Test fun twentyThousandDuplicatesHaveOneRoutePerSlotAndBoundedMediaItems() {
        val d = Deck(List(QueueIds.LIMIT) { a }, 10_000).prepared(QueueMode.RANDOM)
        val window = PlaybackWindow(d)
        var at = d.index
        for (id in d.shuffled) {
            assertEquals(id, d.ids[at])
            at = window.skip(at, 1)
        }
        assertEquals(d.index, at)
        assertEquals(PlaybackWindow.SIZE, window.around(at).size)
        assertEquals(d.ids, d.prepared(QueueMode.ALL).ids)
    }
}
