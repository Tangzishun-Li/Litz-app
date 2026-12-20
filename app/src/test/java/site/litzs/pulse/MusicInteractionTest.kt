package site.litzs.pulse

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.data.*

class MusicInteractionTest {
    @Test fun allScopeQueriesNeteaseWhileSingleScopeKeepsChosenPlatform() {
        assertEquals(
            listOf(
                MusicTarget(MusicScope.PHONE),
                MusicTarget(MusicScope.NAS),
                MusicTarget(MusicScope.ONLINE, "netease"),
            ),
            SearchSessions.targets(MusicOrigin.ALL, true, true, "qq"),
        )
        assertEquals(
            listOf(MusicTarget(MusicScope.ONLINE, "qq")),
            SearchSessions.targets(MusicOrigin.ONLINE, true, true, "qq"),
        )
        assertEquals(
            listOf(MusicTarget(MusicScope.NAS)),
            SearchSessions.targets(MusicOrigin.NAS, true, true, "mix"),
        )
    }

    @Test fun friendlyQualityUsesCodecAndBitrateNeverSampleRateAlone() {
        assertTrue(isLosslessAudioFormat("FLAC"))
        assertTrue(isLosslessAudioFormat("audio/x-flac"))
        assertTrue(isLosslessAudioFormat("PCM"))
        assertTrue(isLosslessAudioFormat("ALAC"))
        assertFalse(isLosslessAudioFormat("WAV"))
        assertFalse(isLosslessAudioFormat("WAVE"))
        assertFalse(isLosslessAudioFormat("AIFF"))
        assertFalse(isLosslessAudioFormat("AIFF-C"))
        assertFalse(isLosslessAudioFormat("AAC"))
        assertEquals("无损音频", audioQualityLabel("FLAC", bitrateKbps = 128))
        assertEquals("高品质音频", audioQualityLabel("AAC", bitrateKbps = 320))
        assertEquals("标准音质", audioQualityLabel("MP3", bitrateKbps = 128))
        assertEquals("压缩音频", audioQualityLabel("AAC", bitrateKbps = null))
        assertEquals("标准音质", audioQualityLabel("AAC", "WAV", bitrateKbps = 128))
        assertEquals("压缩音频", audioQualityLabel("MP3", "WAV", bitrateKbps = null))
        assertEquals("标准音质", audioQualityLabel("AAC", "FLAC", bitrateKbps = 128))
        assertEquals("音质未声明", audioQualityLabel("", "WAV", bitrateKbps = null))
        assertEquals("音质未声明", audioQualityLabel(null, "AIFF-C", bitrateKbps = null))
        assertEquals("音质未声明", audioQualityLabel(null, bitrateKbps = null))
    }

    @Test fun trackSoundInfoKeepsEstimatedRateAndDetailedFields() {
        val flac = Track(
            "a".repeat(24), "长歌名", "甲 / 乙", "专辑", "本机", 180, "song", "", "",
            31_320_000, "", "content://fixture.invalid/song.flac",
        )
        val info = flac.soundInfo()
        assertTrue(info, info.contains("3:00"))
        assertTrue(info, info.contains("FLAC"))
        assertTrue(info, info.contains("无损音频"))
        assertTrue(info, info.contains("约 1392 kbps"))
        assertTrue(info, info.contains("MB"))
        val m4a = flac.copy(key = "b".repeat(24), document = "content://fixture.invalid/song.m4a")
        assertEquals("M4A", m4a.declaredCodec())
        assertFalse(m4a.soundInfo(), m4a.soundInfo().contains("无损音频"))
        val wav = flac.copy(key = "d".repeat(24), document = "content://fixture.invalid/song.wav")
        assertFalse(wav.soundInfo(), wav.soundInfo().contains("无损音频"))
        val plain = Track(
            "c".repeat(24), "一段需要折行的合成录音标题", "纸船", "午后", "本机", 108, "song", "", "",
            1_728_000, "", "content://fixture.invalid/afternoon",
        )
        assertTrue(plain.soundInfo(), plain.soundInfo().contains("128 kbps"))
    }

    @Test fun playbackQualityLabelDoesNotInferLosslessFromSampleRate() {
        val aac = PlayingFormat("k", "AAC", "M4A", 96_000, 2, 256_000, true, "手机", "读取原文件")
        assertEquals("AAC · 高品质音频 · 256 kbps", aac.qualityLabel())
        assertEquals(96000, aac.sampleRate)
        val flac = aac.copy(codec = "FLAC", container = "FLAC", sampleRate = 44_100, bitrate = 1_411_200)
        assertEquals("FLAC · 无损音频 · 1411 kbps", flac.qualityLabel())
        assertTrue(flac.fields.contains("44100 Hz"))
        assertTrue(flac.fields.contains("立体声"))
        assertTrue(flac.fields.any { it.contains("kbps") })
        val aacWav = aac.copy(codec = "AAC", container = "WAV", sampleRate = 44_100, bitrate = 128_000)
        assertEquals("AAC · 标准音质 · 128 kbps", aacWav.qualityLabel())
        assertFalse(aacWav.qualityLabel().contains("无损"))
        val mp3Wav = aacWav.copy(codec = "MP3")
        assertEquals("MP3 · 标准音质 · 128 kbps", mp3Wav.qualityLabel())
        val aacHigh = aacWav.copy(bitrate = 320_000)
        assertEquals("AAC · 高品质音频 · 320 kbps", aacHigh.qualityLabel())
        val wavOnly = aacWav.copy(codec = "", container = "WAV", bitrate = 0)
        assertEquals("WAV · 音质未声明", wavOnly.qualityLabel())
        val aiffOnly = aacWav.copy(codec = "", container = "AIFF-C", bitrate = 0)
        assertEquals("AIFF-C · 音质未声明", aiffOnly.qualityLabel())
        assertFalse(aiffOnly.qualityLabel().contains("无损"))
        assertEquals("FLAC · 无损音频", aacWav.copy(codec = "FLAC", bitrate = 0).qualityLabel())
        assertEquals("PCM · 无损音频", aacWav.copy(codec = "PCM", bitrate = 0).qualityLabel())
        assertEquals("AAC · 标准音质 · 128 kbps", aacWav.copy(container = "FLAC").qualityLabel())
    }

    @Test fun qualityLabelsSeparateCodecFromLosslessContainers() {
        for (container in listOf("WAV", "WAVE", "AIFF", "AIFF-C", "OGG", "M4A")) {
            assertFalse(container, isLosslessAudioFormat(container))
            assertFalse(container, isLosslessAudioFormat("audio/x-${container.lowercase()}"))
            assertEquals(container, "音质未声明", audioQualityLabel("", container, bitrateKbps = null))
            assertEquals(container, "音质未声明", audioQualityLabel(null, container, bitrateKbps = 0))
            assertEquals(container, "音质未声明", audioQualityLabel("未知编码", container, bitrateKbps = null))
            assertFalse(container, audioQualityLabel("AAC", container, bitrateKbps = 128).contains("无损"))
            assertFalse(container, audioQualityLabel("MP3", container, bitrateKbps = 0).contains("无损"))
        }
        assertEquals("标准音质", audioQualityLabel("AAC", "WAV", bitrateKbps = 128))
        assertEquals("高品质音频", audioQualityLabel("MP3", "AIFF-C", bitrateKbps = 320))
        assertEquals("压缩音频", audioQualityLabel("AAC", "WAV", bitrateKbps = null))
        assertEquals("标准音质", audioQualityLabel("", "WAV", bitrateKbps = 128))
        assertEquals("高品质音频", audioQualityLabel("MP3", "WAV", bitrateKbps = 320))
        for (codec in listOf("FLAC", "audio/x-flac", "ALAC", "PCM")) {
            assertTrue(codec, isLosslessAudioFormat(codec))
        }
        assertEquals("无损音频", audioQualityLabel("FLAC", "WAV", bitrateKbps = 128))
        assertEquals("无损音频", audioQualityLabel("ALAC", "M4A", bitrateKbps = null))
        assertEquals("无损音频", audioQualityLabel("PCM", "WAV", bitrateKbps = 0))
        val aacWav = PlayingFormat("k", "AAC", "WAV", 44_100, 2, 128_000, true, "手机", "读取原文件")
        assertEquals("AAC · 标准音质 · 128 kbps", aacWav.qualityLabel())
        assertFalse(aacWav.qualityLabel().contains("无损"))
        assertEquals("MP3 · 高品质音频 · 320 kbps",
            aacWav.copy(codec = "MP3", container = "AIFF-C", bitrate = 320_000).qualityLabel())
        assertEquals("WAV · 音质未声明", aacWav.copy(codec = "", container = "WAV", bitrate = 0).qualityLabel())
        assertEquals("AIFF-C · 音质未声明",
            aacWav.copy(codec = "", container = "AIFF-C", bitrate = 0).qualityLabel())
        assertEquals("WAV · 音质未声明", aacWav.copy(codec = "WAV", container = "WAV", bitrate = 0).qualityLabel())
        assertEquals("FLAC · 无损音频 · 128 kbps",
            aacWav.copy(codec = "FLAC", container = "WAV", bitrate = 128_000).qualityLabel())
    }

    @Test fun sourceAndArtistKeysDoNotGuessMerges() {
        val phone = Track("1".repeat(24), "歌", "甲 / 乙", "专辑", "本机", 100, "song", "", "", 0, "", "content://f/a")
        val nas = phone.copy(key = "2".repeat(24), document = "litz-nas:profile:track", source = "飞牛")
        val netease = phone.copy(key = "3".repeat(24), document = "", source = "netease")
        val qq = phone.copy(key = "4".repeat(24), document = "", source = "qq")
        assertEquals("手机", phone.searchSourceLabel())
        assertEquals("飞牛", nas.searchSourceLabel())
        assertEquals("网易云", netease.searchSourceLabel())
        assertEquals("QQ 音乐", qq.searchSourceLabel())
        assertEquals("手机", phone.artistOriginKey())
        assertEquals("飞牛", nas.artistOriginKey())
        assertEquals("网易云", netease.artistOriginKey())
        assertEquals("QQ 音乐", qq.artistOriginKey())
        assertNotEquals(netease.artistOriginKey(), qq.artistOriginKey())
        assertEquals("甲 / 乙", phone.artist)
    }

    @Test fun artistCreditsUseExplicitSeparatorsAndKeepPossibleMatchesSeparate() {
        assertEquals(listOf("AC/DC"), CreditRules.artists("AC/DC"))
        assertEquals(listOf("甲", "乙"), CreditRules.artists("甲、乙"))
        assertEquals(listOf("甲", "乙"), CreditRules.artists("甲 feat. 乙"))
        assertEquals(listOf("甲", "乙"), CreditRules.artists("甲 / 乙"))
        assertEquals(listOf("甲/乙"), CreditRules.artists("甲/乙"))
        val multi = Track("a".repeat(24), "歌", "甲、乙", "专辑", "本机", 120, "song", "", "",
            0, "", "content://fixture.invalid/a")
        val similar = multi.copy(key = "b".repeat(24), artist = "甲乐队")
        val titleOnly = multi.copy(key = "c".repeat(24), name = "甲的歌", artist = "别人")
        val slash = multi.copy(key = "d".repeat(24), artist = "AC/DC")
        assertTrue(multi.artistExactCredit("甲"))
        assertTrue(multi.artistExactCredit("乙"))
        assertFalse(similar.artistExactCredit("甲"))
        assertTrue(similar.artistPossibleCredit("甲"))
        assertFalse(titleOnly.artistExactCredit("甲"))
        assertFalse(titleOnly.artistPossibleCredit("甲"))
        assertTrue(slash.artistExactCredit("AC/DC"))
        assertFalse(slash.artistExactCredit("AC"))
        assertTrue(slash.artistPossibleCredit("AC"))
        val first = ArtistTracksPage("甲", exact = listOf(multi), possible = listOf(similar), stableId = "artist-id")
        val second = ArtistTracksPage("甲", exact = listOf(multi.copy(key = "e".repeat(24))),
            possible = listOf(similar), stableId = null)
        val merged = first.append(second)
        assertEquals("artist-id", merged.stableId)
        assertEquals(2, merged.exact.size)
        assertEquals(1, merged.possible.size)
    }

    @Test fun reportAggregatesOnlyRecordedRowsInsideTheNaturalPeriod() {
        val march = LocalDate.of(2026, 3, 1)
        val day1 = march
        val day2 = march.plusDays(1)
        val a = Track("a".repeat(24), "甲", "歌手", "专辑", "本机", 120, "song", "", "", 0, "", "content://f/a")
        val b = a.copy(key = "b".repeat(24), name = "乙")
        val rows = listOf(
            ListeningLedgerRow(a.key, day1, 30_000, a),
            ListeningLedgerRow(a.key, day1, 15_000, a),
            ListeningLedgerRow(b.key, day2, 50_000, b),
            ListeningLedgerRow("missing", day2, 10_000, null),
            ListeningLedgerRow(a.key, LocalDate.of(2025, 12, 31), 99_000, a),
            ListeningLedgerRow(a.key, LocalDate.of(2027, 4, 1), 88_000, a),
            ListeningLedgerRow(a.key, day2, 0, a),
        )
        val month = aggregateListening(ListeningReportSpan.MONTH, march, march.plusDays(30), rows)
        assertEquals(105_000L, month.total)
        assertEquals(2, month.activeDays)
        assertEquals(31, month.buckets.size)
        assertEquals(45_000L, month.buckets[0].millis)
        assertEquals(60_000L, month.buckets[1].millis)
        assertEquals(listOf(b.key, a.key, "missing"), month.tracks.map { it.uid })
        assertEquals(listOf(50_000L, 45_000L, 10_000L), month.tracks.map { it.millis })
        assertNull(month.tracks.last().track)
        val year = aggregateListening(
            ListeningReportSpan.YEAR, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31), rows,
        )
        assertEquals(105_000L, year.total)
        assertEquals(12, year.buckets.size)
        assertEquals(105_000L, year.buckets[2].millis)
    }
}
