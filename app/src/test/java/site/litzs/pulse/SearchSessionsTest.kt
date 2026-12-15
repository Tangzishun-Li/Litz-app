package site.litzs.pulse

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class SearchSessionsTest {
    @Test fun onlyExplicitScopesAndIndependentFailures(): Unit = runBlocking {
        val phone = MusicTarget(MusicScope.PHONE)
        assertEquals(listOf(phone), SearchSessions.targets(MusicOrigin.ALL, false, false, "mix"))
        val results = mutableListOf<SearchHit>()
        SearchSessions.collect(SearchSessions.targets(MusicOrigin.ALL, true, true, "mix"), "song", 450, { q ->
            when(q.scope) {
                MusicScope.PHONE -> MusicPage("local", emptyList())
                MusicScope.NAS -> { delay(3000); error("timeout not applied") }
                MusicScope.ONLINE -> MusicPage("remote", emptyList())
            }
        }) { results.add(it) }
        assertEquals(listOf("local","remote",null), results.map { it.page?.heading })
        assertEquals("响应超时", results.last().error)
    }

    @Test fun cancelledRequestCannotReplaceNewResults(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        var delivered = false
        val old = launch {
            SearchSessions.collect(listOf(MusicTarget(MusicScope.NAS)), "old", lookup = {
                started.complete(Unit)
                withContext(NonCancellable) { delay(40) }
                MusicPage("old", emptyList())
            }) { delivered = true }
        }
        started.await()
        old.cancelAndJoin()
        assertFalse(delivered)
    }

    @Test fun separateRecordingsRemainSelectable() {
        val base = Track("a","春天","合唱团","一","手机",150,"song","","",0,"")
        val live = base.copy(key="b", source="nas", name="春天（Live）", duration=151)
        val other = base.copy(key="c", artist="其他人")
        val editions = SearchSessions.versions(listOf(base,live,base,other))
        assertEquals(listOf(base,live), editions.first().items)
        assertEquals(listOf(other), editions.last().items)
    }
}
