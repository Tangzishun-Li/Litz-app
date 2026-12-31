package site.litzs.pulse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import site.litzs.pulse.data.BookMix
import site.litzs.pulse.data.Deck
import site.litzs.pulse.data.FloatingLyricsOptions
import site.litzs.pulse.data.FloatingLyricsPrefs
import site.litzs.pulse.data.Track
import site.litzs.pulse.data.floatingPlayback

class FloatingLyricsPolicyTest {
    private val song = Track("entry", "Sample", "", "", "phone", 60, "song", "", "", 0L, "")

    @Test fun missingOrMalformedPreferencesNeverEnableTheOverlay() {
        val defaults = FloatingLyricsOptions()
        assertFalse(defaults.enabled)
        assertEquals(defaults, FloatingLyricsPrefs.decode(emptyMap<String, Any>()))
        assertEquals(defaults, FloatingLyricsPrefs.decode(mapOf(
            "enabled" to "true", "locked" to 1, "font" to 40L, "translation" to "yes",
            "x" to Float.NaN, "y" to Float.POSITIVE_INFINITY,
        )))
    }

    @Test fun keepAppearanceAndPositionInsideTheAdjustableRange() {
        val saved = FloatingLyricsPrefs.decode(mapOf(
            "enabled" to true, "font" to 60, "width" to 10, "opacity" to -1, "locked" to true,
            "darkText" to true, "translation" to true, "x" to 2f, "y" to -.2f,
        ))
        assertEquals(FloatingLyricsOptions(
            enabled = true, fontSp = 28, widthPercent = 35, opacity = 45, locked = true,
            darkText = true, translation = true, xFraction = 1f, yFraction = 0f,
        ), saved)
        assertEquals(saved.copy(fontSp = 11, widthPercent = 95, opacity = 100),
            saved.copy(fontSp = 5, widthPercent = 110, opacity = 160).bounded())
    }

    @Test fun onlyAnActiveMusicOccurrenceCanSupplyText() {
        val active = Deck(listOf(song, song), playing = true)
        val first = requireNotNull(active.floatingPlayback())
        assertEquals(song, first.track)
        assertEquals(first, active.copy(position = 3100L).floatingPlayback())
        assertNotEquals(first.id, requireNotNull(active.at(1).floatingPlayback()).id)
        assertNull(Deck(playing = true).floatingPlayback())
        assertNull(active.copy(playing = false).floatingPlayback())
        assertNull(active.copy(loading = true).floatingPlayback())
        assertNull(active.copy(ended = true).floatingPlayback())
        assertNull(active.copy(dismissed = true).floatingPlayback())
        assertNull(active.copy(bookMix = BookMix("book", 1L)).floatingPlayback())
        assertNull(Deck(listOf(song.copy(kind = "chapter")), playing = true).floatingPlayback())
    }
}
