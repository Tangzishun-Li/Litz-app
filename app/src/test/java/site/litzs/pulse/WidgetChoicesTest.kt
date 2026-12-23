package site.litzs.pulse

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.readerCardPlan
import site.litzs.pulse.widget.*
import org.junit.Assert.*
import org.junit.Test

class WidgetChoicesTest {
    @Test
    fun styleChoicesStayLocalAndOldCardsKeepTheirNames() {
        val saved = androidx.datastore.preferences.core.mutablePreferencesOf()
        val other = emptyPreferences()
        for(face in Face.entries) {
            assertEquals(face.title, PlateStyle.read(other).title(face))
            val custom = PlateStyle(false, "我的服务器", false)
            custom.save(saved)
            assertEquals(custom, PlateStyle.read(saved))
            assertEquals("", PlateStyle.read(saved).title(face))
            assertEquals("我的服务器", PlateStyle.read(saved).copy(showTitle=true).title(face))
            assertEquals(face.title, PlateStyle(caption="   ").title(face))
        }
    }

    @Test fun freshProfileAndLegacyCardAreIndependent() {
        val fresh=site.litzs.pulse.data.SettingsState(loaded=true,localOnly=true)
        assertEquals(listOf(Device.SEOUL),devicesOf(emptyPreferences(),fresh))
        assertEquals(listOf(Device.PC),devicesOf(preferencesOf(devicesKey to setOf("PC")),fresh))
    }

    @Test
    fun everyDeviceCombinationCanUseEachFace() {
        val all = Device.entries
        for (mask in 1 until (1 shl all.size)) {
            val chosen = all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            for (face in Face.entries) {
                val prefs = preferencesOf(devicesKey to chosen.map { it.name }.toSet(), faceKey to face.name)
                assertEquals(chosen, devicesOf(prefs))
                assertEquals(face, faceOf(prefs))
            }
        }
    }

    @Test
    fun unconfiguredAndObsoleteChoicesHaveUsableDefaults() {
        val obsolete = preferencesOf(devicesKey to setOf("retired"), faceKey to "retired")
        listOf(emptyPreferences(), obsolete).forEach {
            assertEquals(Device.entries, devicesOf(it))
            assertEquals(Face.ORBIT, faceOf(it))
        }
    }

    @Test
    fun readerCardKeepsCountAtMinimumAndDropsLinesForLargeText() {
        val compact = readerCardPlan(132, 72, 1f)
        assertTrue(compact.compact)
        assertEquals(13f, compact.titleSizeSp, 0f)
        assertEquals(1, compact.titleMaxLines)
        assertEquals(1, compact.bodyMaxLines)
        assertTrue(compact.showBody)

        val normal = readerCardPlan(320, 140, 1f)
        assertFalse(normal.compact)
        assertEquals(15f, normal.titleSizeSp, 0f)
        assertEquals(4, normal.bodyMaxLines)

        val large = readerCardPlan(132, 72, 1.7f)
        assertTrue(large.compact)
        assertEquals(0, large.bodyMaxLines)
        assertFalse(large.showBody)
    }

    @Test
    fun playbackAndRecordCardsPreservePrimaryContentInSmallSlots() {
        val compact = playbackCardLayout(185, 48, 1f)
        assertTrue(compact.compact)
        assertFalse(compact.showDisk)
        assertFalse(compact.showPrevious)
        assertFalse(compact.showSub)
        assertEquals(1, compact.titleMaxLines)
        assertEquals(14f, compact.titleSizeSp, 0f)

        val normal = playbackCardLayout(250, 52, 1f)
        assertFalse(normal.compact)
        assertTrue(normal.showPrevious)
        assertTrue(normal.showSub)
        assertFalse(normal.showDisk)

        val large = playbackCardLayout(340, 60, 1.7f)
        assertTrue(large.compact)
        assertFalse(large.showDisk)

        val lyricCompact = recordCardPlan(RecordStyle.LYRICS, 208, 102, 1.7f)
        assertFalse(lyricCompact.showSub)
        assertFalse(lyricCompact.showPrevious)
        assertEquals(1, lyricCompact.titleMaxLines)

        val lyricWide = recordCardPlan(RecordStyle.LYRICS, 340, 150, 1f)
        assertTrue(lyricWide.showSub)
        assertTrue(lyricWide.showPrevious)
        assertEquals(2, lyricWide.titleMaxLines)
        val lyricMedium = recordCardPlan(RecordStyle.LYRICS, 248, 110, 1f)
        assertTrue(lyricMedium.showSub)
        assertFalse(lyricMedium.showBadge)
        assertFalse(lyricMedium.showPrevious)

        val albumWide = recordCardPlan(RecordStyle.ALBUM, 340, 150, 1f)
        assertTrue(albumWide.showBadge)
        assertEquals(1, albumWide.titleMaxLines)
    }

    @Test
    fun readingCardKeepsCoreModeInMinimumAndDropsDecorationsForLargeText() {
        val narrow = readingCardPlan(132f, 72f, 1.7f)
        assertTrue(narrow.compact)
        assertFalse(narrow.showCover)
        assertFalse(narrow.showIntro)
        assertFalse(narrow.showNote)
        assertFalse(narrow.showDayLabels)

        val normal = readingCardPlan(320f, 140f, 1f)
        assertFalse(normal.compact)
        assertTrue(normal.showCover)
        assertTrue(normal.showIntro)
        assertTrue(normal.showNote)
        assertTrue(normal.showDayLabels)
    }

    @Test
    fun previewBoxUsesActualAspectWithinUsableClamp() {
        assertEquals(132f / 72f, WidgetPreviewBox(132f, 72f).aspectRatio, .001f)
        assertEquals(250f / 110f, WidgetPreviewBox(0f, 0f).aspectRatio, .001f)
        assertTrue(WidgetPreviewBox(1000f, 50f).aspectRatio <= 4.2f)
        assertTrue(WidgetPreviewBox(50f, 1000f).aspectRatio >= 1.15f)
    }

    @Test
    fun disabledInstalledModulesStayVisibleToManagement() {
        val active = setOf(Part.MUSIC, Part.READ_YOU)
        val health = widgetModuleHealth(
            active,
            mapOf(Part.AI to 1, Part.MUSIC to 2, Part.READER to 0, Part.RSS to 1),
        )
        assertEquals(
            listOf(
                WidgetModuleHealth(Part.AI, 1, false),
                WidgetModuleHealth(Part.RSS, 1, false),
                WidgetModuleHealth(Part.MUSIC, 2, true),
            ),
            health,
        )
    }
}
