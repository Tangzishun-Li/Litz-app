package site.litzs.pulse.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BeeWidgetPublicationTest {
    @Test fun hideBetweenCardsReplacesAlreadySentViewsAndRejectsTheRemainingOnes() {
        val publication = BeeWidgetPublication()
        val old = publication.current
        val cards = MutableList(10) { 0 }
        publication.publish(old) { cards[7] = 7 } // The quick action also carries a category.
        assertEquals(7, cards[7])

        publication.invalidate(hidden = true, switched = false)
        publication.coverIfNeeded { cards.fill(0) }
        for (mode in cards.indices) publication.publish(old) { cards[mode] = mode }
        assertEquals(List(10) { 0 }, cards)
    }

    @Test fun switchAndImmediateEditRetainTheCoverEvenIfCallbacksArriveInReverse() {
        val publication = BeeWidgetPublication()
        val firstBook = publication.current
        val switched = publication.invalidate(hidden = false, switched = true)
        val edited = publication.invalidate(hidden = false, switched = false)
        val events = mutableListOf<String>()
        publication.coverIfNeeded { events += "covered" }
        publication.publish(edited) { events += "second book" }
        publication.coverIfNeeded { events += "late cover" }
        publication.publish(switched) { events += "older edit" }
        publication.publish(firstBook) { events += "first book" }
        assertSame(edited, publication.current)
        assertEquals(listOf("covered", "second book"), events)
    }

    @Test fun writerDoesNotWaitForAnInFlightSendButCoverFollowsIt() {
        val publication = BeeWidgetPublication()
        val old = publication.current
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val events = mutableListOf<String>()
        val sender = thread(isDaemon = true) {
            publication.publish(old) {
                started.countDown()
                if (resume.await(5, TimeUnit.SECONDS)) events += "sent"
            }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            publication.invalidate(hidden = true, switched = false)
        } finally {
            resume.countDown()
        }
        publication.coverIfNeeded { events += "covered" }
        sender.join(5_000)
        assertEquals(listOf("sent", "covered"), events)
    }

    @Test fun ordinarySaveAlsoInvalidatesOldWorkWithoutMaskingVisibleCards() {
        val publication = BeeWidgetPublication()
        val old = publication.current
        val saved = publication.invalidate(hidden = false, switched = false)
        val events = mutableListOf<String>()
        publication.coverIfNeeded { events += "covered" }
        publication.publish(saved) { events += "new" }
        publication.publish(old) { events += "stale" }
        assertEquals(listOf("new"), events)
    }
}
