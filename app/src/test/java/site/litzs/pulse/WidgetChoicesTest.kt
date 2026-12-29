package site.litzs.pulse

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import site.litzs.pulse.data.Deck
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.Track
import site.litzs.pulse.rss.ReaderCardLine
import site.litzs.pulse.rss.readerRowMeta
import site.litzs.pulse.rss.readerCardPlan
import site.litzs.pulse.rss.readerCardExcerpt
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
    fun articleCardReservesRoomForBodyAndWrapsHeadlinesWithoutShrinkingText() {
        for (compact in listOf(readerCardPlan(110, 60, 1f), readerCardPlan(132, 72, 1f))) {
            assertTrue(compact.compact)
            assertEquals(16f, compact.titleSizeSp, 0f)
            assertEquals(14f, compact.bodySizeSp, 0f)
            assertEquals(1, compact.titleMaxLines)
            assertEquals(1, compact.bodyMaxLines)
            assertEquals(1, compact.visibleRows)
            assertFalse(compact.showMeta)
            assertFalse(compact.showCount)
        }
        val normal = readerCardPlan(320, 140, 1f)
        assertFalse(normal.compact)
        assertEquals(18f, normal.titleSizeSp, 0f)
        assertEquals(15f, normal.bodySizeSp, 0f)
        assertEquals(2, normal.titleMaxLines)
        assertEquals(2, normal.bodyMaxLines)
        assertEquals(3, normal.excerptLines("灯塔重新点亮"))
        assertEquals(2, normal.excerptLines("一座百年灯塔在潮水退去的清晨重新点亮"))
        assertEquals(1, normal.visibleRows)
        assertTrue(normal.showMeta)
        assertTrue(normal.showCount)

        val large = readerCardPlan(132, 72, 1.7f)
        assertTrue(large.compact)
        assertEquals(1, large.titleMaxLines)
        assertEquals(0, large.bodyMaxLines)
        assertEquals(16f, large.titleSizeSp, 0f)
        assertFalse(large.showMeta)

        val tallNarrow = readerCardPlan(132, 140, 1f)
        assertTrue(tallNarrow.compact)
        assertEquals(3, tallNarrow.titleMaxLines)
        assertEquals(2, tallNarrow.bodyMaxLines)
        assertTrue(tallNarrow.showMeta)

        val largeCard = readerCardPlan(365, 180, 1f, hasMeta = true)
        assertFalse(largeCard.compact)
        assertEquals(3, largeCard.titleMaxLines)
        assertEquals(2, largeCard.bodyMaxLines)
        assertTrue(largeCard.showMeta)
        val mixed = readerCardPlan(320, 280, 1f)
        assertEquals(2, mixed.visibleRows)
        val lead = mixed.forLine(ReaderCardLine("第一篇没有摘要", "海岸周刊"))
        val second = mixed.forLine(ReaderCardLine("第二篇", "海岸周刊", excerpt = "有正文"))
        assertEquals(2, lead.visibleRows)
        assertEquals(2, second.visibleRows)
        assertEquals(3, lead.titleMaxLines)
        assertEquals(0, lead.bodyMaxLines)
        assertEquals(2, second.titleMaxLines)
        assertEquals(3, second.excerptLines("第二篇"))

        val normalLargeFont = readerCardPlan(320, 140, 1.7f, hasMeta = true)
        assertFalse(normalLargeFont.compact)
        assertEquals(1, normalLargeFont.titleMaxLines)
        assertEquals(1, normalLargeFont.bodyMaxLines)
        assertTrue(normalLargeFont.showMeta)
        assertFalse(normalLargeFont.showCount)
        assertEquals(normal.titleSizeSp, normalLargeFont.titleSizeSp, 0f)

        val titleOnly = readerCardPlan(320, 140, 1f, hasExcerpt = false)
        assertEquals(3, titleOnly.titleMaxLines)
        assertEquals(0, titleOnly.bodyMaxLines)
        val narrow = readerCardPlan(240, 110, 1f, hasMeta = true)
        assertTrue(narrow.showMeta)
        assertEquals(2, narrow.titleMaxLines)
        assertEquals(1, narrow.bodyMaxLines)
        assertTrue(readerCardPlan(230, 110, 1f, hasMeta = true).showMeta)
        assertFalse(readerCardPlan(320, 140, 1f, hasMeta = false).showMeta)
        assertEquals("河岸观察", readerRowMeta(ReaderCardLine("标题 A", "河岸观察", true)))
        assertEquals("山海摄影", readerRowMeta(ReaderCardLine("标题 B", "山海摄影", false)))
        assertEquals("", readerRowMeta(ReaderCardLine("旧文章")))
    }

    @Test
    fun articleExcerptRemovesRepeatedHeadingsAndKeepsTheFirstRealParagraph() {
        val body = "潮汐观测站在清晨记录到新的变化。"
        val source = "海岸周刊"
        val title = "观测速报"
        assertEquals(body, readerCardExcerpt(
            "$title  $source · Community / Unconfirmed · 摘要：$body", title, source,
        ))
        assertEquals(body, readerCardExcerpt(
            "<h2>$title</h2><p>Community</p><p>Unconfirmed</p><p>$body</p>", title, source,
        ))
        assertEquals("", readerCardExcerpt("$source · $title · Community Unconfirmed", title, source))
        assertEquals("Community gardens", readerCardExcerpt("Community gardens", title, source))
        assertEquals("Unconfirmed reports", readerCardExcerpt("Unconfirmed reports", title, source))
        assertEquals("Summary of findings", readerCardExcerpt("Summary of findings", title, source))
        assertEquals("", readerCardExcerpt("Community", title, source))
        assertEquals("", readerCardExcerpt("Unconfirmed", title, source))
        assertEquals("", readerCardExcerpt("阅读全文…", title, source))
        assertEquals(body, readerCardExcerpt("[Community][Unconfirmed] $body", title, source))
        assertEquals("$body $title", readerCardExcerpt("$body $title", title, source))
        assertEquals("甲".repeat(239), readerCardExcerpt("甲".repeat(239) + "🌿", title, source))
    }

    @Test
    fun playbackAndRecordCardsPreservePrimaryContentInSmallSlots() {
        val compact = playbackCardLayout(185, 48, 1f)
        assertTrue(compact.compact)
        assertFalse(compact.showDisk)
        assertTrue(compact.showPrevious)
        assertFalse(compact.showSub)
        assertEquals(2, compact.titleMaxLines)
        assertEquals(13f, compact.titleSizeSp, 0f)
        val compactLarge = playbackCardLayout(185, 48, 1.7f)
        assertEquals(2, compactLarge.titleMaxLines)
        assertTrue(compactLarge.titleSizeSp > 8f)

        val normal = playbackCardLayout(250, 52, 1f)
        assertFalse(normal.compact)
        assertTrue(normal.showPrevious)
        assertTrue(normal.showSub)
        assertFalse(normal.showDisk)
        assertEquals(15f, normal.titleSizeSp, 0f)

        val large = playbackCardLayout(340, 60, 1.7f)
        assertFalse(large.compact)
        assertTrue(large.showDisk)
        assertTrue(large.showPrevious)
        assertTrue(large.showSub)
        assertTrue(large.titleSizeSp > 13f)

        val fitted = playbackCardLayout(250, 52, 1.7f)
        assertFalse(fitted.compact)
        assertTrue(fitted.showSub)
        assertTrue(fitted.showPrevious)
        assertTrue(fitted.titleSizeSp > 11f)

        val lyricCompact = recordCardPlan(RecordStyle.LYRICS, 208, 102, 1.7f)
        assertTrue(lyricCompact.showSub)
        assertTrue(lyricCompact.showBadge)
        assertTrue(lyricCompact.showPrevious)
        assertEquals(1, lyricCompact.titleMaxLines)
        assertTrue(lyricCompact.titleSizeSp > 8f)

        val lyricWide = recordCardPlan(RecordStyle.LYRICS, 340, 150, 1f)
        assertTrue(lyricWide.showSub)
        assertTrue(lyricWide.showPrevious)
        assertTrue(lyricWide.showBadge)
        assertEquals(2, lyricWide.titleMaxLines)
        val lyricMedium = recordCardPlan(RecordStyle.LYRICS, 248, 110, 1f)
        assertTrue(lyricMedium.showSub)
        assertTrue(lyricMedium.showBadge)
        assertTrue(lyricMedium.showPrevious)

        val albumWide = recordCardPlan(RecordStyle.ALBUM, 340, 150, 1f)
        assertTrue(albumWide.showBadge)
        assertTrue(albumWide.showSub)
        assertTrue(albumWide.showPrevious)
        assertFalse(albumWide.compact)
        assertEquals(2, albumWide.titleMaxLines)

        val albumMinimum = recordCardPlan(RecordStyle.ALBUM, 208, 102, 1.7f)
        assertTrue(albumMinimum.showSub)
        assertTrue(albumMinimum.showBadge)
        assertTrue(albumMinimum.showPrevious)
        assertTrue(albumMinimum.compact)
        assertTrue(albumMinimum.titleSizeSp > 8f)
        val albumMedium = recordCardPlan(RecordStyle.ALBUM, 250, 110, 1f)
        assertTrue(albumMedium.compact)
        assertTrue(albumMedium.showSub)
        assertTrue(albumMedium.showBadge)
        assertTrue(albumMedium.showPrevious)

        val albumWithNext = recordCardPlan(RecordStyle.ALBUM, 340, 150, 1f, detail = true)
        assertTrue(albumWithNext.showDetail)
        assertEquals(1, albumWithNext.titleMaxLines)
        assertTrue(recordCardPlan(RecordStyle.LYRICS, 340, 150, 1f, detail = true).showDetail)
        assertFalse(recordCardPlan(RecordStyle.ALBUM, 248, 110, 1f, detail = true).showDetail)
        val track = Track("synthetic-key", "合成曲名", "合成歌手", "合成专辑", "本机", 120, "song", "", "", 0, "")
        val next = track.copy(key = "next", name = "下一首合成曲")
        val deck = Deck(listOf(track, next))
        assertEquals(
            "下一首 · 下一首合成曲",
            recordDetailText(RecordStyle.ALBUM, track, deck, masked = false, enabled = true),
        )
        assertEquals(
            "合成歌手 · 合成专辑",
            recordDetailText(RecordStyle.LYRICS, track, deck, masked = false, enabled = true),
        )
        assertEquals("", recordDetailText(RecordStyle.ALBUM, track, deck, masked = true, enabled = true))
        assertEquals("", recordDetailText(RecordStyle.LYRICS, track, deck, masked = false, enabled = false))
    }

    @Test
    fun readingCardKeepsCoreModeInMinimumAndDropsDecorationsForLargeText() {
        val narrow = readingCardPlan(132f, 72f, 1.7f)
        assertTrue(narrow.compact)
        assertTrue(narrow.showCover)
        assertTrue(narrow.showIntro)
        assertFalse(narrow.showNote)
        assertFalse(narrow.showDayLabels)
        assertFalse(narrow.showDetail)

        val normal = readingCardPlan(320f, 140f, 1f)
        assertFalse(normal.compact)
        assertTrue(normal.showCover)
        assertTrue(normal.showIntro)
        assertTrue(normal.showNote)
        assertTrue(normal.showDayLabels)

        val medium = readingCardPlan(152f, 92f, 1.7f, detail = true)
        assertFalse(medium.compact)
        assertTrue(medium.showCover)
        assertTrue(medium.showNote)
        assertTrue(medium.showDayLabels)
        assertFalse(medium.showDetail)

        val detailed = readingCardPlan(320f, 140f, 1f, detail = true)
        assertTrue(detailed.showDetail)
        assertEquals(3, readingExcerptRows(140f, false))
        assertEquals(5, readingExcerptRows(140f, true))
        val excerptAt140 = readingExcerptGeometry(140f, 1f, detailed)
        assertEquals(4, excerptAt140.rows)
        assertTrue(
            excerptAt140.blockTop + excerptAt140.blockHeight <= excerptAt140.textBottom + 0.01f,
        )
        assertEquals(2, readingExcerptRows(72f, false))
        assertEquals(4, readingExcerptRows(72f, true))
        assertEquals("2 天 · 1 时 10 分", readingDaySummary(listOf(0, 600, 3600, 0, 0, 0, 0)))
        assertEquals("暂无记录", readingDaySummary(emptyList()))
    }

    @Test
    fun readingGeometryKeepsAllThreeFacesInsideBoundsWithoutOverlapAtLargeFont() {
        val sizes = listOf(
            Triple(152f, 92f, false),
            Triple(320f, 138f, true),
            Triple(120f, 72f, false),
            Triple(350f, 216f, true),
        )
        for ((w, h, detail) in sizes) for (fontScale in listOf(1.7f, 2.0f)) {
            val finalScale = WidgetSizing.textScale(fontScale)
            val plan = readingCardPlan(w, h, finalScale, detail)
            val continuation = readingContinuationGeometry(h, finalScale, plan)
            val slots = continuation.slots
            for (slot in slots) {
                assertTrue(
                    "$w×$h@$fontScale slot inside $slot",
                    slot.top >= -0.01f && slot.bottom <= h + 0.01f,
                )
            }
            for ((a, b) in slots.zipWithNext()) {
                assertTrue(
                    "$w×$h@$fontScale continuation overlap $a -> $b",
                    b.centerY - a.centerY >= (a.size + b.size) / 2f - 0.01f,
                )
            }
            val excerpt = readingExcerptGeometry(h, finalScale, plan)
            assertTrue(excerpt.rows >= 1)
            assertTrue(excerpt.blockTop >= excerpt.textTop - 0.01f)
            assertTrue(excerpt.blockTop + excerpt.blockHeight <= excerpt.textBottom + 0.01f)
            assertTrue(excerpt.blockTop + excerpt.blockHeight <= excerpt.label.top + 0.01f)
            assertTrue(excerpt.label.top >= 0f && excerpt.label.bottom <= h + 0.01f)
            assertTrue(excerpt.barTop >= 0f && excerpt.barBottom > excerpt.barTop)
            assertTrue(excerpt.barBottom <= h + 0.01f)
            val footprint = readingFootprintGeometry(w, h, finalScale, plan)
            assertTrue(footprint.label.top >= 0f && footprint.label.bottom <= h + 0.01f)
            assertTrue(footprint.title.bottom <= h + 0.01f)
            assertTrue(
                "$w×$h@$fontScale footprint header overlap",
                footprint.title.centerY - footprint.label.centerY >=
                    (footprint.title.size + footprint.label.size) / 2f - 0.01f,
            )
            assertTrue(footprint.barTopMin >= footprint.title.bottom - 0.01f)
            assertTrue(footprint.barBottom >= footprint.barTopMin)
            assertTrue(footprint.barMaxHeight <= footprint.barBottom - footprint.barTopMin + 0.01f)
            footprint.day?.let { day ->
                assertTrue(day.top >= footprint.barBottom)
                assertTrue(day.bottom <= h + 0.01f)
            }
        }
        val maxScale = WidgetSizing.textScale(1.7f)
        val compact = readingContinuationGeometry(92f, maxScale, readingCardPlan(152f, 92f, maxScale))
        assertEquals(4, compact.slots.size)
        val detailed = readingContinuationGeometry(138f, maxScale, readingCardPlan(320f, 138f, maxScale, true))
        assertEquals(5, detailed.slots.size)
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
