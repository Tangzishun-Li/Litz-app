package site.litzs.pulse

import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class PlaylistImportTest {
    private val a = Track("a", "山风", "春日", "冬", "本机", 80, "song", "", "", 0, "", "content://f/001.mp3")
    private val b = a.copy(key = "b", artist = "冬日", document = "content://f/002.flac")

    @Test fun previewNeverOpensReferencesAndPreservesChoicesAndDuplicates() {
        val text = "\uFEFF#EXTM3U\r\n#EXTINF:80,春日 - 山风\r\n../001.mp3\n山风.mp3\n" +
            "https://demo.invalid/private/audio.mp3?secret=hidden\n001.mp3"
        val plan = PlaylistImport.preview(PlaylistImport.read(text.byteInputStream()), listOf(a,b))
        assertEquals(2, plan.matches)
        assertEquals(1, plan.ambiguous)
        assertEquals(1, plan.missing)
        assertEquals(listOf(a,b,a), plan.resolve(mapOf(1 to b)))
        assertEquals(listOf(a,a), plan.resolve(emptyMap()))
        assertFalse(plan.lines.any { "private" in it.title || "hidden" in it.title })
    }

    @Test fun encodedDocumentNamesAndLiteralPlusUseOnlyTheFilename() {
        val encoded = a.copy(document = "content://demo/document/primary%3Amusic%2f%E6%AD%8C+01.mp3")
        val doc = "#EXTINF:0,C:\\Users\\demo\\music\n../歌+01.mp3\n%E6%AD%8C%2B01.mp3\nbad%.mp3"
        val plan = PlaylistImport.preview(doc, listOf(encoded))
        assertEquals(listOf(encoded,encoded), plan.resolve(emptyMap()))
        assertEquals(1, plan.missing)
        assertFalse(plan.lines.any { "demo" in it.title || "Users" in it.title })
    }

    @Test fun repeatedAmbiguousEntriesShareOnlyCandidatesAndPreserveIndependentPicks() {
        val songs = List(1000) { i -> a.copy(key = "k" + i, document = "content://phone/" + i + "/001.mp3") }
        val text = "#EXTINF:80,春日 - 山风\n001.mp3\n".repeat(20_000)
        val plan = PlaylistImport.preview(text, songs)
        assertEquals(20_000, plan.ambiguous)
        assertSame(plan.lines.first().candidates, plan.lines.last().candidates)
        val picks = mapOf(0 to songs.last(), 19_999 to songs.first())
        assertEquals(listOf(songs.last(),songs.first()), plan.resolve(picks))
    }

    @Test fun hlsBinaryAndOversizedPlaylistsAreRejected() {
        listOf("#EXT-X-TARGETDURATION:10\nstream.ts", "\u0000", "#EXTM3U", "t\n".repeat(20001))
            .forEach { assertTrue(runCatching { PlaylistImport.preview(it, listOf(a)) }.isFailure) }
        assertTrue(runCatching { PlaylistImport.read(ByteArray(4194305).inputStream()) }.isFailure)
    }
}
