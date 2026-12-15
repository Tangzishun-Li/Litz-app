package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class MusicCatalogTest {
    private val c get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun song(n: Int) = Track(n.toString().padStart(24, '9'), "海岸 $n", "青色乐队", "夜的海岸", "本机",
        211, "song", "", "", 0, "", "content://demo.invalid/music/$n")

    @Test fun collectingAlbumAndArtistDoesNotLikeOrRemoveASong(): Unit = runBlocking {
        val a = song(1)
        val b = song(2)
        val other = song(3).copy(artist = "红色乐队")
        val tags = SongTags("爵士", "夜航", "folder-1")
        ListeningLibrary.registerIndexed(c, listOf(a,b,other), emptyMap(), mapOf(a.key to tags,b.key to tags))
        try {
            ListeningLibrary.bookmark(c, a, LibraryFacet.ALBUM, true)
            ListeningLibrary.bookmark(c, a, LibraryFacet.ARTIST, true)
            val bookmark = ListeningLibrary.bookmarks(c).first { it.id == a.collectionKey(LibraryFacet.ALBUM) }
            assertEquals(listOf(a,b), ListeningLibrary.group(c,bookmark.id))
            assertFalse(ListeningLibrary.lookup(c,a.key)!!.liked)
            ListeningLibrary.pinBookmark(c, bookmark)
            assertTrue(ListeningLibrary.home(c).saved.any { it.id == bookmark.id && it.pinned })
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            assertTrue(ListeningLibrary.bookmarks(c).any {it.id==a.collectionKey(LibraryFacet.ARTIST)})
            assertEquals(a, ListeningLibrary.lookup(c,a.key)!!.track)
            assertEquals(tags,ListeningLibrary.catalog(c).single {it.track.key==a.key}.tags)
        } finally {
            ListeningLibrary.bookmark(c,a,LibraryFacet.ALBUM,false)
            ListeningLibrary.bookmark(c,a,LibraryFacet.ARTIST,false)
        }
    }

    @Test fun chineseIndexScopesAndIdenticalFolderNamesAreIndependent() {
        val all = listOf(
            CatalogSong(song(1),false,SongTags("爵士","现场","one")),
            CatalogSong(song(2),false,SongTags("爵士","现场","two")),
            CatalogSong(song(3).copy(document="litz-nas:sample",name="Amber"),true,SongTags()),
            CatalogSong(song(4).copy(document="",source="mix",name="Day"),false,SongTags())
        )
        fun build(f:LibraryFacet,s:MusicOrigin=MusicOrigin.ALL,q:String="")=LibraryIndex.build(all,f,s,q)
        assertEquals(2,build(LibraryFacet.FOLDER,q="现场").groups.size)
        assertEquals(2,build(LibraryFacet.GENRE,q="爵士").groups.single().songs.size)
        assertEquals(3,build(LibraryFacet.TRACK,MusicOrigin.PHONE).tracks.size)
        assertEquals("Amber",build(LibraryFacet.TRACK,MusicOrigin.NAS).tracks.single().name)
        assertEquals("Day",build(LibraryFacet.TRACK,MusicOrigin.ONLINE).tracks.single().name)
        val result = build(LibraryFacet.TRACK)
        assertEquals(setOf("A","D","H"),result.letters.keys)
        assertTrue(result.tracks[result.letters.getValue("H")].name.startsWith("海"))
    }

    @Test fun shelfPreferencesSurviveAndNeverDropNewSections() {
        val saved = ShelfPlan.read(c)
        try {
            val plan = ShelfPlan().move(ShelfSection.ALBUMS,-1).show(ShelfSection.ARTISTS,false)
            plan.save(c)
            assertEquals(plan,ShelfPlan.read(c))
            MusicRoutes.prefs(c).edit().putString("shelf","ADDED,ADDED,unknown").apply()
            assertEquals(ShelfSection.ADDED,ShelfPlan.read(c).order.first())
            assertEquals(ShelfSection.entries.size,ShelfPlan.read(c).order.size)
        } finally { saved.save(c) }
    }
}
