package site.litzs.pulse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.digest
import site.litzs.pulse.ui.PlayerStrip
import site.litzs.pulse.ui.MusicPreferences
import site.litzs.pulse.ui.theme.ChajianTheme

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicFastStartTest {
    @get:Rule val ui=createComposeRule()

    @Test fun onlyOnlineNeteaseSongsAndPublicRootOriginsCanUseTheNewPath() {
        val song = Track("a".repeat(24), "Example", "A", "", "netease", 120, "song", "", "", 0, "")
        assertTrue(song.routeOnlineAudio)
        assertFalse(song.copy(kind = "playlist").routeOnlineAudio)
        assertFalse(song.copy(source = "qq").routeOnlineAudio)
        assertFalse(song.copy(document = "content://example/1").routeOnlineAudio)
        assertFalse(song.copy(key = "nas-example").routeOnlineAudio)
        fun advertised(value: String) = runCatching {
            AudioOrigin.parse("""{"v":1,"enabled":true,"base":"$value"}""".encodeToByteArray())
        }.getOrNull()
        assertEquals("https://audio.invalid", advertised("https://Audio.invalid:443/"))
        listOf("http://audio.invalid", "https://user@audio.invalid", "https://@audio.invalid",
            "https://audio.invalid/path", "https://audio.invalid/../", "https://audio.invalid:444",
            "https://audio.invalid?a=1", "https://audio.invalid/#", "https://audio.local",
            "https://localhost", "https://[::1]", "https://127.0.0.1", "https://2130706433"
        ).forEach { assertNull(it, advertised(it)) }
        val public = java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4))
        val ipOrigin = "https://" + public.hostAddress
        assertEquals(ipOrigin, advertised(ipOrigin))
        val literal = CloudAudioFixture(ipOrigin)
        assertArrayEquals(literal.contents, literal.read())
        assertEquals(listOf(literal.discovery, literal.fast), literal.paths)
        assertEquals(public.hostAddress, literal.requests.last().url.host)
        assertEquals(443, literal.requests.last().url.port)
        listOf("0.0.0.0", "10.0.0.1", "100.64.0.1", "169.254.0.1", "172.18.0.1",
            "192.168.0.1", "192.0.2.1", "192.31.196.1", "192.52.193.1", "192.88.99.1",
            "192.175.48.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
            "240.0.0.1", "255.255.255.255", "8.8.4.256", "08.8.4.4", "8.8.4", "8.8.4.4.",
            "8.8.4.4:444", "0x08080404", "0x8.8.4.4", "8.8.4.0x4", "134743044"
        ).forEach { assertNull(it, advertised("https://" + it)) }
        val privateIp = java.net.InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        val resolver = object : Dns {
            override fun lookup(hostname: String) = listOf(public, privateIp)
        }
        assertTrue(runCatching {
            AudioOrigin.publicDns(resolver).lookup("mixed.invalid")
        }.exceptionOrNull() is java.net.UnknownHostException)
        assertFalse(AudioOrigin.client.followRedirects)
        assertFalse(AudioOrigin.client.retryOnConnectionFailure)
        assertSame(OkHttpClient().hostnameVerifier, AudioOrigin.client.hostnameVerifier)
        assertEquals(java.net.Proxy.NO_PROXY, AudioOrigin.client.proxy)
    }

    @Test fun cloudAudioReusesOnlyDiscoveryAndSignsEverySeekWithoutLeakingHeaders() {
        val f = CloudAudioFixture()
        assertEquals(f.origin, f.session.target())
        val source = f.source()
        assertArrayEquals(f.contents, f.read(source))
        assertArrayEquals(f.contents.copyOfRange(41, 85), f.read(source, f.spec(41, 44)))
        assertArrayEquals(f.contents.copyOfRange(128, 256), f.read(source, f.spec(128)))
        assertArrayEquals(f.contents, f.read())
        assertEquals(listOf(f.discovery, f.fast, f.fast, f.fast, f.fast), f.paths)
        assertEquals(listOf(null, null, "bytes=41-84", "bytes=128-", null), f.requests.map { it.header("Range") })
        assertEquals(listOf(null, null, f.etag, f.etag, null), f.requests.map { it.header("If-Match") })
        assertEquals(5, f.requests.map { it.header("X-Pulse-Nonce") }.distinct().size)
        for (request in f.requests) {
            val discovery = request.url.encodedPath == f.discovery
            assertEquals(if (discovery) "main.invalid" else "fast.invalid", request.url.host)
            assertEquals(if (discovery) "/music/audio-route" else f.fast, request.header("X-Pulse-Sig"))
            assertEquals("GET", request.method)
            assertEquals("identity", request.header("Accept-Encoding"))
            assertTrue(request.headers.names().all { it in setOf("Accept-Encoding", "Range", "If-Match",
                "X-Pulse-Key", "X-Pulse-Sig", "X-Pulse-Time", "X-Pulse-Nonce") })
        }
        f.time += 181_000
        f.read()
        assertEquals(2, f.paths.count { it == f.discovery })
    }

    @Test fun cloudAudioHandlesExactEndOutOfBoundsAndShortFinalRange() {
        val f = CloudAudioFixture()
        val source = f.source()
        assertEquals(256, f.contents.size)
        f.read(source)
        val buffer = ByteArray(12)
        for (request in listOf(f.spec(256), f.spec(256, 12))) {
            try {
                assertEquals(if (request.length < 0) 0L else 12L, source.open(request))
                assertEquals(request.uri, source.uri)
                assertEquals(0, source.read(buffer, 0, 0))
                assertEquals(C.RESULT_END_OF_INPUT, source.read(buffer, 0, buffer.size))
            } finally { source.close() }
        }
        try {
            val failure = runCatching { source.open(f.spec(257)) }.exceptionOrNull()
            assertTrue(failure is java.io.IOException && DataSourceException.isCausedByPositionOutOfRange(failure))
        } finally { source.close() }
        assertEquals(listOf(f.discovery, f.fast), f.paths)
        f.adjust = { it.header("X-Private", "not-for-the-player") }
        try {
            assertEquals(12L, source.open(f.spec(250, 12)))
            assertEquals(listOf("6"), source.responseHeaders["Content-Length"])
            assertEquals(listOf("6"), source.responseHeaders["CONTENT-length"])
            assertEquals(listOf("bytes 250-255/256"), source.responseHeaders["CONTENT-RANGE"])
            assertNull(source.responseHeaders["X-Private"])
            assertEquals(6, source.read(buffer, 0, buffer.size))
            assertArrayEquals(f.contents.copyOfRange(250, 256), buffer.copyOf(6))
            assertEquals(C.RESULT_END_OF_INPUT, source.read(buffer, 0, buffer.size))
        } finally { source.close() }
        assertNull(source.uri)
        assertTrue(source.responseHeaders.isEmpty())
        assertEquals(listOf("bytes=250-255"), f.requests.last().headers("Range"))
        assertEquals(listOf(f.etag), f.requests.last().headers("If-Match"))
        assertEquals(listOf(f.discovery, f.fast, f.fast), f.paths)
    }

    @Test fun timeoutRetainsTheRecordingAcrossRetryAndServiceRebuild() {
        val f = CloudAudioFixture()
        val first = f.source()
        f.read(first)
        f.before = { throw java.net.SocketTimeoutException() }
        val failure = runCatching { f.read(first, f.spec(96)) }.exceptionOrNull()
        assertTrue(failure is AudioInterrupted)
        f.before = {}
        f.session.failed() // Even a cooldown must not switch an active recording to preview.
        assertArrayEquals(f.contents.copyOfRange(96, 256), f.read(first, f.spec(96)))
        val resume = f.spec(128).buildUpon().setCustomData((failure as AudioInterrupted).recording).build()
        assertArrayEquals(f.contents.copyOfRange(128, 256), f.read(f.source(), resume))
        f.etag = "\"replacement\""
        assertTrue(runCatching { f.read(f.source(), resume) }.exceptionOrNull() is AudioRouteChanged)
        assertFalse(f.paths.contains(f.original))
        assertTrue(f.requests.drop(2).all { it.header("If-Match") == "\"one\"" })
        assertEquals(f.requests.size, f.requests.map { it.header("X-Pulse-Nonce") }.distinct().size)
    }

    @Test fun cloudAudioStopsBufferingImmediatelyWhenWifiOnlyDisallowsTheNewNetwork() {
        val f = CloudAudioFixture()
        val source = f.source()
        try {
            source.open(f.spec())
            val bytes = ByteArray(4)
            assertEquals(4, source.read(bytes, 0, 4))
            f.connected = false
            f.session.interruptTransfers()
            assertTrue(runCatching { source.read(bytes, 0, 4) }.exceptionOrNull() is StreamRestricted)
            assertEquals(listOf(f.discovery, f.fast), f.paths)
        } finally { source.close() }
        f.connected = true
        assertArrayEquals(f.contents.copyOfRange(4, 256), f.read(source, f.spec(4)))
    }

    @Test fun cloudAudioFallsBackOnceBeforeFirstByteThenCoolsDown() {
        val bad = listOf<(Response.Builder) -> Unit>(
            { it.code(302).header("Location", "https://elsewhere.invalid") },
            { it.code(412) }, { it.code(503) }, { it.code(206) }, { it.header("Content-Encoding", "gzip") },
            { it.header("Content-Type", "application/octet-stream") },
            { it.header("Content-Length", "2") }, { it.addHeader("Content-Length", "256") },
            { it.body("<html>".repeat(42).plus("....").toResponseBody()) },
        )
        for (corrupt in bad) {
            val f = CloudAudioFixture()
            f.adjust = corrupt
            val source = f.source()
            assertArrayEquals(f.contents, f.read(source))
            assertEquals(listOf(f.discovery, f.fast, f.original), f.paths)
            val fallback = f.requests.last()
            assertEquals("main.invalid", fallback.url.host)
            assertEquals("/music/preview/" + f.id, fallback.header("X-Pulse-Sig"))
            assertNotEquals(f.requests[1].header("X-Pulse-Nonce"), fallback.header("X-Pulse-Nonce"))
            assertNull(fallback.header("X-Litz-Gate"))
            f.adjust = {}
            f.read()
            assertEquals(f.original, f.paths.last())
            f.time += 31_000
            f.read(source, f.spec(13))
            assertEquals(f.original, f.paths.last())
            f.read()
            assertEquals(f.fast, f.paths.last())
        }
        val slow = CloudAudioFixture()
        slow.before = { if (it == slow.fast) throw java.net.SocketTimeoutException() }
        assertArrayEquals(slow.contents, slow.read())
        assertEquals(listOf(slow.discovery, slow.fast, slow.original), slow.paths)
    }

    @Test fun cloudAudioNeverSplicesSeekBytesWhenTheRepresentationChanges() {
        val changed = listOf<(Response.Builder) -> Unit>(
            { it.header("ETag", "\"two\"") }, { it.removeHeader("ETag") }, { it.code(412) },
            { it.header("ETag", "W/\"one\"") },
            { it.header("Content-Range", "bytes 63-254/256") }, { it.code(200) },
            { it.header("Content-Range", "bytes 64-255/257") }, { it.header("Content-Type", "audio/flac") },
        )
        for (change in changed) {
            val f = CloudAudioFixture()
            val source = f.source()
            f.read(source)
            f.adjust = change
            val failed = runCatching { f.read(source, f.spec(64, 192)) }.exceptionOrNull()
            assertTrue(failed is AudioRouteChanged)
            assertEquals(listOf(f.discovery, f.fast, f.fast), f.paths)
        }
    }

    @Test fun cloudAudioRequiresStrongTagBeforeExposingAnyAcceleratedBytes() {
        for (tag in listOf("", "W/\"one\"")) {
            val f = CloudAudioFixture()
            f.etag = tag
            // Valid audio prefix, same size and type, different recording.
            val different = f.contents.copyOf().apply { this[80] = 0 }
            f.adjust = { it.body(different.toResponseBody()) }
            val source = f.source()
            assertArrayEquals(f.contents, f.read(source))
            assertEquals(listOf(f.discovery, f.fast, f.original), f.paths)
            assertNotEquals(f.requests[1].header("X-Pulse-Nonce"), f.requests.last().header("X-Pulse-Nonce"))
            f.time += 31_000
            assertArrayEquals(f.contents.copyOfRange(64, 256), f.read(source, f.spec(64)))
            assertNull(f.requests.last().header("If-Match"))
            val changedRoute = f.spec(64).buildUpon().setCustomData(null).build()
            assertTrue(runCatching { f.read(source, changedRoute) }.exceptionOrNull() is AudioRouteChanged)
            assertEquals(listOf(f.discovery, f.fast, f.original, f.original), f.paths)
        }
    }

    @Test fun cloudAudioSuppressesInvalidOldOrStaleDiscovery() {
        for (data in listOf("", " ".repeat(2049), """{"v":1,"enabled":false}""",
            """{"v":1,"v":1,"enabled":true,"base":"https://fast.invalid"}""",
            """{"v":2,"enabled":true,"base":"https://fast.invalid"}""")) {
            val f = CloudAudioFixture()
            if (data.isEmpty()) f.status = 404 else f.advertisement = data
            f.read()
            f.read()
            assertEquals(listOf(f.discovery, f.original, f.original), f.paths)
        }
        val f = CloudAudioFixture()
        f.allowed = false
        f.read()
        assertEquals(listOf(f.original), f.paths)
        f.connected = false
        assertTrue(runCatching { f.read() }.exceptionOrNull() is StreamRestricted)
        assertEquals(listOf(f.original), f.paths)
        val stale = CloudAudioFixture()
        stale.before = { stale.session.stop() }
        assertTrue(runCatching { stale.read() }.exceptionOrNull() is AudioRouteChanged)
        assertEquals(listOf(stale.discovery), stale.paths)
        assertTrue(stale.statuses.isEmpty())
    }

    @Test fun cloudAudioCoalescesLookupAndRevokesInFlightReads() {
        val f = CloudAudioFixture()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val jobs = java.util.concurrent.Executors.newFixedThreadPool(2)
        val seconds = java.util.concurrent.TimeUnit.SECONDS
        f.before = { path ->
            if (path == f.discovery) {
                entered.countDown()
                release.await(3, seconds)
            }
        }
        try {
            val warm = jobs.submit<String?> { f.session.target() }
            assertTrue(entered.await(3, seconds))
            val play = jobs.submit<String?> { f.session.target() }
            release.countDown()
            assertEquals(f.origin, warm.get(3, seconds))
            assertEquals(f.origin, play.get(3, seconds))
            assertEquals(listOf(f.discovery), f.paths)
        } finally {
            release.countDown()
            jobs.shutdownNow()
        }
        val source = f.source()
        try {
            source.open(f.spec())
            assertEquals(5, source.read(ByteArray(5), 0, 5))
            f.session.stop()
            assertTrue(runCatching { source.read(ByteArray(5), 0, 5) }.exceptionOrNull() is AudioRouteChanged)
        } finally {
            source.close()
        }
        assertEquals(listOf(f.discovery, f.fast), f.paths)
        val unbound = CloudAudioFixture()
        unbound.paired = false
        unbound.read()
        assertEquals(listOf(unbound.original), unbound.paths)
    }

    @Test fun musicNetworkPreferenceCanTurnOnlineAccelerationOff() {
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        val initial = CloudAudioRoute.enabled(c)
        try {
            ui.runOnIdle { CloudAudioRoute.setEnabled(c, true) }
            ui.setContent { ChajianTheme { MusicPreferences {} } }
            ui.onNodeWithText("网易云优先加速").performScrollTo().assertIsOn().performClick()
            ui.onNodeWithText("网易云优先加速").assertIsOff()
            assertFalse(CloudAudioRoute.enabled(c))
            ui.onNodeWithText("网易云优先加速").performClick().assertIsOn()
            assertTrue(CloudAudioRoute.enabled(c))
        } finally {
            ui.runOnIdle { CloudAudioRoute.setEnabled(c, initial) }
        }
    }

    @Test fun repeatedRecordingsKeepSeparateRoutesAndDeferOnlyTheNextComparison() {
        val track = Track("nas-one", "样本", "合成", "测试", "飞牛", 210, "song", "", "", 0, "")
        val queue = Deck(listOf(track, track))
        val (first, second) = queue.ids.map { it.toString() }
        val attempts = PlaybackAttempts()
        attempts.record(first, NasRoute.HOME)
        attempts.force(first, NasRoute.RELAY)
        attempts.record(second, NasRoute.RELAY)
        assertEquals(NasRoute.HOME, attempts[first])
        assertEquals(NasRoute.RELAY, attempts.forced(first))
        assertNull(attempts.forced(second))
        attempts.record(second, null)
        assertTrue(attempts.offline(second))
        assertFalse(attempts.offline(first))
        attempts.select(second)
        assertNull(attempts.forced(first))
        assertNull(attempts[second])
        val ordered = PlaybackWindow(5, QueueMode.ORDERED, 0)
        val start = ordered.frame(0) { it == 2 || it == 3 }
        assertEquals(listOf(0, 1), start.visible)
        assertEquals(2, start.continuation)
        val middle = ordered.frame(2) { it == 2 || it == 3 }
        assertEquals(listOf(0, 1, 2), middle.visible)
        assertEquals(3, middle.continuation)
        assertNull(ordered.frame(3) { it == 2 || it == 3 }.continuation)
        assertEquals(0, PlaybackWindow(3, QueueMode.ALL, 0).frame(2) { it == 1 }.continuation)
        assertEquals(1, PlaybackWindow(3, QueueMode.ONE, 1).frame(1) { it == 1 }.continuation)
        val shuffled = PlaybackWindow(4, QueueMode.RANDOM, 3, listOf(3, 0, 2, 1))
        assertEquals(listOf(3, 0), shuffled.frame(3) { it == 2 }.visible)
        val long = PlaybackWindow(10000, QueueMode.ORDERED, 471)
        val sliced = long.frame(471) { it == 472 }
        assertEquals(471, sliced.visible.last())
        assertFalse(long.shouldExtend(sliced.original, sliced.visible.lastIndex))
        assertEquals(long.around(471), long.frame(471) { false }.visible)
    }

    @Test fun comparedRelayMustMatchTheOriginalEvenWhenTheSnapshotBridgesTwoDifferentRecordings(): Unit = runBlocking {
        val relay = NasProfile(NasRoute.RELAY, "https://relay.invalid", "demo", "offline", "g".repeat(48), false)
        val document = "litz-nas:" + relay.identity + ":sample"
        val online = Track("a".repeat(24), "声道", "合成", "样本", "netease", 210, "song", "", "", 0, "")
            .copy(pressing = Pressing(recordingId = "known"))
        val snapshot = online.copy(key = "nas-" + digest(document), duration = 212, document = document,
            source = "飞牛", pressing = Pressing.Empty)
        val calls = CopyOnWriteArrayList<String>()
        var duration = 211
        var id = "known"
        val client = NasMusic(relay, OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            calls.add(r.url.encodedPath)
            val row = """{"id":"sample","title":"声道","artist":"合成","album":"样本","duration":$duration,"musicBrainzId":"$id"}"""
            val reply = """{"subsonic-response":{"status":"ok","song":$row}}"""
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("Synthetic metadata")
                .code(200).body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build())
        client.verifyRecording(snapshot, online)
        duration = 214
        assertTrue(runCatching { client.verifyRecording(snapshot, online) }.exceptionOrNull() is RecordingConflict)
        duration = 211
        id = "different"
        assertTrue(runCatching { client.verifyRecording(snapshot, online) }.exceptionOrNull() is RecordingConflict)
        client.verifyRecording(snapshot)
        assertEquals(List(3) { "/rest/getSong.view" }, calls.toList())
    }

    @Test fun matchedFirstAudioIgnoresLoginPagesAndNeverSplicesOrPrefetchesTwoStreams() {
        val opened = CopyOnWriteArrayList<String>()
        val relay = "ID3" + "n".repeat(61)
        val checkBoth = AtomicBoolean(false)
        val invalidStarted = CountDownLatch(1)
        val requests = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            opened.add(host)
            if (host == "online.invalid") invalidStarted.countDown()
            if (checkBoth.get() && !invalidStarted.await(3, TimeUnit.SECONDS)) throw java.io.IOException()
            val value = if (host == "relay.invalid") relay else "<html>please sign in</html>"
            val start = request.header("Range")?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
            val bytes = value.drop(start)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
                .code(if (start == 0) 200 else 206).header("Content-Type", "audio/mpeg")
                .header("Content-Length", bytes.length.toString()).apply {
                    if (start != 0) header("Content-Range", "bytes " + start + "-" + value.lastIndex + "/" + value.length)
                }.body(bytes.toResponseBody("audio/mpeg".toMediaType())).build()
        }.build()
        fun source() = MatchedAudioSource(OkHttpDataSource.Factory(requests).createDataSource(), requests) {
            OkHttpDataSource.Factory(it).createDataSource()
        }
        val permitted = AtomicBoolean(true)
        val results = CopyOnWriteArrayList<Boolean>()
        fun spec(active: Boolean, position: Long = 0, fallback: Boolean? = null, invalid: Boolean = false): DataSpec {
            val request = DataSpec.Builder().setUri("litz://station/example").setPosition(position).build()
            val plan = MatchedPlan("27", active, fallback, {
                if (!permitted.get()) throw StreamRestricted()
            }, { online, _ ->
                request.withUri(Uri.parse(if (online || invalid) "https://online.invalid/" else "https://relay.invalid/"))
            }, { results.add(it) })
            return request.buildUpon().setCustomData(plan).build()
        }
        val prefetch = source()
        try { prefetch.open(spec(false)) } finally { prefetch.close() }
        assertEquals(listOf("relay.invalid"), opened.toList())
        opened.clear()
        checkBoth.set(true)
        // An abandoned speculative open has not delivered bytes and cannot fix the route.
        val player = prefetch
        val buffer = ByteArray(64)
        try {
            assertEquals(64L, player.open(spec(true)))
            assertEquals(listOf(false), results.toList())
            var offset = 0
            while (offset < buffer.size) {
                val n = player.read(buffer, offset, buffer.size - offset)
                assertTrue(n > 0)
                offset += n
            }
            assertEquals(relay, buffer.decodeToString())
            assertEquals("litz", player.uri?.scheme)
        } finally { player.close() }
        val before = opened.count { it == "online.invalid" }
        try {
            player.open(spec(true, 28))
            assertEquals(before, opened.count { it == "online.invalid" })
            assertEquals(2, opened.count { it == "relay.invalid" })
            permitted.set(false)
            assertTrue(runCatching { player.read(buffer, 0, 10) }.exceptionOrNull() is StreamRestricted)
        } finally { player.close(); permitted.set(true) }
        val fallback = source()
        val count = opened.size
        try {
            assertTrue(runCatching { fallback.open(spec(true, fallback = true)) }.exceptionOrNull() is MatchedUnavailable)
            assertEquals(count + 1, opened.size)
        } finally { fallback.close() }
        val none = source()
        try {
            assertTrue(runCatching { none.open(spec(true, invalid = true)) }.exceptionOrNull() is MatchedUnavailable)
        } finally { none.close() }
    }

    @Test fun singleRelayOptInUsesActualPlayerAndKeepsExplicitChoicesSeparate() {
        val driver = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
            PhoneIdentity.HUB == "https://test.invalid/pulse" && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val c = driver.targetContext
        check(runBlocking { Seoul.supports(SettingsRepository(c).current().pairing) })
        check(NasAccess.read(c, NasRoute.HOME) == null && NasAccess.read(c, NasRoute.RELAY) == null)
        val controls = MusicRoutes.prefs(c)
        val option = "compare-matched-audio"
        val oldChoice = controls.all[option] as? Boolean
        val wifi = MusicRoutes.onlyWifi(c)
        val fast = CloudAudioRoute.enabled(c)
        val relay = NasProfile(NasRoute.RELAY, "https://audio.invalid", "demo", "offline", "g".repeat(48), false)
        val cloud = Track(fixtureKey(), "声道测试", "合成", "样本", "netease", 12, "song", "", "", 0, "")
        val document = "litz-nas:" + relay.identity + ":signal"
        val nas = cloud.copy(key = "nas-" + digest(document), document = document, source = "飞牛")
        val signal = driver.context.assets.open("codec-fixture/Cedar.flac").use { it.readBytes() }
        val cloudCalls = CopyOnWriteArrayList<String>()
        val requests = CopyOnWriteArrayList<String>()
        val invalid = CopyOnWriteArrayList<String>()
        val validating = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        val blockRelay = AtomicBoolean(true)
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val reply = Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("Synthetic audio")
            val path = r.url.encodedPath
            requests.add(path)
            when {
                r.url.host == "audio.invalid" -> {
                    if (r.header("X-Litz-Gate") != "g".repeat(48) || r.method != "POST" ||
                        r.headers.names().any { it.startsWith("X-Pulse-", true) }) invalid.add("relay")
                    if (path.endsWith("/getSong.view")) {
                        validating.countDown()
                        if (blockRelay.get()) {
                            val end = SystemClock.elapsedRealtime() + 6000L
                            while (!chain.call().isCanceled() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(10)
                            if (chain.call().isCanceled()) canceled.countDown()
                            throw java.io.IOException()
                        }
                        val row = """{"id":"signal","title":"声道测试","artist":"合成","album":"样本","duration":12}"""
                        val data = """{"subsonic-response":{"status":"ok","song":$row}}"""
                        return@addInterceptor reply.code(200).body(data.toResponseBody("application/json".toMediaType())).build()
                    }
                    if (!path.endsWith("/stream.view")) throw java.io.IOException()
                }
                r.url.host == "test.invalid" && path == "/pulse-edge/music/preview/" + cloud.key -> {
                    if (r.header("X-Litz-Gate") != null || r.body != null || r.method != "GET" ||
                        r.header("X-Pulse-Sig").isNullOrBlank()) invalid.add("online")
                    cloudCalls.add(path)
                    if (!validating.await(3, TimeUnit.SECONDS)) throw java.io.IOException()
                }
                else -> throw java.io.IOException()
            }
            val range = r.header("Range")?.removePrefix("bytes=")
            val start = range?.substringBefore('-')?.toIntOrNull() ?: 0
            val end = minOf(range?.substringAfter('-')?.toIntOrNull() ?: signal.lastIndex, signal.lastIndex)
            val body = signal.copyOfRange(start, end + 1)
            if (range != null) reply.header("Content-Range", "bytes " + start + "-" + end + "/" + signal.size)
            reply.code(if (range == null) 200 else 206).header("Content-Type", "audio/flac")
                .header("Content-Length", body.size.toString()).body(body.toResponseBody("audio/flac".toMediaType())).build()
        }.build()
        try {
            ui.runOnIdle { LitzPlayer.stop(c, true); CloudAudioRoute.setEnabled(c, true) }
            controls.edit().remove(option).putBoolean("wifiOnly", false).apply()
            NasAccess.select(c, relay)
            MusicRoutes.change(c, RoutePreference.ORIGINAL)
            assertEquals(MatchedMode.RELAY_ONLY, MatchedMode.read(c))
            runBlocking { DownloadReview.linkExisting(c, NasMusic(relay), cloud, nas) }
            fun automatic() = runBlocking { cloudPlayback(listOf(cloud), CloudCopies.read(c)).single() }
            assertNull(automatic().matched)
            ui.setContent { ChajianTheme { MusicPreferences {} } }
            ui.waitUntil(5000) { ui.onAllNodesWithText("同曲择快播放").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("同曲择快播放").performScrollTo().assertIsOff().performClick()
            ui.onNodeWithText("同曲择快播放").assertIsOn()
            val track = automatic()
            assertEquals(nas.key, track.key)
            assertEquals(cloud.key, track.matched?.online?.key)
            assertNull(runBlocking { CloudCopies.read(c).match(cloud) }?.matched)
            // Same NAS ID twice. The first explicitly selected copy must finish before
            // the next occurrence opens either competing stream.
            ui.runOnIdle { LitzPlayer.play(c, listOf(nas, track)) }
            ui.waitUntil(18000) {
                LitzPlayer.state.value.let { it.playing && it.index == 0 && it.position > 0 && it.seekable }
            }
            assertEquals(NasRoute.RELAY, LitzPlayer.route.value)
            assertTrue(cloudCalls.isEmpty())
            assertEquals(1L, validating.count)
            ui.runOnIdle { LitzPlayer.seek(c, 10_500L) }
            ui.waitUntil(18000) {
                LitzPlayer.state.value.let { it.playing && it.index == 1 } &&
                    LitzPlayer.format.value?.route == "网易云 · 原线路"
            }
            assertTrue(canceled.await(3, TimeUnit.SECONDS))
            assertTrue(cloudCalls.isNotEmpty())
            assertTrue(invalid.isEmpty())
            assertNull(LitzPlayer.route.value)
            ui.runOnIdle { LitzPlayer.seek(c, 6200L) }
            ui.waitUntil(8000) { LitzPlayer.state.value.let { it.playing && it.position >= 6000 } }
            assertEquals(1, requests.count { it.endsWith("getSong.view") })
            blockRelay.set(false)
            val onlineCount = cloudCalls.size
            ui.onNodeWithText("同曲择快播放").performClick()
            ui.waitUntil(18000) { LitzPlayer.state.value.playing && LitzPlayer.route.value == NasRoute.RELAY }
            assertNull(automatic().matched)
            assertEquals(onlineCount, cloudCalls.size)
            assertTrue(invalid.isEmpty())
            ui.runOnIdle { LitzPlayer.stop(c, true) }
            val home = NasProfile(NasRoute.HOME, "https://home.invalid", "demo", "offline", "", false)
            NasAccess.select(c, home)
            MusicRoutes.pair(c, true)
            controls.edit().remove(option).apply()
            MusicRoutes.change(c, RoutePreference.AUTO)
            assertTrue(MatchedMode.read(c).enabled(c))
            for (fixed in listOf(RoutePreference.RELAY, RoutePreference.HOME, RoutePreference.ORIGINAL)) {
                MusicRoutes.change(c, fixed)
                assertFalse(MatchedMode.read(c).enabled(c))
            }
        } finally {
            blockRelay.set(false)
            ui.runOnIdle { LitzPlayer.stop(c, true); CloudAudioRoute.setEnabled(c, fast) }
            runBlocking { DownloadReview.detach(c, cloud) }
            PlaybackTransport.fixture = null
            NasAccess.forget(c, NasRoute.HOME)
            NasAccess.forget(c, NasRoute.RELAY)
            controls.edit().putBoolean("wifiOnly", wifi).apply {
                if (oldChoice == null) remove(option) else putBoolean(option, oldChoice)
            }.apply()
        }
    }

    private val photo=2*1024*1024
    private val skip=42+4+photo
    private val ranges=CopyOnWriteArrayList<String>()
    private val audio by lazy {
        val original=InstrumentationRegistry.getInstrumentation().context.assets
            .open("codec-fixture/Cedar.flac").use { it.readBytes() }
        check(original.copyOfRange(0,4).decodeToString()=="fLaC" && original[7].toInt()==34)
        val header=original.copyOfRange(0,42)
        val last=header[4].toInt() and 128
        header[4]=0
        header + byteArrayOf((last or 6).toByte(),32,0,0) + ByteArray(photo){33} +
            original.copyOfRange(42,original.size)
    }

    private fun fixture(change:Boolean=false):OkHttpClient=OkHttpClient.Builder().addInterceptor { chain ->
        val r=chain.request()
        check(r.method=="POST" && r.url.host=="audio.invalid" && r.header("X-Litz-Gate")=="g".repeat(48))
        val range=r.header("Range")?.removePrefix("bytes=")
        ranges.add(range?:"full")
        val start=range?.substringBefore('-')?.toIntOrNull()?:0
        val end=minOf(range?.substringAfter('-')?.toIntOrNull()?:audio.lastIndex,audio.lastIndex)
        val bytes=audio.copyOfRange(start,end+1)
        Response.Builder().protocol(Protocol.HTTP_1_1).request(r).message("Offline music fixture")
            .code(if(range==null)200 else 206)
            .header("Content-Type","audio/flac").header("Content-Length",bytes.size.toString())
            .header("ETag",if(change && start>0) "\"second\"" else "\"fixture\"")
            .apply {if(range!=null)header("Content-Range","bytes "+start+"-"+end+"/"+audio.size)}
            .body(bytes.toResponseBody("audio/flac".toMediaType())).build()
    }.build()

    @Test fun relayOnlyFlacRecoversAtThreeSixteenWhileAsleepAndHonoursPause() {
        val driver = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse" && android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val c = driver.targetContext
        val power = c.getSystemService(android.os.PowerManager::class.java)
        val signal = driver.context.assets.open("codec-fixture/Basin.flac").use { it.readBytes() }
        val relay = NasProfile(NasRoute.RELAY, "https://audio.invalid", "demo", "offline", "g".repeat(48), false)
        val doc = "litz-nas:" + relay.identity + ":basin"
        val song = Track("nas-" + digest(doc), "湖畔", "合成", "样本", "飞牛", 391, "song", "", "",
            signal.size.toLong(), "", doc, "", Pressing(sourceCodec = "FLAC"))
        val fail = java.util.concurrent.atomic.AtomicInteger()
        val lost = java.util.concurrent.atomic.AtomicInteger()
        val ranges = java.util.concurrent.atomic.AtomicInteger()
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(driver.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
        }
        fun until(phase: String, ok: () -> Boolean) {
            val end = android.os.SystemClock.elapsedRealtime() + 23_000L
            while (!ok() && android.os.SystemClock.elapsedRealtime() < end) android.os.SystemClock.sleep(65)
            assertTrue(phase + " " + LitzPlayer.state.value.failure, ok())
        }
        PlaybackTransport.fixture = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            check(r.method == "POST" && r.url.host == "audio.invalid" && r.url.query == null)
            check(r.header("X-Litz-Gate") == "g".repeat(48))
            val reply = Response.Builder().protocol(Protocol.HTTP_1_1).request(r).message("Synthetic relay")
            if (fail.getAndUpdate { maxOf(0, it - 1) } > 0) {
                lost.incrementAndGet()
                return@addInterceptor reply.code(503).body("".toResponseBody()).build()
            }
            val range = r.header("Range")?.removePrefix("bytes=")
            val start = range?.substringBefore('-')?.toIntOrNull() ?: 0
            val end = minOf(range?.substringAfter('-')?.toIntOrNull() ?: signal.lastIndex, signal.lastIndex)
            if (start > 0) ranges.incrementAndGet()
            val data = signal.copyOfRange(start, end + 1)
            if (range != null) reply.header("Content-Range", "bytes " + start + "-" + end + "/" + signal.size)
            reply.code(if (range == null) 200 else 206)
                .header("ETag", "\"signal\"").header("Content-Length", data.size.toString())
                .body(data.toResponseBody("audio/flac".toMediaType())).build()
        }.build()
        try {
            NasAccess.select(c, relay)
            MusicRoutes.change(c, RoutePreference.ORIGINAL)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.play(c, listOf(song), offset = 196_000L) }
            until("FLAC started") { LitzPlayer.state.value.let { it.playing && it.position >= 196_000L } }
            val original = LitzPlayer.state.value.currentId
            val service = checkNotNull(LitzPlayer.service)
            shell("input keyevent KEYCODE_SLEEP")
            until("display off") { !power.isInteractive }
            val before = LitzPlayer.state.value.position
            fail.set(2)
            driver.runOnMainSync { LitzPlayer.routeChanged() }
            until("no second route required") {
                lost.get() >= 2 && LitzPlayer.state.value.let { it.playing && it.position > before + 500L }
            }
            val deck = LitzPlayer.state.value
            assertFalse(power.isInteractive)
            assertSame(service, LitzPlayer.service)
            assertEquals(original, deck.currentId)
            assertTrue(deck.position < before + 9_000L && deck.seekable && deck.error.isEmpty())
            assertTrue(ranges.get() > 0)
            assertEquals(NasRoute.RELAY, LitzPlayer.route.value)
            // A pending retry cannot undo explicit pause, even after radio recovery.
            fail.set(1)
            driver.runOnMainSync { LitzPlayer.routeChanged() }
            until("third failed open") { lost.get() >= 3 }
            android.os.SystemClock.sleep(220)
            driver.runOnMainSync { LitzPlayer.toggle(c) }
            android.os.SystemClock.sleep(1_600)
            assertFalse(LitzPlayer.state.value.playing)
            assertFalse(LitzPlayer.state.value.loading)
            val stopped = LitzPlayer.state.value.position
            assertTrue(stopped >= before)
            driver.runOnMainSync { LitzPlayer.toggle(c) }
            until("retry without rebuilding the queue") {
                LitzPlayer.state.value.let { it.playing && it.position > stopped + 300L }
            }
            assertEquals(original, LitzPlayer.state.value.currentId)
            assertEquals(3, lost.get())

            // A controller may be recreated after Android has removed a paused service.
            // Use an actual media-button broadcast, never a call to LitzPlayer.toggle.
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            until("interactive") { power.isInteractive }
            driver.runOnMainSync { LitzPlayer.stop(c) }
            val resumeAt = LitzPlayer.state.value.position
            assertTrue(resumeAt >= stopped)
            val button = android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON)
                .setClass(c, ResumeButton::class.java)
                .putExtra(android.content.Intent.EXTRA_KEY_EVENT, android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY))
            driver.waitForIdleSync()
            val sections = c.getSharedPreferences("sections_v3", 0)
            val enabled = Part.MUSIC.enabled(c)
            try {
                sections.edit().putBoolean(Part.MUSIC.name, false).apply()
                driver.runOnMainSync { ResumeButton().onReceive(c, button) }
                driver.waitForIdleSync()
                assertNull(LitzPlayer.service)
                assertEquals(original, LitzPlayer.state.value.currentId)
            } finally { sections.edit().putBoolean(Part.MUSIC.name, enabled).apply() }
            c.sendBroadcast(button)
            until("a new session restores on a media button") {
                LitzPlayer.service !== service && LitzPlayer.state.value.let {
                    it.currentId == original && it.playing && it.position > resumeAt + 200L
                }
            }
            assertTrue(LitzPlayer.state.value.position < resumeAt + 9000L)
            assertEquals(NasRoute.RELAY, LitzPlayer.route.value)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            driver.runOnMainSync { LitzPlayer.stop(c, true) }
            PlaybackTransport.fixture = null
            NasAccess.forget(c, NasRoute.RELAY)
        }
    }

    @Test fun signedPagesUseCachedBytesOnlyAfterSuccessfulMatchingAuthorization() {
        val scope = NasReadBuffer()
        val checked = java.util.concurrent.atomic.AtomicInteger()
        val code = java.util.concurrent.atomic.AtomicInteger(200)
        val stamp = java.util.concurrent.atomic.AtomicInteger(1)
        val datesOnly = java.util.concurrent.atomic.AtomicBoolean(false)
        val all = ByteArray(NasReadBuffer.BLOCK * 2) { (it % 73).toByte() }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            calls.incrementAndGet()
            val reply = Response.Builder().protocol(Protocol.HTTP_1_1).request(r).message("NAS fixture")
            if (code.get() != 200) return@addInterceptor reply.code(code.get()).body("".toResponseBody()).build()
            val start = r.header("Range")?.removePrefix("bytes=")?.substringBefore("-")?.toInt() ?: 0
            val bytes = all.copyOfRange(start, all.size)
            if (start > 0) reply.header("Content-Range", "bytes " + start + "-" + all.lastIndex + "/" + all.size)
            if (datesOnly.get()) reply.header("Last-Modified", "Wed, 02 Dec 2026 10:30:0" + stamp.get() + " GMT")
            else reply.header("ETag", "\"v" + stamp.get() + "\"")
            reply.code(if (start > 0) 206 else 200)
                .header("Content-Length", bytes.size.toString()).body(bytes.toResponseBody()).build()
        }.build()
        fun source() = NasBufferSource(OkHttpDataSource.Factory(network).createDataSource(), scope) {
            checked.incrementAndGet()
        }
        val spec = request().buildUpon().setKey("nas-window/test").build()
        fun readPrefix(count: Int): ByteArray {
            val src = source()
            try {
                assertEquals(all.size.toLong(), src.open(spec))
                val bytes = ByteArray(count)
                var cursor = 0
                while (cursor < count) {
                    val n = src.read(bytes, cursor, count - cursor)
                    check(n > 0)
                    cursor += n
                }
                return bytes
            } finally { src.close() }
        }
        assertArrayEquals(all.copyOf(NasReadBuffer.BLOCK), readPrefix(NasReadBuffer.BLOCK))
        assertEquals(1, calls.get())
        code.set(403)
        assertTrue(runCatching { readPrefix(64) }.isFailure)
        assertEquals(2, calls.get())
        code.set(200)
        assertArrayEquals(all, readPrefix(all.size))
        assertEquals(1, checked.get())
        assertEquals(4, calls.get())
        stamp.set(2)
        all[0] = 44
        assertEquals(44, readPrefix(1)[0].toInt())
        assertEquals(5, calls.get())
        // Many Subsonic relays return a date and length but no ETag.
        datesOnly.set(true)
        assertArrayEquals(all.copyOf(NasReadBuffer.BLOCK), readPrefix(NasReadBuffer.BLOCK))
        assertArrayEquals(all, readPrefix(all.size))
        assertEquals(2, checked.get())
        stamp.set(3)
        all[0] = 23
        assertEquals(23, readPrefix(1)[0].toInt())
        scope.release()
    }

    @Test fun networkBudgetAndWindowAreBoundedAndCannotBridgeMissingRanges() {
        val budget = PlaybackRecovery()
        assertEquals(listOf(850L, 2500L, 6000L, null), List(4) { budget.next("one", it * 30L) })
        assertNull(budget.next("one", 120L))
        assertEquals(850L, budget.next("another", 140L))
        assertEquals(850L, budget.next("another", 61_000L))
        val block = NasReadBuffer.BLOCK
        val cache = NasReadBuffer(2 * block)
        val sample = ByteArray(block * 3) { (it % 127).toByte() }
        val out = ByteArray(64)
        cache.put("a", 64, sample, 64, 64)
        cache.put("a", 256, sample, 256, 64)
        assertFalse(cache.covers("a", 126, 136))
        assertFalse(cache.covers("a", 200, 2))
        assertEquals(64, cache.copy("a", 256, out, 0, 64))
        assertArrayEquals(sample.copyOfRange(256, 320), out)
        cache.put("a", 0, sample, 0, sample.size)
        assertEquals(2 * block, cache.allocatedBytes())
        assertFalse(cache.covers("a", 0, 8))
        assertTrue(cache.covers("a", block.toLong(), block * 2L))
        assertFalse(cache.covers("b", block.toLong(), 8))
        cache.release()
        cache.put("a", 0, sample, 0, 1)
        assertEquals(0, cache.allocatedBytes())
    }

    @Test fun playbackReusesCatalogTlsButNotItsWholeRequestDeadline() {
        val catalog=NasMusic.http
        val player=NasMusic.playerHttp
        assertSame(catalog.connectionPool,player.connectionPool)
        assertSame(catalog.sslSocketFactory,player.sslSocketFactory)
        assertEquals(21000,catalog.callTimeoutMillis)
        assertEquals(0,player.callTimeoutMillis)
        assertEquals(35000,player.readTimeoutMillis)
        assertFalse(player.followRedirects || player.followSslRedirects || player.retryOnConnectionFailure)
    }

    private fun request()=DataSpec.Builder().setUri(Uri.parse("https://audio.invalid/rest/stream.view"))
        .setHttpMethod(DataSpec.HTTP_METHOD_POST).setHttpBody("id=sample".toByteArray())
        .setHttpRequestHeaders(mapOf("X-Litz-Gate" to "g".repeat(48))).setCustomData(FlacLead).build()

    @Test fun ignoresUnsupportedRangesButNeverRetriesRejectedCredentials() {
        val raw=ByteArray(42000){(it%251).toByte()}
        for (code in listOf(200,400,416,501,401,403)) {
            ranges.clear()
            val network=OkHttpClient.Builder().addInterceptor { chain ->
                val req=chain.request()
                val range=req.header("Range")
                ranges.add(range?:"full")
                val status=if(range==null)200 else code
                val body=if(status==200)raw else byteArrayOf()
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("test")
                    .header("Content-Length",body.size.toString())
                    .body(body.toResponseBody("audio/flac".toMediaType())).build()
            }.build()
            val ds=RelayAudioSource(OkHttpDataSource.Factory(network).createDataSource())
            try {
                if (code==401 || code==403) {
                    val fail=runCatching {ds.open(request())}.exceptionOrNull()
                    assertEquals(code,(fail as androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException).responseCode)
                    assertEquals(listOf("bytes=0-32767"),ranges)
                } else {
                    assertEquals(raw.size.toLong(),ds.open(request()))
                    assertEquals(listOf("bytes=0-32767","full"),ranges)
                    val sample=ByteArray(32)
                    assertEquals(32,ds.read(sample,0,sample.size))
                    assertArrayEquals(raw.copyOf(32),sample)
                }
            } finally {ds.close()}
        }
    }

    @Test fun normalSeeksAndUnmarkedRequestsNeverStartThePictureProbe() {
        val ds=RelayAudioSource(OkHttpDataSource.Factory(fixture()).createDataSource())
        try {
            assertEquals(audio.size.toLong()-skip,ds.open(request().subrange(skip.toLong())))
            assertEquals(listOf("$skip-"),ranges)
        } finally {ds.close()}
        ranges.clear()
        try {
            assertEquals(audio.size.toLong(),ds.open(request().buildUpon().setCustomData(null).build()))
            assertEquals(listOf(audio.size.toString()), ds.responseHeaders["Content-Length"])
            assertNull(ds.responseHeaders["Content-Range"])
            assertEquals(listOf("full"),ranges)
        } finally {ds.close()}
        assertTrue(ds.responseHeaders.isEmpty())
    }

    @Test fun paddingPreservesEveryAudioByteAndChangedVersionsFallBackToFullRequest() {
        for (change in listOf(false,true)) {
            ranges.clear()
            val ds=RelayAudioSource(OkHttpDataSource.Factory(fixture(change)).createDataSource())
            val spec=request()
            val bytes=ByteArray(audio.size)
            fun assertFullResponse() {
                assertEquals(listOf("audio/flac"), ds.responseHeaders["Content-Type"])
                assertEquals(listOf(audio.size.toString()), ds.responseHeaders["CONTENT-LENGTH"])
                assertNull(ds.responseHeaders["content-range"])
                assertNull(ds.responseHeaders["ETag"])
            }
            try {
                assertEquals(audio.size.toLong(),ds.open(spec))
                assertFullResponse()
                var i=0
                while(i<bytes.size) {
                    val n=ds.read(bytes,i,minOf(4097,bytes.size-i))
                    check(n>0)
                    i+=n
                }
                assertEquals(-1,ds.read(ByteArray(1),0,1))
                assertFullResponse()
            } finally { ds.close() }
            assertTrue(ds.responseHeaders.isEmpty())
            assertEquals("0-32767",ranges[0])
            assertEquals("$skip-",ranges[1])
            val expected=audio.copyOf()
            if(change)assertEquals("full",ranges.last()) else {
                assertEquals(2,ranges.size)
                expected[42]=((expected[42].toInt() and 128) or 1).toByte()
                expected.fill(0,46,skip)
            }
            assertArrayEquals(expected,bytes)
            // A seek on the same source must expose its real partial response again.
            try {
                val remaining = audio.size - skip
                assertEquals(remaining.toLong(), ds.open(spec.subrange(skip.toLong())))
                assertEquals(listOf(remaining.toString()), ds.responseHeaders["Content-Length"])
                assertEquals(listOf("bytes $skip-${audio.lastIndex}/${audio.size}"), ds.responseHeaders["Content-Range"])
            } finally { ds.close() }
            assertTrue(ds.responseHeaders.isEmpty())
        }
    }

    @Test fun playerDecodesAndSeeksWithoutFetchingLargeEmbeddedArtwork() {
        val c=InstrumentationRegistry.getInstrumentation().targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val relay=NasProfile(NasRoute.RELAY,"https://audio.invalid","demo","offline","g".repeat(48),false)
        val ref="litz-nas:"+relay.identity+":sample"
        val track=Track("nas-"+digest(ref),"Cedar","Synthetic","Example","飞牛",12,"song","","",
            audio.size.toLong(),"",ref,"",Pressing(sourceCodec="FLAC"))
        PlaybackTransport.fixture=fixture()
        try {
            NasAccess.select(c,relay)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.play(c,listOf(track)) }
            ui.waitUntil(18000) {
                val deck=LitzPlayer.state.value
                deck.track?.key==track.key && deck.playing && deck.position>50 && LitzPlayer.format.value?.key==track.key
            }
            assertTrue(ranges.contains("0-32767"))
            assertTrue(ranges.contains("$skip-"))
            assertFalse(ranges.contains("full"))
            assertEquals("FLAC",LitzPlayer.format.value?.codec)
            assertEquals(NasRoute.RELAY,LitzPlayer.route.value)
            ui.runOnIdle { LitzPlayer.seek(c,7250) }
            ui.waitUntil(8000) { LitzPlayer.state.value.let {it.playing && it.position>=7000} }
            assertTrue(LitzPlayer.state.value.error.isEmpty())
        } finally {
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            PlaybackTransport.fixture=null
            NasAccess.forget(c,NasRoute.RELAY)
        }
    }

    private fun fixturePng(color:Int):ByteArray=
        java.io.ByteArrayOutputStream().use {out->
            val bitmap=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                check(bitmap.compress(Bitmap.CompressFormat.PNG,100,out))
                out.toByteArray()
            } finally {bitmap.recycle()}
        }

    private fun fixtureKey()=java.util.UUID.randomUUID().toString().replace("-","").take(24)

    private fun platformArt(m:MediaMetadata?):Bitmap?=
        m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: m?.getBitmap(MediaMetadata.METADATA_KEY_ART)

    private fun mp3WithEmbeddedPng(audio:ByteArray,png:ByteArray):ByteArray {
        var start=0
        while(audio.size-start>=10 && String(audio,start,3,Charsets.ISO_8859_1)=="ID3") {
            val flags=audio[start+5].toInt() and 0xff
            val size=((audio[start+6].toInt() and 0x7f) shl 21) or
                ((audio[start+7].toInt() and 0x7f) shl 14) or
                ((audio[start+8].toInt() and 0x7f) shl 7) or
                (audio[start+9].toInt() and 0x7f)
            var end=start+10+size
            if((flags and 0x10)!=0) end+=10
            if(end<=start || end>audio.size) break
            start=end
        }
        val body=java.io.ByteArrayOutputStream()
        body.write(0)
        body.write("image/png".toByteArray(Charsets.ISO_8859_1))
        body.write(0)
        body.write(3)
        body.write(0)
        body.write(png)
        val frameBody=body.toByteArray()
        val frame=java.io.ByteArrayOutputStream()
        frame.write("APIC".toByteArray(Charsets.ISO_8859_1))
        frame.write(byteArrayOf(
            (frameBody.size ushr 24).toByte(),
            (frameBody.size ushr 16).toByte(),
            (frameBody.size ushr 8).toByte(),
            frameBody.size.toByte(),
        ))
        frame.write(byteArrayOf(0,0))
        frame.write(frameBody)
        val frameBytes=frame.toByteArray()
        val total=frameBytes.size
        val header=byteArrayOf(
            73,68,51,3,0,0,
            ((total ushr 21) and 0x7f).toByte(),
            ((total ushr 14) and 0x7f).toByte(),
            ((total ushr 7) and 0x7f).toByte(),
            (total and 0x7f).toByte(),
        )
        val result=ByteArray(header.size+frameBytes.size+audio.size-start)
        header.copyInto(result,0)
        frameBytes.copyInto(result,header.size)
        audio.copyInto(result,header.size+frameBytes.size,start,audio.size)
        return result
    }

    @Test fun onlineCoverPolicyOnlyAllowsPublicHttpsArtwork() {
        val good="https://p1.music.126.net/cover.jpg"
        assertEquals(good,PhoneAudio.safeOnlineCover(good))
        assertEquals("https://p2.music.126.net/cover.png",
            PhoneAudio.safeOnlineCover("https://p2.music.126.net/cover.png"))
        listOf(
            "http://p1.music.126.net/cover.jpg",
            "https://i0.hdslb.com/bfs/archive/cover.webp",
            "https://p1.qpic.cn/cover.jpg",
            "https://p1.gtimg.cn/cover.jpg",
            "https://p1.music.126.net.evil.invalid/cover.jpg",
            "https://p1.music.126.net@evil.invalid/cover.jpg",
            "https://user:pass@p1.music.126.net/cover.jpg",
            "https://p1.music.126.net:444/cover.jpg",
            "https://p1.music.126.net/cover.jpg?token=secret",
            "https://p1.music.126.net/cover.jpg#frag",
            "https://p1.music.126.net/../private.jpg",
            "https://p1.music.126.net/a%2e%2e/b.jpg",
            "https://127.0.0.1/cover.jpg",
            "https://music.126.net/cover.jpg",
            "https://p1.music.126.net/"+("a".repeat(351)),
            "https://p1.music.126.net/a b.jpg",
            "https://p1.music.126.net/a\\b.jpg",
        ).forEach { assertNull(it,PhoneAudio.safeOnlineCover(it)) }
    }

    @Test fun onlineArtworkUsesSafeDecodedCacheAndRejectsBadResponses() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1")
        val oldFixture=PlaybackTransport.fixture
        val sections=c.getSharedPreferences("sections_v3",0)
        val oldMusic=sections.getBoolean(Part.MUSIC.name,true)
        val controls=MusicRoutes.prefs(c)
        val oldWifi=controls.getBoolean("wifiOnly",false)
        val token=fixtureKey()
        val base="https://p1.music.126.net/"
        val cover="$base$token-cover.png"
        val bad="$base$token-bad.png"
        val redirect="$base$token-redirect.png"
        val huge="$base$token-huge.png"
        val blue=fixturePng(Color.BLUE)
        val requests=CopyOnWriteArrayList<Request>()
        PlaybackTransport.fixture=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            requests.add(req)
            val builder=Response.Builder().protocol(Protocol.HTTP_1_1).request(req).message("fixture")
            when(req.url.toString()) {
                cover->builder.code(200).header("Content-Type","image/png")
                    .header("Content-Length",blue.size.toString()).body(blue.toResponseBody("image/png".toMediaType())).build()
                bad->builder.code(200).header("Content-Type","text/html")
                    .body("<html>not an image</html>".toResponseBody("text/html".toMediaType())).build()
                redirect->builder.code(302).header("Location",cover).body("".toResponseBody()).build()
                huge->builder.code(200).header("Content-Type","image/png")
                    .body(ByteArray(2*1024*1024+1).toResponseBody("image/png".toMediaType())).build()
                else->builder.code(404).body("".toResponseBody()).build()
            }
        }.build()
        fun track(key:String,url:String)=Track(key,"合成在线歌曲","合成歌手","合成专辑","netease",180,"song","","",0,url)
        val song=track(fixtureKey(),cover)
        try {
            sections.edit().putBoolean(Part.MUSIC.name,true).apply()
            controls.edit().putBoolean("wifiOnly",false).apply()
            assertTrue(song.routeOnlineAudio)
            assertNull(runBlocking { PhoneAudio.artwork(c,song) })
            assertTrue(requests.isEmpty())
            val bytes=checkNotNull(runBlocking { PhoneAudio.notificationArt(c,song) })
            assertNotNull(bytes)
            assertTrue(bytes!!.size<=131072)
            assertEquals(0xff.toByte(),bytes[0])
            assertEquals(0xd8.toByte(),bytes[1])
            assertFalse(String(bytes, Charsets.UTF_8).contains("music.126.net"))
            val bitmap=checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
            try {
                val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height/2)
                assertTrue("blue cover pixel $pixel",Color.blue(pixel)>200 && Color.red(pixel)<60 && Color.green(pixel)<60)
            } finally {bitmap.recycle()}
            assertEquals(1,requests.size)
            val request=requests.single()
            assertEquals("p1.music.126.net",request.url.host)
            assertTrue(request.url.isHttps)
            assertNull(request.url.query)
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            assertNotNull(runBlocking { PhoneAudio.notificationArt(c,song) })
            assertEquals(1,requests.size)
            assertNull(runBlocking { PhoneAudio.notificationArt(c,track(fixtureKey(),bad)) })
            assertEquals(2,requests.size)
            assertNull(runBlocking { PhoneAudio.notificationArt(c,track(fixtureKey(),redirect)) })
            assertEquals(3,requests.size)
            assertNull(runBlocking { PhoneAudio.notificationArt(c,track(fixtureKey(),huge)) })
            assertEquals(4,requests.size)
            assertNull(runBlocking { PhoneAudio.notificationArt(c,track(fixtureKey(),"https://evil.invalid/cover.png")) })
            assertEquals(4,requests.size)
            val listOnly=track(fixtureKey(),"$base$token-list.png")
            assertNull(runBlocking { PhoneAudio.listArt(c,listOnly) })
            assertEquals(4,requests.size)
            controls.edit().putBoolean("wifiOnly",true).apply()
            if(!MusicRoutes.wifi(c)) {
                assertNull(runBlocking { PhoneAudio.playingArt(c,track(fixtureKey(),"$base$token-wifi.png")) })
                assertEquals(4,requests.size)
            }
            controls.edit().putBoolean("wifiOnly",false).apply()
            val offline=track(fixtureKey(),"$base$token-offline.png")
            val copy=PhoneAudio.offline(c,offline)
            copy.parentFile?.mkdirs()
            copy.writeBytes(byteArrayOf(0))
            try {
                assertNull(runBlocking { PhoneAudio.notificationArt(c,offline) })
                assertEquals(4,requests.size)
            } finally {copy.delete()}
            val artDir=File(c.cacheDir,"song-art").apply {mkdirs()}
            val sidecarNew=File(artDir,"online-sidecar-test.new")
            val sidecarBak=File(artDir,"online-sidecar-test.bak")
            sidecarNew.writeBytes(byteArrayOf(1))
            sidecarBak.writeBytes(byteArrayOf(2))
            try {
                runBlocking { PhoneAudio.clearCovers(c) }
                assertTrue(sidecarNew.isFile)
                assertTrue(sidecarBak.isFile)
            } finally {
                sidecarNew.delete()
                sidecarBak.delete()
            }
        } finally {
            sections.edit().putBoolean(Part.MUSIC.name,oldMusic).apply()
            controls.edit().putBoolean("wifiOnly",oldWifi).apply()
            PlaybackTransport.fixture=oldFixture
            runBlocking { PhoneAudio.clearCovers(c) }
        }
    }

    @Test fun onlineTrackPublishesPlatformSessionArtworkAndIgnoresLateCover() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val oldFixture=PlaybackTransport.fixture
        val oldCloud=CloudAudioRoute.enabled(c)
        val controls=MusicRoutes.prefs(c)
        val oldWifi=controls.getBoolean("wifiOnly",false)
        val sections=c.getSharedPreferences("sections_v3",0)
        val oldMusic=sections.getBoolean(Part.MUSIC.name,true)
        val token=fixtureKey()
        val base="https://p1.music.126.net/"
        val coverA="$base$token-a.png"
        val coverB="$base$token-b.png"
        val coverC="$base$token-c.png"
        val blue=fixturePng(Color.BLUE)
        val green=fixturePng(Color.GREEN)
        val red=fixturePng(Color.RED)
        val covers=mapOf(coverA to blue,coverB to green,coverC to red)
        val coverRequests=CopyOnWriteArrayList<String>()
        val audioRequests=CopyOnWriteArrayList<String>()
        val startedB=AtomicBoolean(false)
        val releaseB=CountDownLatch(1)
        val audio=driver.context.assets.open("codec-fixture/River.mp3").use {it.readBytes()}
        PlaybackTransport.fixture=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            val builder=Response.Builder().protocol(Protocol.HTTP_1_1).request(req).message("fixture")
            val cover=req.url.toString()
            when {
                req.url.host=="p1.music.126.net" && cover in covers -> {
                    coverRequests.add(cover)
                    if(cover==coverB) {
                        startedB.set(true)
                        releaseB.await(10,TimeUnit.SECONDS)
                    }
                    val bytes=covers.getValue(cover)
                    builder.code(200).header("Content-Type","image/png")
                        .header("Content-Length",bytes.size.toString())
                        .body(bytes.toResponseBody("image/png".toMediaType())).build()
                }
                req.url.host=="test.invalid" && req.url.encodedPath.startsWith("/pulse-edge/music/") -> {
                    audioRequests.add(req.url.encodedPath)
                    val range=req.header("Range")?.removePrefix("bytes=")
                    val start=range?.substringBefore('-')?.toIntOrNull()?:0
                    val end=minOf(audio.lastIndex,range?.substringAfter('-')?.toIntOrNull()?:audio.lastIndex)
                    val bytes=audio.copyOfRange(start,end+1)
                    if(range!=null)builder.header("Content-Range","bytes $start-$end/${audio.size}")
                    builder.code(if(range==null)200 else 206).header("Content-Type","audio/mpeg")
                        .header("Accept-Ranges","bytes").header("Content-Length",bytes.size.toString())
                        .body(bytes.toResponseBody("audio/mpeg".toMediaType())).build()
                }
                else->error("unexpected request ${req.url}")
            }
        }.build()
        val first=Track(fixtureKey(),"第一首在线","合成歌手","合成专辑","netease",30,"song","","",0,coverA)
        val second=Track(fixtureKey(),"第二首在线","合成歌手","合成专辑","netease",30,"song","","",0,coverB)
        val third=Track(fixtureKey(),"第三首在线","合成歌手","合成专辑","netease",30,"song","","",0,coverC)
        val metadata=AtomicReference<MediaMetadata?>(null)
        var controller:MediaController?=null
        val callback=object:MediaController.Callback() {
            override fun onMetadataChanged(value:MediaMetadata?) {
                if(value!=null)metadata.set(value)
            }
        }
        try {
            sections.edit().putBoolean(Part.MUSIC.name,true).apply()
            controls.edit().putBoolean("wifiOnly",false).apply()
            CloudAudioRoute.setEnabled(c,false)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            ui.runOnIdle { LitzPlayer.play(c,listOf(first,second,third)) }
            ui.waitUntil(20_000) {LitzPlayer.state.value.let {it.track?.key==first.key && it.playing}}
            val session=checkNotNull(LitzPlayer.service).sessions.single()
            val handler=Handler(Looper.getMainLooper())
            ui.runOnIdle {
                val created=MediaController(c,session.platformToken)
                controller=created
                metadata.set(created.metadata)
                created.registerCallback(callback,handler)
            }
            fun pixelMatches(color:Int):Boolean {
                val bitmap=platformArt(metadata.get()) ?: return false
                val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height/2)
                return when(color) {
                    Color.BLUE -> Color.blue(pixel)>200 && Color.red(pixel)<60 && Color.green(pixel)<60
                    Color.RED -> Color.red(pixel)>200 && Color.blue(pixel)<60 && Color.green(pixel)<60
                    else -> false
                }
            }
            ui.waitUntil(15_000) {
                metadata.get()?.getString(MediaMetadata.METADATA_KEY_TITLE)==first.name &&
                    pixelMatches(Color.BLUE)
            }
            assertEquals(listOf(coverA),coverRequests.toList())
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(15_000) {LitzPlayer.state.value.let {it.track?.key==second.key && it.playing}}
            ui.waitUntil(5_000) {startedB.get()}
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(15_000) {LitzPlayer.state.value.let {it.track?.key==third.key && it.playing}}
            ui.waitUntil(15_000) {
                metadata.get()?.getString(MediaMetadata.METADATA_KEY_TITLE)==third.name &&
                    pixelMatches(Color.RED)
            }
            releaseB.countDown()
            SystemClock.sleep(600)
            ui.waitForIdle()
            assertTrue(pixelMatches(Color.RED))
            assertEquals(third.name,metadata.get()?.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertEquals(listOf(coverA,coverB,coverC),coverRequests.toList())
            assertTrue(audioRequests.isNotEmpty())
        } finally {
            releaseB.countDown()
            runCatching {
                ui.runOnIdle {
                    controller?.unregisterCallback(callback)
                    LitzPlayer.stop(c,true)
                }
            }
            PlaybackTransport.fixture=oldFixture
            CloudAudioRoute.setEnabled(c,oldCloud)
            controls.edit().putBoolean("wifiOnly",oldWifi).apply()
            sections.edit().putBoolean(Part.MUSIC.name,oldMusic).apply()
            runBlocking { PhoneAudio.clearCovers(c) }
        }
    }

    @Test fun onlineTrackPauseResumeKeepsArtworkAndArtlessTrackRemovesOldCover() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val oldFixture=PlaybackTransport.fixture
        val oldCloud=CloudAudioRoute.enabled(c)
        val controls=MusicRoutes.prefs(c)
        val oldWifi=controls.getBoolean("wifiOnly",false)
        val sections=c.getSharedPreferences("sections_v3",0)
        val oldMusic=sections.getBoolean(Part.MUSIC.name,true)
        val token=fixtureKey()
        val cover="https://p1.music.126.net/$token-pause.png"
        val blue=fixturePng(Color.BLUE)
        val coverRequests=CopyOnWriteArrayList<String>()
        val audioRequests=CopyOnWriteArrayList<String>()
        val audio=driver.context.assets.open("codec-fixture/River.mp3").use {it.readBytes()}
        PlaybackTransport.fixture=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            val builder=Response.Builder().protocol(Protocol.HTTP_1_1).request(req).message("fixture")
            val url=req.url.toString()
            when {
                req.url.host=="p1.music.126.net" && url==cover -> {
                    coverRequests.add(cover)
                    builder.code(200).header("Content-Type","image/png")
                        .header("Content-Length",blue.size.toString())
                        .body(blue.toResponseBody("image/png".toMediaType())).build()
                }
                req.url.host=="test.invalid" && req.url.encodedPath.startsWith("/pulse-edge/music/") -> {
                    audioRequests.add(req.url.encodedPath)
                    val range=req.header("Range")?.removePrefix("bytes=")
                    val start=range?.substringBefore('-')?.toIntOrNull()?:0
                    val end=minOf(audio.lastIndex,range?.substringAfter('-')?.toIntOrNull()?:audio.lastIndex)
                    val bytes=audio.copyOfRange(start,end+1)
                    if(range!=null)builder.header("Content-Range","bytes $start-$end/${audio.size}")
                    builder.code(if(range==null)200 else 206).header("Content-Type","audio/mpeg")
                        .header("Accept-Ranges","bytes").header("Content-Length",bytes.size.toString())
                        .body(bytes.toResponseBody("audio/mpeg".toMediaType())).build()
                }
                else->error("unexpected request $url")
            }
        }.build()
        val first=Track(fixtureKey(),"封面暂停恢复","合成歌手","合成专辑","netease",30,"song","","",0,cover)
        val artless=Track(fixtureKey(),"无图下一首","合成歌手","合成专辑","netease",30,"song","","",0,"")
        val metadata=AtomicReference<MediaMetadata?>(null)
        val controller=AtomicReference<MediaController?>(null)
        val callback=object:MediaController.Callback() {
            override fun onMetadataChanged(value:MediaMetadata?) {
                if(value!=null)metadata.set(value)
            }
        }
        try {
            sections.edit().putBoolean(Part.MUSIC.name,true).apply()
            controls.edit().putBoolean("wifiOnly",false).apply()
            CloudAudioRoute.setEnabled(c,false)
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            ui.runOnIdle { LitzPlayer.play(c,listOf(first,artless)) }
            ui.waitUntil(20_000) { LitzPlayer.state.value.let {it.track?.key==first.key && it.playing} }
            val session=checkNotNull(LitzPlayer.service).sessions.single()
            val handler=Handler(Looper.getMainLooper())
            ui.runOnIdle {
                val created=MediaController(c,session.platformToken)
                controller.set(created)
                metadata.set(created.metadata)
                created.registerCallback(callback,handler)
            }
            fun blueArt(value:MediaMetadata?):Boolean {
                val bitmap=platformArt(value) ?: return false
                val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height/2)
                return Color.blue(pixel)>200 && Color.red(pixel)<60 && Color.green(pixel)<60
            }
            ui.waitUntil(15_000) {
                val current=controller.get()?.metadata
                current?.getString(MediaMetadata.METADATA_KEY_TITLE)==first.name && blueArt(current)
            }
            ui.runOnIdle { LitzPlayer.toggle(c) }
            ui.waitUntil(8_000) { !LitzPlayer.state.value.playing }
            ui.waitUntil(3_000) {
                val current=controller.get()?.metadata
                current?.getString(MediaMetadata.METADATA_KEY_TITLE)==first.name && blueArt(current)
            }
            ui.runOnIdle { LitzPlayer.toggle(c) }
            ui.waitUntil(10_000) { LitzPlayer.state.value.playing }
            ui.waitUntil(3_000) {
                val current=controller.get()?.metadata
                current?.getString(MediaMetadata.METADATA_KEY_TITLE)==first.name && blueArt(current)
            }
            ui.runOnIdle { LitzPlayer.next(c,1) }
            ui.waitUntil(15_000) { LitzPlayer.state.value.let {it.track?.key==artless.key && it.playing} }
            ui.waitUntil(15_000) {
                val current=controller.get()?.metadata
                current?.getString(MediaMetadata.METADATA_KEY_TITLE)==artless.name &&
                    platformArt(current)==null
            }
            SystemClock.sleep(400)
            ui.waitForIdle()
            val current=controller.get()?.metadata
            assertEquals(artless.name,current?.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertNull(platformArt(current))
            assertEquals(listOf(cover),coverRequests.toList())
            assertTrue(audioRequests.isNotEmpty())
        } finally {
            runCatching {
                ui.runOnIdle {
                    controller.get()?.unregisterCallback(callback)
                    LitzPlayer.stop(c,true)
                }
            }
            PlaybackTransport.fixture=oldFixture
            CloudAudioRoute.setEnabled(c,oldCloud)
            controls.edit().putBoolean("wifiOnly",oldWifi).apply()
            sections.edit().putBoolean(Part.MUSIC.name,oldMusic).apply()
            runBlocking { PhoneAudio.clearCovers(c) }
        }
    }

    @Test fun localEmbeddedCoverPublishesToPlatformSession() {
        val driver=InstrumentationRegistry.getInstrumentation()
        val c=driver.targetContext
        check(InstrumentationRegistry.getArguments().getString("sandbox")=="1" && PhoneIdentity.HUB=="https://test.invalid/pulse")
        val oldCloud=CloudAudioRoute.enabled(c)
        val controls=MusicRoutes.prefs(c)
        val oldWifi=controls.getBoolean("wifiOnly",false)
        val sections=c.getSharedPreferences("sections_v3",0)
        val oldMusic=sections.getBoolean(Part.MUSIC.name,true)
        val file=File(c.cacheDir,"install/cover-check-${fixtureKey()}.mp3")
        val metadata=AtomicReference<MediaMetadata?>(null)
        val controller=AtomicReference<MediaController?>(null)
        val callback=object:MediaController.Callback() {
            override fun onMetadataChanged(value:MediaMetadata?) {
                if(value!=null)metadata.set(value)
            }
        }
        try {
            file.parentFile?.mkdirs()
            val audio=driver.context.assets.open("codec-fixture/River.mp3").use {it.readBytes()}
            file.writeBytes(mp3WithEmbeddedPng(audio,fixturePng(Color.BLUE)))
            val uri=FileProvider.getUriForFile(c,c.packageName+".install",file).toString()
            val local=Track(fixtureKey(),"本机封面","合成歌手","合成专辑","本机",120,
                "song","","",file.length(),"",uri)
            sections.edit().putBoolean(Part.MUSIC.name,true).apply()
            controls.edit().putBoolean("wifiOnly",false).apply()
            CloudAudioRoute.setEnabled(c,false)
            assertNotNull(runBlocking { PhoneAudio.notificationArt(c,local) })
            ui.setContent { ChajianTheme { PlayerStrip {} } }
            ui.runOnIdle { LitzPlayer.stop(c,true) }
            ui.runOnIdle { LitzPlayer.play(c,listOf(local)) }
            ui.waitUntil(20_000) { LitzPlayer.state.value.let {it.track?.key==local.key && it.playing} }
            val session=checkNotNull(LitzPlayer.service).sessions.single()
            val handler=Handler(Looper.getMainLooper())
            ui.runOnIdle {
                val created=MediaController(c,session.platformToken)
                controller.set(created)
                metadata.set(created.metadata)
                created.registerCallback(callback,handler)
            }
            ui.waitUntil(15_000) {
                val current=controller.get()?.metadata ?: metadata.get()
                val bitmap=platformArt(current)
                if(current?.getString(MediaMetadata.METADATA_KEY_TITLE)!=local.name || bitmap==null)false
                else {
                    val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height/2)
                    Color.blue(pixel)>200 && Color.red(pixel)<60 && Color.green(pixel)<60
                }
            }
        } finally {
            runCatching {
                ui.runOnIdle {
                    controller.get()?.unregisterCallback(callback)
                    LitzPlayer.stop(c,true)
                }
            }
            CloudAudioRoute.setEnabled(c,oldCloud)
            controls.edit().putBoolean("wifiOnly",oldWifi).apply()
            sections.edit().putBoolean(Part.MUSIC.name,oldMusic).apply()
            file.delete()
            runBlocking { PhoneAudio.clearCovers(c) }
        }
    }
}
