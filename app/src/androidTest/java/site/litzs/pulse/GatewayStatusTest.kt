package site.litzs.pulse

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.data.*
import site.litzs.pulse.ops.NasDesk
import site.litzs.pulse.ui.*
import site.litzs.pulse.ui.theme.ChajianTheme

class GatewayStatusTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()

    private val raw = """
        {"now":1700000050,"name":"家庭 NAS","mode":"auto","selected":"home","stale":false,
         "routes":[
           {"id":"home","name":"家庭网络","online":true,"rttMs":3,"lossPercent":0,"lastSeen":1700000048,"local":true},
           {"id":"a","name":"线路甲","online":true,"rttMs":42,"lossPercent":0.5,"lastSeen":1700000044,"local":false},
           {"id":"b","name":"线路乙","online":false,"rttMs":0,"lossPercent":100,"lastSeen":0,"local":false}],
         "snapshot":{"capturedAt":1700000045,"total":4,"partial":false,"containers":[
           {"name":"photos","state":"running","health":"healthy","cpu":125.5,"memory":134217728,"rx":0,"tx":12000},
           {"name":"books","state":"running","health":"unhealthy","cpu":14.2,"memory":67108864,"memoryLimit":536870912,
            "startedAt":1699999925,"restarts":2,"rx":1048576,"tx":2048},
           {"name":"backup","state":"exited"},
           {"name":"notes","state":"restarting","restarts":0}]}}
    """.trimIndent()

    private val delivery = """
        {"version":2,"services":[{"service":"music","revision":12,"expiresAt":4600,"observedAt":1000,
         "startedAtMs":901000,"selected":"north","lastDelivered":"east","lastDeliveredAt":980,
         "switchFrom":"north","switchTo":"east","switchReason":"failover","switchedAt":970,
         "routes":[{"id":"north","state":"active","expiresAt":0,"online":true,"rttMs":28,"kbps":6400,
           "reads":6,"bytes":1024,"deliveredBytes":4000,"busy":false,"activeStreams":0},
          {"id":"east","state":"draining","expiresAt":7200,"online":true,"rttMs":40,"kbps":2300,
           "reads":1,"bytes":1024,"deliveredBytes":2048,"busy":true,"activeStreams":1}]}]}
    """.trimIndent()

    @Test fun snapshotsSeparateRecommendationsHistoryAndBusinessBytes() {
        fun row(raw: String) = DeliveryParser.parse(raw).services.single()
        val first = row(delivery)
        assertEquals("north", first.recommendation(1090))
        assertEquals("east", first.last)
        assertEquals("east", first.to)
        assertEquals("failover", first.reason)
        assertEquals(4000L, first.routes.first().delivered)
        assertNull(first.recommendation(1091))
        assertNull(first.recommendation(999))
        assertNull(row(delivery.replace("4600", "1000")).recommendation(1000))
        for (blocked in listOf("testing", "draining", "expired", "revoked"))
            assertTrue(row(delivery.replace("\"active\"", "\"$blocked\"")).candidates(1000).isEmpty())
        assertNull(row(delivery.replace("\"online\":true", "\"online\":false")).recommendation(1000))
        assertNull(row(delivery.replace("\"busy\":false", "\"busy\":true")).recommendation(1000))
        val legacy = delivery.replace("\"version\":2", "\"version\":1")
            .replace("\"switchFrom\":\"north\",\"switchTo\":\"east\"",
                "\"switchFrom\":\"east\",\"switchTo\":\"north\"")
        assertEquals("", row(legacy).last)
        assertNull(row(legacy).recommendation(1000))
        for (bad in listOf(delivery + delivery, delivery.replace("north", "north/path"),
            delivery.replace("6400", "-1"), delivery.replace("4000", "\"4000\""),
            delivery.replace("\"revision\":12", "\"revision\":12,\"revision\":11"),
            delivery.replace("active\"", "unknown\""), delivery.replace("980", "1001"))) {
            assertTrue(runCatching { row(bad) }.isFailure)
        }
        val order = DeliveryOrder()
        val next = delivery.replace("\"revision\":12", "\"revision\":13")
        assertTrue(order.accept(DeliveryParser.parse(next.replace("\"active\"", "\"revoked\""))))
        assertFalse(order.accept(DeliveryParser.parse(delivery)))
        assertFalse(order.accept(DeliveryParser.parse(next)))
        assertFalse(order.accept(DeliveryParser.parse(next.replace("1000,", "999,"))))
        assertTrue(order.accept(DeliveryParser.parse(next.replace("\"revision\":13", "\"revision\":14")
            .replace("failover", "recovered"))))
    }

    @Test fun onlyTheSelectedRelayCanPublishAnAudioReceipt() {
        val ledger = DeliveryLedger { 5L }
        ledger.select("1", "song")
        fun start() = DeliveryStream(requireNotNull(ledger.begin(Transfer.AUDIO, "song", "1")),
            flac = true, hold = true, ledger = ledger)
        val losing = start()
        losing.observe("north", 100)
        assertNull(ledger.actual(Transfer.AUDIO, 110))
        losing.chooseRelay(false)
        losing.observe("south", 115)
        losing.chooseRelay(true)
        assertNull(ledger.actual(Transfer.AUDIO, 120))
        val playing = start()
        playing.observe("east", 140)
        playing.chooseRelay(true)
        assertEquals("east", ledger.actual(Transfer.AUDIO, 150))
        assertNull(ledger.actual(Transfer.AUDIO, 90_141))
        val delayed = start()
        delayed.chooseRelay(true)
        delayed.observe("west", 175)
        assertEquals("west", ledger.actual(Transfer.AUDIO, 190))
        val stale = start()
        stale.observe("north", 200)
        ledger.select("2", "song")
        stale.chooseRelay(true)
        assertNull(ledger.actual(Transfer.AUDIO, 220))
    }

    @Test fun currentOccurrenceIgnoresPrefetchLateResponsesAndRepeatedHeaders() {
        val ledger = DeliveryLedger()
        ledger.select("1", "song")
        val song = ledger.begin(Transfer.AUDIO, "song", "1")
        val cover = ledger.begin(Transfer.COVER, "song")
        assertNull(ledger.begin(Transfer.COVER, "other"))
        assertNull(ledger.begin(Transfer.AUDIO, "song", "2"))
        ledger.record(song, "north", 10)
        ledger.record(cover, "east", 20)
        assertEquals("north", ledger.actual(Transfer.AUDIO, 30))
        assertEquals("east", ledger.actual(Transfer.COVER, 30))
        assertNull(ledger.actual(Transfer.AUDIO, 90_011))
        val deferred = ledger.capture()
        ledger.select("2", "song")
        assertNull(ledger.begin(Transfer.COVER, "song", scope = deferred))
        val next = ledger.begin(Transfer.AUDIO, "song", "2")
        ledger.record(next, "east", 100)
        ledger.record(song, "north", 105)
        ledger.record(cover, "north", 105)
        assertEquals("east", ledger.actual(Transfer.AUDIO, 110))
        assertNull(ledger.actual(Transfer.COVER, 110))
        ledger.reset()
        ledger.record(next, "east", 115)
        assertNull(ledger.actual(Transfer.AUDIO, 120))
        for (kind in Transfer.entries) {
            assertNull(kind.route(emptyList()))
            assertNull(kind.route(listOf("north", "north")))
            assertNull(kind.route(listOf("east,north")))
            assertNull(kind.route(listOf("north/path")))
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun prefetchedRelayBytesPinOnlyThatOccurrenceAndReopeningConfirmsDeliveryAfterReading() {
        val ledger = DeliveryLedger { 42L }
        val started = AtomicInteger()
        val choices = mutableListOf<Boolean>()
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            started.incrementAndGet()
            val start = request.header("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val bytes = ByteArray(128 - start) { 42 }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (start == 0) 200 else 206).header("Content-Length", bytes.size.toString())
                .header("Content-Type", "audio/mpeg").header("X-Litz-Route", "north")
                .apply { if (start > 0) header("Content-Range", "bytes " + start + "-127/128") }
                .body(bytes.toResponseBody()).build()
        }.build()
        val source = MatchedAudioSource(DeliveryAudioSource(OkHttpDataSource.Factory(network).createDataSource()), network) {
            DeliveryAudioSource(OkHttpDataSource.Factory(it).createDataSource())
        }
        fun request(active: Boolean, start: Long): DataSpec {
            val ticket = ledger.begin(Transfer.AUDIO, "track", "2")
            val receipt = ticket?.let { DeliveryStream(it, false, hold = true, ledger = ledger) }
            val plan = MatchedPlan("2", active, null, {}, { online, _ ->
                check(!online)
                DataSpec.Builder().setUri("https://north.invalid/rest/stream.view").setPosition(start)
                    .setHttpMethod(DataSpec.HTTP_METHOD_POST).setHttpBody(byteArrayOf(1))
                    .setHttpRequestHeaders(mapOf("X-Litz-Gate" to "fixture")).setCustomData(receipt).build()
            }, { online ->
                choices.add(online)
                receipt?.chooseRelay(!online)
            })
            return DataSpec.Builder().setUri("litz://station/track").setPosition(start).setCustomData(plan).build()
        }
        ledger.select("1", "track")
        try {
            source.open(request(false, 0))
            assertTrue(source.read(ByteArray(8), 0, 8) > 0)
            assertNull(ledger.actual(Transfer.AUDIO))
            assertTrue(choices.isEmpty())
        } finally { source.close() }
        ledger.select("2", "track")
        try {
            source.open(request(true, 8))
            assertEquals(listOf(false), choices)
            assertNull(ledger.actual(Transfer.AUDIO))
            assertTrue(source.read(ByteArray(8), 0, 8) > 0)
            assertEquals("north", ledger.actual(Transfer.AUDIO))
            assertEquals(2, started.get())
        } finally { source.close() }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun actualPlayerBufferHitAndCoverHeaderCannotProvePlayback() {
        val bytes = ByteArray(NasReadBuffer.BLOCK) { 7 }
        val changed = ByteArray(bytes.size) { 9 }
        val opened = AtomicInteger()
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val updated = opened.incrementAndGet() == 3
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).header("Content-Length", bytes.size.toString())
                .header("ETag", if (updated) "\"two\"" else "\"one\"")
                .header("Content-Type", "audio/mpeg").header("X-Litz-Cover-Route", "east")
                .header("X-Litz-Route", if (updated) "south" else "north")
                .body((if (updated) changed else bytes).toResponseBody()).build()
        }.build()
        val cache = NasReadBuffer()
        try {
            deliveryEvidence.select("1", "song", restart = true)
            repeat(3) { attempt ->
                val ticket = requireNotNull(deliveryEvidence.begin(Transfer.AUDIO, "song", "1"))
                val spec = DataSpec.Builder().setUri("https://north.invalid/rest/stream.view")
                    .setHttpMethod(DataSpec.HTTP_METHOD_POST).setHttpBody(byteArrayOf(1))
                    .setHttpRequestHeaders(mapOf("X-Litz-Gate" to "fixture")).setKey("nas-window/test")
                    .setCustomData(DeliveryStream(ticket, false)).build()
                val transferred = AtomicInteger()
                val http = OkHttpDataSource.Factory(network).createDataSource()
                http.addTransferListener(object : TransferListener {
                    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean,
                                                    bytesTransferred: Int) {
                        assertTrue(isNetwork)
                        transferred.addAndGet(bytesTransferred)
                    }
                })
                val buffered = NasBufferSource(DeliveryAudioSource(http), cache) {}
                val source = RelayAudioSource(buffered)
                try {
                    assertEquals(bytes.size.toLong(), source.open(spec))
                    // A cache hit still requires a fresh authorized open with a matching representation.
                    assertEquals(attempt + 1, opened.get())
                    fun header(name: String) = buffered.responseHeaders.entries
                        .single { it.key.equals(name, true) }.value.single()
                    assertEquals(if (attempt == 2) "\"two\"" else "\"one\"", header("ETag"))
                    assertEquals(bytes.size.toString(), header("Content-Length"))
                    assertEquals(listOf("audio/mpeg"), source.responseHeaders["Content-Type"])
                    assertNull(source.responseHeaders["X-Litz-Route"])
                    assertNull(source.responseHeaders["X-Litz-Cover-Route"])
                    assertNull(deliveryEvidence.actual(Transfer.AUDIO))
                    val result = ByteArray(bytes.size)
                    var done = 0
                    while (done < result.size) {
                        val count = source.read(result, done, result.size - done)
                        check(count > 0)
                        done += count
                    }
                    assertEquals(if (attempt == 1) 0 else bytes.size, transferred.get())
                    assertArrayEquals(if (attempt == 2) changed else bytes, result)
                    assertEquals(if (attempt == 2) bytes.size * 2 else bytes.size, cache.allocatedBytes())
                    if (attempt == 2) assertEquals("south", deliveryEvidence.actual(Transfer.AUDIO))
                    else assertEquals(if (attempt == 0) "north" else null, deliveryEvidence.actual(Transfer.AUDIO))
                    assertNull(deliveryEvidence.actual(Transfer.COVER))
                } finally { source.close() }
            }
        } finally {
            deliveryEvidence.select(null, null, restart = true)
            cache.release()
        }
    }

    @Test fun deliveryUsesSignedEdgeAndSeparatesMissingUnreadableAndRevoked(): Unit = runBlocking {
        val req = Seoul.deliveryCall(ServiceProfile.routes).request()
        assertEquals("https://test.invalid/pulse-edge/gateway/delivery", req.url.toString())
        assertEquals("GET", req.method)
        assertNotNull(req.header("X-Pulse-Sig"))
        assertNull(req.header("Authorization"))
        var code = 200
        var current = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body((if (code == 204) "" else delivery).toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val source = GatewayLink({ current }, delivery = true, evidence = DeliveryLedger()) {
            client.signedCall(PhoneIdentity.request(PhoneIdentity.EDGE, "/gateway/delivery"))
        }
        assertTrue(source.read() is GatewayDelivery)
        for ((status, expected) in listOf(204 to DeliveryIssue.EMPTY, 409 to DeliveryIssue.OLDER,
            404 to GatewayIssue.UNSUPPORTED, 503 to DeliveryIssue.UNREADABLE, 403 to GatewayIssue.UNVERIFIED,
            302 to GatewayIssue.INVALID)) {
            code = status
            assertEquals(expected, source.read())
        }
        code = 200
        current = false
        assertEquals(GatewayIssue.UNVERIFIED, source.read())
    }

    @Test fun signedDelivery503CannotReplayTheSameExchange() {
        val request = Seoul.deliveryCall(ServiceProfile.routes).request()
        val calls = AtomicInteger()
        // Run the production network guard against a synthetic terminal interceptor.
        // No socket is opened, even if the guard is accidentally removed.
        val guard = SignedExchange(request)
        val fixture = OkHttpClient.Builder().addInterceptor(guard).addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(503).header("Retry-After", "0").body("".toResponseBody()).build()
        }.build()
        fixture.newCall(request).execute().use {
            assertEquals(503, it.code)
            assertEquals("1", it.header("Retry-After"))
        }
        assertThrows(SignedExchangeRejected::class.java) {
            fixture.newCall(request).execute().close()
        }
        assertEquals(1, calls.get())
        val retry = Seoul.deliveryCall(ServiceProfile.routes).request()
        assertEquals(request.url, retry.url)
        assertNotEquals(request.header("X-Pulse-Nonce"), retry.header("X-Pulse-Nonce"))
        assertNotEquals(request.header("X-Pulse-Sig"), retry.header("X-Pulse-Sig"))
    }

    @Test fun lateGatewayAndMediaCannotPublishOrClearAnotherBinding() {
        var generation = 1L
        val ledger = DeliveryLedger { generation }
        val query = requireNotNull(ledger.startQuery(generation))
        ledger.select("1", "same")
        val old = ledger.capture()
        val audio = ledger.begin(Transfer.AUDIO, "same", "1")
        val save = ledger.begin(Transfer.SAVE)
        val book = ledger.begin(Transfer.BOOK)
        generation++
        ledger.select("2", "same")
        for (kind in Transfer.entries) {
            val active = requireNotNull(ledger.begin(kind, "same", "2"))
            ledger.record(active, "east", 100)
        }
        val active = requireNotNull(ledger.startQuery(generation))
        assertEquals(DeliveryIssue.OLDER, ledger.finishQuery(query, GatewayIssue.UNVERIFIED, true))
        assertNull(ledger.startQuery(generation - 1))
        ledger.record(audio, "north", 110)
        ledger.record(save, "north", 110)
        ledger.denied(book)
        assertNull(ledger.begin(Transfer.SAVE, scope = old))
        assertNull(ledger.begin(Transfer.COVER, "same", scope = old))
        for (kind in Transfer.entries) assertEquals("east", ledger.actual(kind, 120))
        assertTrue(ledger.finishQuery(active, DeliveryParser.parse(delivery), true) is GatewayDelivery)
        val older = requireNotNull(ledger.startQuery(generation))
        val newer = requireNotNull(ledger.startQuery(generation))
        assertEquals(DeliveryIssue.OLDER, ledger.finishQuery(older, GatewayIssue.UNVERIFIED, true))
        assertEquals("east", ledger.actual(Transfer.BOOK, 120))
        assertEquals(GatewayIssue.UNVERIFIED, ledger.finishQuery(newer, GatewayIssue.UNVERIFIED, true))
        for (kind in Transfer.entries) assertNull(ledger.actual(kind, 120))
    }

    @Test fun lateBookSuccessAndDenialCannotAffectNewBinding(): Unit = runBlocking {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        for (status in listOf(200, 401, 403)) {
            val binding = AtomicInteger(1)
            val ledger = DeliveryLedger { binding.get().toLong() }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val bytes = byteArrayOf(1, 2, 3)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                    .code(status).header("X-Litz-Book-Route", "north").body(bytes.toResponseBody()).build()
            }.build()
            val net = LibraryNet(client = client, evidence = ledger)
            val target = File.createTempFile("late-book-", ".part", dir)
            try {
                target.writeBytes(bytes)
                val ref = BlobId.identify(target)
                target.writeBytes(byteArrayOf())
                val pending = async(Dispatchers.IO) {
                    runCatching { net.download(ref, target, "下载", observe = true) }.exceptionOrNull()
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                binding.incrementAndGet()
                ledger.record(ledger.begin(Transfer.BOOK), "east", 10)
                ledger.record(ledger.begin(Transfer.SAVE), "east", 10)
                release.countDown()
                assertTrue(pending.await() is LibraryIssue)
                assertEquals(0L, target.length())
                assertEquals("east", ledger.actual(Transfer.BOOK, 20))
                assertEquals("east", ledger.actual(Transfer.SAVE, 20))
            } finally {
                release.countDown()
                target.delete()
            }
        }
    }

    @Test fun businessTabSurvivesOldGatewayAndManualRecovery() {
        val reads = AtomicInteger()
        val status = GatewaySource { GatewayParser.parse(raw) }
        val source = GatewaySource {
            when (reads.incrementAndGet()) {
                1 -> GatewayIssue.UNSUPPORTED
                2 -> DeliveryParser.parse(delivery)
                else -> GatewayIssue.UNVERIFIED
            }
        }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) { GatewayPanel(status, {}, delivery = source) }
            }
        }
        await("家庭 NAS")
        assertEquals(0, reads.get())
        ui.onNodeWithText("业务线路").performClick()
        await("旧网关尚未提供业务线路。可返回网关与容器。")
        ui.onNodeWithContentDescription("刷新业务线路").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("delivery-report").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("delivery-report").performScrollToNode(hasText("下次传输推荐 · 暂无"))
        ui.onNodeWithTag("delivery-report").performScrollToNode(hasText("故障切换", substring = true))
        ui.onNodeWithContentDescription("刷新业务线路").performClick()
        await("手机尚未通过验证")
        ui.onNodeWithTag("delivery-report").assertDoesNotExist()
        ui.onNodeWithText("网关与容器").performClick()
        await("家庭 NAS")
    }

    private fun gatewaySample(name: String, now: Long, captured: Long?, empty: Boolean = false): GatewayStatus {
        val report = JSONObject(raw).put("name", name).put("now", now)
        if (captured == null) report.put("snapshot", JSONObject.NULL)
        else {
            val snapshot = report.getJSONObject("snapshot").put("capturedAt", captured)
            if (empty) snapshot.put("total", 0).put("containers", JSONArray())
        }
        return GatewayParser.parse(report.toString())
    }

    private fun leaveGatewayTab() {
        ui.onNodeWithText("业务线路").performClick()
        await("尚无业务线路数据。网关和容器仍可单独查看。")
        ui.onNodeWithTag("gateway-report").assertDoesNotExist()
    }

    @Test fun gatewayDeadlinesRequireNewCollectionAndServerTimeForRenewal() {
        var elapsed = 500L
        val timing = GatewayTiming { elapsed }
        val initial = GatewayParser.parse(raw)
        assertTrue(timing.accept(initial))
        assertEquals(86_500L, timing.snapshotUntil)
        assertEquals(91_500L, timing.routesUntil)
        val earlier = gatewaySample("采集倒退", 1700000051L, 1700000044L)
        assertTrue(earlier.olderThan(initial))
        assertFalse(timing.accept(earlier))

        val unselected = GatewayParser.parse(JSONObject(raw).put("selected", "").toString())
        assertEquals(0L, unselected.remainingSeconds)
        assertTrue(timing.accept(unselected))
        assertTrue(timing.accept(initial))
        assertEquals(86_500L, timing.snapshotUntil)

        elapsed += 86_000L
        assertTrue(timing.accept(gatewaySample("同一服务器时间", 1700000050L, 1700000046L)))
        assertEquals(86_500L, timing.snapshotUntil)
        assertEquals(91_500L, timing.routesUntil)
        assertTrue(timing.accept(gatewaySample("同一采集", 1700000051L, 1700000046L)))
        assertEquals(86_500L, timing.snapshotUntil)
        assertEquals(elapsed + 91_000L, timing.routesUntil)

        val future = gatewaySample("采集超前", 1700000135L, 1700000190L)
        assertEquals(0L, future.remainingSeconds)
        assertTrue(timing.accept(future))
        elapsed += 1_000L
        assertTrue(timing.accept(gatewaySample("仅线路", 1700000136L, null)))
        val receipt = elapsed
        elapsed += 3_000L
        assertTrue(timing.accept(gatewaySample("本秒首次带采集", 1700000136L, 1700000135L)))
        assertEquals(receipt + 90_000L, timing.snapshotUntil)
        assertEquals(receipt + 91_000L, timing.routesUntil)
    }

    @Test fun gatewayTabReentryExpiresContainersAndRoutesFromFirstReceipt() {
        val start = 12_345L
        val elapsed = AtomicLong(start)
        val reads = AtomicInteger()
        val status = GatewaySource { reads.incrementAndGet(); GatewayParser.parse(raw) }
        val business = GatewaySource { DeliveryIssue.EMPTY }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    GatewayPanel(status, {}, delivery = business, elapsedRealtime = elapsed::get)
                }
            }
        }
        await("已连接")
        elapsed.set(start + 50_000L)
        ui.onNodeWithContentDescription("刷新网关状态").performClick()
        ui.waitUntil(5_000) { reads.get() == 2 }
        await("已连接")

        leaveGatewayTab()
        elapsed.set(start + 85_000L)
        ui.onNodeWithText("网关与容器").performClick()
        await("已连接")
        ui.onNodeWithText("快照过期").assertDoesNotExist()

        leaveGatewayTab()
        elapsed.set(start + 86_000L)
        // Inspect the first composed report too. An effect that corrects a live
        // label on the following frame would otherwise pass the final assertion.
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithText("网关与容器").performSemanticsAction(SemanticsActions.OnClick)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithText("已连接").assertDoesNotExist()
                ui.onAllNodesWithText("快照过期").fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        reveal(hasText("当前"))
        leaveGatewayTab()
        elapsed.set(start + 90_999L)
        ui.onNodeWithText("网关与容器").performClick()
        await("快照过期")
        reveal(hasText("当前"))
        leaveGatewayTab()
        elapsed.set(start + 91_000L)
        ui.onNodeWithText("网关与容器").performClick()
        await("上次记录")
        reveal(hasText("上次选用"))
        ui.onNodeWithText("已连接").assertDoesNotExist()
        assertEquals(6, reads.get())
    }

    @Test fun gatewayTabsRejectBothRegressionsKeepAgeThroughFailureAndResetOnNewSource() {
        val elapsed = AtomicLong(1000L)
        val next = AtomicReference<GatewayResult>(GatewayParser.parse(raw))
        val source = mutableStateOf(GatewaySource { next.get() })
        val business = GatewaySource { DeliveryIssue.EMPTY }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    GatewayPanel(source.value, {}, delivery = business, elapsedRealtime = elapsed::get)
                }
            }
        }
        await("家庭 NAS")
        for (older in listOf(
            gatewaySample("旧服务器", 1700000049L, 1700000045L),
            gatewaySample("旧采集", 1700000053L, 1700000044L),
        )) {
            leaveGatewayTab()
            next.set(older)
            ui.onNodeWithText("网关与容器").performClick()
            await("收到较早的快照，已忽略。请重新刷新。")
            ui.onNodeWithText(older.name).assertDoesNotExist()
            ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
            ui.onNodeWithTag("gateway-report").assertDoesNotExist()
        }
        fun refresh(reply: GatewayResult, label: String) {
            next.set(reply)
            ui.onNodeWithContentDescription("刷新网关状态").performClick()
            await(label)
        }
        refresh(GatewayIssue.OFFLINE, "暂时连不上网关")
        elapsed.addAndGet(86_000L)
        refresh(GatewayParser.parse(raw), "快照过期")
        ui.onNodeWithText("已连接").assertDoesNotExist()
        // The rejected now=53 must not have advanced the accepted now=50.
        refresh(gatewaySample("新报告", 1700000052L, 1700000051L), "新报告")
        ui.onNodeWithText("已连接").assertExists()
        refresh(GatewayParser.parse(raw), "收到较早的快照，保留上次记录。")
        ui.onNodeWithText("上次记录").assertExists()
        ui.onNodeWithText("新报告").assertExists()
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
        ui.runOnIdle {
            source.value = GatewaySource { gatewaySample("新绑定", 1700000049L, 1700000048L) }
        }
        await("新绑定")
        ui.onNodeWithText("已连接").assertExists()
        ui.onNodeWithText("新报告").assertDoesNotExist()
    }

    @Test fun gatewayTabsPreserveCollectionOrderWithoutSnapshotAndClearItOnRevocationOrDisable() {
        val next = AtomicReference<GatewayResult>(GatewayParser.parse(raw))
        val status = GatewaySource { next.get() }
        val business = GatewaySource { GatewayIssue.UNVERIFIED }
        val enabled = mutableStateOf(true)
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalParts provides if (enabled.value) setOf(Part.DEVICES) else emptySet()) {
                    Box(Modifier.fillMaxSize().systemBarsPadding()) { GatewayPanel(status, {}, delivery = business) }
                }
            }
        }
        await("家庭 NAS")
        fun refresh(reply: GatewayResult, label: String) {
            next.set(reply)
            ui.onNodeWithContentDescription("刷新网关状态").performClick()
            await(label)
        }
        refresh(gatewaySample("仅线路", 1700000051L, null), "仅线路")
        ui.onNodeWithText("已连接").assertExists()
        reveal(hasText("尚无容器快照", substring = true))
        ui.onNodeWithTag("gateway-report").performScrollToIndex(0)
        refresh(gatewaySample("更早采集", 1700000052L, 1700000044L), "收到较早的快照，保留上次记录。")
        ui.onNodeWithText("更早采集").assertDoesNotExist()
        refresh(gatewaySample("空清单", 1700000052L, 1700000051L, empty = true), "空清单")
        reveal(hasText("本次采集未发现容器。"))
        ui.onNodeWithText("业务线路").performClick()
        await("手机尚未通过验证")
        next.set(GatewayParser.parse(raw))
        ui.onNodeWithText("网关与容器").performClick()
        await("家庭 NAS")
        refresh(GatewayIssue.UNVERIFIED, "手机尚未通过验证")
        ui.onNodeWithTag("gateway-report").assertDoesNotExist()
        refresh(gatewaySample("重新授权", 1700000049L, 1700000048L), "重新授权")
        ui.runOnIdle { enabled.value = false }
        ui.onNodeWithText("飞牛网关").assertDoesNotExist()
        next.set(gatewaySample("重新启用", 1700000048L, 1700000047L))
        ui.runOnIdle { enabled.value = true }
        await("重新启用")
        ui.onNodeWithText("已连接").assertExists()
    }

    @Test fun gatewayTabExitDropsDialogAndCancelsRefreshBeforeUpdatingTiming() {
        val reads = AtomicInteger()
        val pending = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val status = GatewaySource {
            when (reads.incrementAndGet()) {
                1 -> GatewayParser.parse(raw)
                2 -> try {
                    pending.set(true)
                    awaitCancellation()
                } catch (_: CancellationException) {
                    cancelled.set(true)
                    gatewaySample("已取消", 1700000090L, 1700000089L)
                }
                else -> gatewaySample("返回后", 1700000051L, 1700000050L)
            }
        }
        val business = GatewaySource { DeliveryIssue.EMPTY }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) { GatewayPanel(status, {}, delivery = business) }
            }
        }
        await("家庭 NAS")
        val switchTab = checkNotNull(ui.onNodeWithText("业务线路")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.onNodeWithContentDescription("刷新网关状态").performClick()
        ui.waitUntil(5_000) { pending.get() }
        tap(hasText("books"))
        await("关闭详情")
        ui.runOnIdle { check(switchTab()) }
        await("尚无业务线路数据。网关和容器仍可单独查看。")
        ui.waitUntil(5_000) { cancelled.get() }
        ui.onNodeWithText("关闭详情").assertDoesNotExist()
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
        ui.onNodeWithText("网关与容器").performClick()
        await("返回后")
        ui.onNodeWithText("已取消").assertDoesNotExist()
        ui.onNodeWithText("关闭详情").assertDoesNotExist()
        assertEquals(3, reads.get())
    }

    @Test fun actualLibraryGetResignsOnlyFailedBlockAndVerifiesBeforeReporting(): Unit = runBlocking {
        val bytes = ByteArray(524288 + 37) { (it % 113).toByte() }
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val target = File.createTempFile("delivery-", ".part", dir)
        val requests = java.util.Collections.synchronizedList(mutableListOf<okhttp3.Request>())
        val status = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            requests.add(req)
            val first = req.url.encodedPath.endsWith("/0")
            val mode = status.get()
            val code = when {
                mode != 0 -> mode
                first -> 200
                requests.size == 2 -> 503
                requests.size == 3 -> throw IOException("temporary")
                else -> 200
            }
            if (mode == 299) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val reply = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (code in 201..299) 200 else code).header("X-Litz-Book-Route", if (first) "north" else "east")
                .header("X-Litz-Route", "north")
            if (code == 307) reply.header("Location", "https://east.invalid/other")
            if (code == 503) reply.header("Retry-After", "0")
            val body = when {
                first -> bytes.copyOf(524288)
                mode == 201 -> ByteArray(37)
                mode == 202 -> ByteArray(36)
                else -> bytes.copyOfRange(524288, bytes.size)
            }
            reply.body(body.toResponseBody()).build()
        }.build()
        val net = LibraryNet(client = client)
        try {
            target.writeBytes(bytes)
            val ref = BlobId.identify(target)
            target.writeBytes(byteArrayOf())
            net.download(ref, target, "书房", observe = true)
            assertArrayEquals(bytes, target.readBytes())
            assertEquals(listOf("0", "1", "1", "1"), requests.map { it.url.pathSegments.last() })
            assertEquals(4, requests.map { it.header("X-Pulse-Nonce") }.distinct().size)
            assertEquals(4, requests.map { it.header("X-Pulse-Sig") }.distinct().size)
            assertTrue(requests.all { r ->
                r.method == "GET" && r.url.host == "test.invalid" && r.url.query == null &&
                    r.url.encodedPath == "/pulse-edge/library/get/" + ref.id + "/" + r.url.pathSegments.last() &&
                    r.header("Authorization") == null && r.header("X-Pulse-Sig") != null
            })
            assertEquals("east", deliveryEvidence.actual(Transfer.BOOK))
            for (failure in listOf(400, 401, 403, 404, 408, 429, 307, 503, 202, 201)) {
                requests.clear()
                target.writeBytes(bytes.copyOf(524288))
                status.set(failure)
                val error = runCatching { net.download(ref, target, "恢复", observe = true) }.exceptionOrNull()
                if (failure >= 300) assertEquals(failure, (error as LibraryHttp).status)
                else assertTrue(error is LibraryIssue)
                assertEquals(if (failure == 503) 3 else 1, requests.size)
                assertTrue(requests.all { it.url.host == "test.invalid" && it.url.encodedPath.endsWith("/1") })
                assertNull(deliveryEvidence.actual(Transfer.BOOK))
                if (failure == 201) assertFalse(target.exists()) else assertEquals(524288L, target.length())
            }
            requests.clear()
            target.writeBytes(bytes.copyOf(524288))
            status.set(299)
            val job = launch(Dispatchers.IO) { net.download(ref, target, "取消", observe = true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            release.countDown()
            assertEquals(1, requests.size)
            assertEquals(524288L, target.length())
            assertNull(deliveryEvidence.actual(Transfer.BOOK))
            status.set(200)
            net.download(ref, target, "重试", observe = true)
            assertArrayEquals(bytes, target.readBytes())
            assertEquals("east", deliveryEvidence.actual(Transfer.BOOK))
        } finally {
            release.countDown()
            target.delete()
            deliveryEvidence.clear(Transfer.BOOK)
        }
    }

    private fun await(label: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    private fun reveal(match: SemanticsMatcher) {
        ui.onNodeWithTag("gateway-report").performScrollToNode(match)
        ui.onNode(match).assertIsDisplayed()
    }

    private fun tap(match: SemanticsMatcher) {
        reveal(match)
        ui.onNode(match).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { check(it()) }
    }

    private fun capture(name: String) {
        if (Build.VERSION.SDK_INT >= 37 && InstrumentationRegistry.getArguments().getString("sandbox") == "1") {
            ui.waitForIdle()
            captureMusicFrame(name)
        }
    }

    private val fleetNode = """
        {"id":1,"name":"山湖一号","online":true,"lastSeen":1700000000,"os":"Linux","uptime":90,
        "cpu":12.5,"memoryUsed":0,"memoryTotal":2048,"diskUsed":null,"diskTotal":null,
        "sent":0.75,"received":null}
    """.trimIndent()
    private val panelData = """{"version":1,"at":1700000001,"servers":[$fleetNode]}"""
    private val syntheticOrigin = """{"version":1,"origin":"http://100.64.0.1:8092"}"""
    private val nasData = """
        {"now":1700000001,"at":1700000000,"reading":[1700000000,0,42,null,0,7.5,0],
         "ram":{"usada":42,"total":100},"uptime":120,
         "disks":[{"ponto":"/vol1","presente":true,"usado":80,"total":100,"ro":false}],
         "docker":{"at":1700000000,"partial":true,"items":[
            {"state":"running","hot":false},{"state":"dead","hot":true}]},
         "groups":[{"url":"https://ignored.invalid/"}]}
    """.trimIndent()

    @Test fun onlinePanelParsingKeepsUnknownReadingsAndLimitsAddressAndShape() {
        val server = PanelParser.fleet(panelData).servers.single()
        assertEquals(0L, requireNotNull(server.memoryUsed))
        assertNull(server.diskTotal)
        assertNull(server.received)
        assertEquals(0.75, requireNotNull(server.sent), 0.0)
        for (bad in listOf(
            panelData.replace("12.5", "101"), panelData.replace("12.5", "\"12.5\""),
            panelData.replace("1700000000", "false"), panelData.replace("\"os\":\"Linux\",", ""),
            panelData.replace(fleetNode, "$fleetNode,$fleetNode"), panelData + panelData,
            panelData.replace("\"id\":1", "\"id\":1,\"id\":2"),
            panelData.replace("1700000000", "253402300800"),
            panelData.replace("1700000000", "1699999880"),
            panelData.replace("1700000000", "1700000032"),
            panelData.replace("1700000000", "null"),
            panelData.replace("2048", "9223372036854775808"),
            panelData.replace("0.75", "-0.5"), panelData.replace("0.75", "1e999"),
        )) assertTrue(runCatching { PanelParser.fleet(bad) }.isFailure)
        val origin = PanelParser.origin(syntheticOrigin)
        assertEquals("http://100.64.0.1:8092/", origin.root)
        for (bad in listOf("100.63.0.1", "100.128.0.1", "100.64.256.1", "100.64.0.01",
            "100.64.0.1@outside.invalid", "100.64.0.1.invalid", "127.0.0.1", "[::1]"))
            assertTrue(runCatching { PanelParser.origin(syntheticOrigin.replace("100.64.0.1", bad)) }.isFailure)
        for (suffix in listOf("8093", "8092/", "8092?q", "8092/#frag", "8092/../api", "8092%2f"))
            assertTrue(runCatching { PanelParser.origin(syntheticOrigin.replace("8092", suffix)) }.isFailure)
        val report = PanelParser.nas(nasData)
        assertEquals(0.0, requireNotNull(report.cpu), 0.0)
        assertNull(report.temperature)
        assertEquals(7.5, requireNotNull(report.received), 0.0)
        assertNull(PanelParser.nas(nasData.replace("1700000001", "1700000031")).cpu)
        assertNull(PanelParser.nas(nasData.replace("[1700000000,", "[1699999999,")).received)
        assertEquals("存储空间 1", report.disks.single().label)
        val summary = requireNotNull(report.docker)
        assertTrue(summary.partial)
        assertEquals(1, summary.alerts)
        assertEquals(1, summary.running)
        assertEquals(2, summary.total)
    }

    @Test fun onlinePanelsKeepSignedRequestsSeparateAndRejectLateData(): Unit = runBlocking {
        val active = AtomicBoolean(true)
        var code = 200
        var invalidate = false
        val edge = AtomicInteger()
        val local = AtomicInteger()
        val signedRequest = AtomicReference<okhttp3.Request>()
        val nasRequest = AtomicReference<okhttp3.Request>()
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val raw = if (request.url.isHttps) {
                edge.incrementAndGet()
                signedRequest.set(request)
                if (invalidate) active.set(false)
                syntheticOrigin
            } else {
                local.incrementAndGet()
                nasRequest.set(request)
                nasData
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val source = OnlinePanelLink(OnlinePanel.LOGAN, { active.get() }, {
            fake.newCall(Seoul.panelCall(ServiceProfile.routes, OnlinePanel.LOGAN).request())
        }, { active.get() }) { origin -> fake.newCall(OnlinePanelLink.nasRequest(origin)) }
        assertTrue(source.read() is LoganReport)
        assertEquals(1, local.get())
        val signed = requireNotNull(signedRequest.get())
        assertEquals("https://test.invalid/pulse-edge/gateway/panels/logan", signed.url.toString())
        assertNotNull(signed.header("X-Pulse-Sig"))
        val direct = requireNotNull(nasRequest.get())
        assertEquals("GET", direct.method)
        assertEquals("http://100.64.0.1:8092/api/nas?period=1h", direct.url.toString())
        assertNull(direct.header("Authorization"))
        assertNull(direct.header("Cookie"))
        assertFalse(direct.headers.names().any { it.startsWith("X-Pulse-", ignoreCase = true) })
        assertTrue(source.website() is LoganOrigin)
        assertEquals(2, edge.get())
        code = 404
        assertEquals(PanelIssue.UNCONFIGURED, source.read())
        code = 403
        assertEquals(PanelIssue.ACCESS, source.read())
        assertEquals(PanelIssue.ACCESS, source.website())
        code = 200
        invalidate = true
        assertEquals(PanelIssue.ACCESS, source.read())
        assertEquals(1, local.get())
        assertEquals(PanelIssue.ACCESS, source.website())
        assertEquals(6, edge.get())
    }

    @Test fun onlinePanelRejectsRedirectsOversizeAndRevocationDuringNasRead(): Unit = runBlocking {
        val active = AtomicBoolean(true)
        val signed = Seoul.panelCall(ServiceProfile.routes, OnlinePanel.FLEET).request()
        assertEquals("https://test.invalid/pulse-edge/gateway/panels/fleet", signed.url.toString())
        val directReads = AtomicInteger()
        var responseCode = 302
        var grant = syntheticOrigin
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val raw = if (request.url.isHttps) grant else {
                directReads.incrementAndGet()
                active.set(false)
                nasData
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(responseCode).header("Location", "https://ignored.invalid/")
                .body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val source = OnlinePanelLink(OnlinePanel.LOGAN, { active.get() }, {
            fake.newCall(Seoul.panelCall(ServiceProfile.routes, OnlinePanel.LOGAN).request())
        }) { origin -> fake.newCall(OnlinePanelLink.nasRequest(origin)) }
        assertEquals(PanelIssue.INVALID, source.read())
        responseCode = 200
        grant = syntheticOrigin + " ".repeat(4096)
        assertEquals(PanelIssue.INVALID, source.read())
        grant = syntheticOrigin.replace("100.64.0.1", "127.0.0.1")
        assertEquals(PanelIssue.INVALID, source.read())
        assertEquals(0, directReads.get())
        grant = syntheticOrigin
        assertEquals(PanelIssue.ACCESS, source.read())
        assertEquals(1, directReads.get())
    }

    @Test fun libraryPanelsFollowDeviceModuleEvenWhenDevicesAreDocked() {
        val enabled = mutableStateOf(true)
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(
                    LocalParts provides if (enabled.value) setOf(Part.DEVICES) else emptySet(),
                    LocalDock provides listOf(Destination.DEVICES, Destination.LIBRARY),
                ) {
                    Workspace(SettingsState(localOnly = true, loaded = true), PulseUi(), {}, library = true)
                }
            }
        }
        for (type in listOf("fleet", "logan")) {
            ui.onNodeWithTag("library-list").performScrollToNode(hasTestTag("library-$type"))
            ui.onNodeWithTag("library-$type").performClick()
            await("先连接已授权的 Litz 设备")
            ui.onNodeWithTag("online-$type").assertIsDisplayed()
            ui.onNodeWithContentDescription("刷新面板").assertDoesNotExist()
            ui.onNodeWithContentDescription("返回工具组").performClick()
        }
        ui.runOnIdle { enabled.value = false }
        ui.onNodeWithTag("library-fleet").assertDoesNotExist()
        ui.onNodeWithTag("library-logan").assertDoesNotExist()
    }

    @Test fun panelSourceAndDeviceChangesClearSnapshotsAndCancelInFlightRequests() {
        val active = mutableStateOf(true)
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val source = mutableStateOf<OnlinePanelSource>(OnlinePanelSource { PanelParser.fleet(panelData) })
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalParts provides if (active.value) setOf(Part.DEVICES) else emptySet()) {
                    OnlinePanelPage(OnlinePanel.FLEET, source.value, {}, {})
                }
            }
        }
        await("山湖一号")
        ui.runOnIdle {
            source.value = OnlinePanelSource {
                started.set(true)
                try { awaitCancellation() } finally { cancelled.set(true) }
            }
        }
        ui.waitUntil(5_000) { started.get() }
        ui.onNodeWithText("山湖一号").assertDoesNotExist()
        ui.runOnIdle { active.value = false }
        ui.waitUntil(5_000) { cancelled.get() }
        ui.onNodeWithTag("online-fleet").assertDoesNotExist()
    }

    @Test fun parserPreservesUnsignedCountersMissingMetricsPartialAndServerTime() {
        val page = GatewayParser.parse(raw.replace("12000", "18446744073709551615"))
        assertEquals("home", page.current?.id)
        assertEquals(86L, page.remainingSeconds)
        val snap = requireNotNull(page.snapshot)
        assertEquals(125.5, requireNotNull(snap.containers.first().cpu), 0.0)
        assertEquals(ULong.MAX_VALUE, snap.containers.first().tx)
        assertEquals(0uL, snap.containers.first().rx)
        assertNull(snap.containers[2].memory)
        assertNull(snap.containers[2].cpu)
        assertEquals(listOf("books", "notes"), snap.containers.filter { it.warning }.map { it.name })
        assertTrue(requireNotNull(GatewayParser.parse(raw.replace("\"total\":4", "\"total\":10")).snapshot).partial)
        assertEquals(0L, GatewayParser.parse(raw.replace("1700000050", "1700000136")).remainingSeconds)
        assertEquals(0L, GatewayParser.parse(raw.replace("\"selected\":\"home\"", "\"selected\":\"\"")).remainingSeconds)
        assertEquals(0L, GatewayParser.parse(raw.replace("\"stale\":false", "\"stale\":true")).remainingSeconds)
        val empty = JSONObject(raw).put("snapshot", JSONObject.NULL)
        assertNull(GatewayParser.parse(empty.toString()).snapshot)
        empty.put("snapshot", JSONObject().put("capturedAt", 2).put("partial", false)
            .put("total", 0).put("containers", JSONArray()))
        assertEquals(0, GatewayParser.parse(empty.toString()).snapshot?.containers?.size)
    }

    @Test fun parserRejectsDuplicatesBadTypesBadRangesAndExcessRows() {
        fun inventory(count: Int): String {
            val obj = JSONObject(raw)
            val rows = JSONArray()
            repeat(count) { rows.put(JSONObject().put("name", "service-" + it).put("state", "running")) }
            obj.getJSONObject("snapshot").put("total", count).put("containers", rows)
            return obj.toString()
        }
        assertEquals(256, GatewayParser.parse(inventory(256)).snapshot?.containers?.size)
        for (invalid in listOf(
            inventory(257), raw + raw, raw.replace("125.5", "-1.0"), raw.replace("125.5", "\"125.5\""),
            raw.replace("\"stale\":false", "\"stale\":false,\"stale\":true"),
            raw.replace("\"lossPercent\":100", "\"lossPercent\":101"), raw.replace("\"id\":\"a\"", "\"id\":\"home\""),
            raw.replace("\"books\"", "\"photos\""), raw.replace("photos", "../photos"),
            raw.replace("\"rx\":0", "\"rx\":-1"), raw.replace("\"lastSeen\":0,", ""),
            raw.replace("\"online\":true", "\"online\":1"), raw.replace("\"selected\":\"home\"", "\"selected\":\"missing\"")
        )) assertTrue(runCatching { GatewayParser.parse(invalid) }.isFailure)
    }

    @Test fun onlySignedGetAndCurrentBindingCanReturnAStatus(): Unit = runBlocking {
        val signed = Seoul.gatewayCall(ServiceProfile.routes).request()
        assertEquals("GET", signed.method)
        assertEquals("https://test.invalid/pulse-edge/gateway/status", signed.url.toString())
        assertNull(signed.header("Authorization"))
        assertNull(signed.header("Cookie"))
        assertNotNull(signed.header("X-Pulse-Sig"))
        assertNotEquals(signed.header("X-Pulse-Nonce"),
            Seoul.gatewayCall(ServiceProfile.routes).request().header("X-Pulse-Nonce"))
        val valid = AtomicBoolean(false)
        val hits = AtomicInteger()
        var code = 200
        var content = raw
        var switch = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            hits.incrementAndGet()
            if (switch) valid.set(false)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body(content.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val link = GatewayLink({ valid.get() }) { client.newCall(signed) }
        assertEquals(GatewayIssue.UNVERIFIED, link.read())
        assertEquals(0, hits.get())
        valid.set(true)
        assertTrue(link.read() is GatewayStatus)
        switch = true
        assertEquals(GatewayIssue.UNVERIFIED, link.read())
        switch = false
        valid.set(true)
        content = " ".repeat(256 * 1024 + 1)
        assertEquals(GatewayIssue.INVALID, link.read())
        content = "private response"
        for ((http, issue) in listOf(401 to GatewayIssue.UNVERIFIED, 403 to GatewayIssue.UNVERIFIED,
            404 to GatewayIssue.UNSUPPORTED, 503 to GatewayIssue.DISABLED, 502 to GatewayIssue.OFFLINE,
            307 to GatewayIssue.INVALID)) {
            code = http
            assertEquals(issue, link.read())
        }
    }

    @Test fun changingSourceAndDisablingDevicesCancelPendingReads() {
        val sent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val call = OkHttpClient.Builder().addInterceptor { chain ->
            sent.countDown()
            release.await(10, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build().newCall(Seoul.gatewayCall(ServiceProfile.routes).request())
        val source = mutableStateOf<GatewaySource>(GatewayLink({ true }) { call })
        val enabled = mutableStateOf(true)
        ui.setContent {
            ChajianTheme {
                CompositionLocalProvider(LocalParts provides if (enabled.value) setOf(Part.DEVICES) else emptySet()) {
                    GatewayPanel(source.value, {})
                }
            }
        }
        try {
            ui.waitUntil(10_000) { sent.count == 0L }
            ui.runOnIdle { source.value = GatewaySource { GatewayIssue.UNSUPPORTED } }
            await("服务器尚未提供网关状态")
            ui.waitUntil(5_000) { call.isCanceled() }
        } finally {
            release.countDown()
        }
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
        val started = AtomicBoolean()
        val cancelled = AtomicBoolean()
        ui.runOnIdle {
            source.value = GatewaySource {
                started.set(true)
                try { awaitCancellation() } finally { cancelled.set(true) }
            }
        }
        ui.waitUntil(5_000) { started.get() }
        ui.runOnIdle { enabled.value = false }
        ui.waitUntil(5_000) { cancelled.get() }
        ui.onNodeWithText("飞牛网关").assertDoesNotExist()
    }

    @Test fun localDevicesEntryExplainsVerificationWithoutStartingARequest() {
        val target = mutableStateOf(Destination.DEVICES)
        val local = SettingsState(localOnly = true, loaded = true)
        ui.setContent {
            ChajianTheme {
                when (target.value) {
                    Destination.DEVICES -> Monitors(local, PulseUi(), { target.value = it }, {}, {})
                    Destination.NAS -> NasDesk(local) { target.value = it }
                    else -> GatewayDesk(local) { target.value = Destination.CONNECTION }
                }
            }
        }
        ui.onNodeWithText("飞牛网关").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.GATEWAY, target.value) }
        await("手机尚未通过验证")
        ui.onNodeWithContentDescription("刷新网关状态").assertDoesNotExist()
        ui.runOnIdle { target.value = Destination.DEVICES }
        ui.onNodeWithText("飞牛 NAS").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.NAS, target.value) }
        ui.onNodeWithText("线路与容器").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Destination.GATEWAY, target.value) }
        await("手机尚未通过验证")
        ui.onNodeWithContentDescription("刷新网关状态").assertDoesNotExist()
        ui.onNodeWithText("打开账号设置").performClick()
        ui.runOnIdle { assertEquals(Destination.CONNECTION, target.value) }
    }

    @Test fun deviceDetailSeparatesLegacyMissingResourcesFromKnownZeros() {
        val legacy =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":10,"memory":20}}}"""
            )
        val zeros =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":0,"memory":0,"cores":0,"memory_gb":0,"disk":0,"disk_gb":0,"uptime":0}}}"""
            )
        val receipt = android.os.SystemClock.elapsedRealtime()
        val current = mutableStateOf(legacy.copy(receivedElapsed = receipt))
        ui.setContent {
            ChajianTheme {
                DeviceDetail(
                    SettingsState(fleet = current.value, loaded = true),
                    "seoul",
                    {},
                    ui = PulseUi(fresh = true),
                )
            }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("device-detail")).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("在线", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("采样已过期", substring = true).fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("device-detail").performScrollToNode(hasText("资源明细"))
        ui.onNodeWithText("处理器").assertExists()
        ui.onNodeWithText("持续运行").performScrollTo().assertIsDisplayed()
        assertTrue(ui.onAllNodesWithText("未提供").fetchSemanticsNodes().size == 3)
        assertTrue(
            ui.onAllNodesWithText("20.0% · 总量未提供").fetchSemanticsNodes().size == 1
        )
        for (fake in listOf("0 核", "0.00 / 0.00 GiB", "0.0 / 0.0 GiB", "0 天 0 小时 0 分钟")) {
            ui.onNodeWithText(fake).assertDoesNotExist()
        }

        ui.runOnIdle { current.value = zeros.copy(receivedElapsed = receipt) }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("0 核").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("0 核").assertExists()
        ui.onNodeWithText("0.00 / 0.00 GiB").assertExists()
        ui.onNodeWithText("0.0 / 0.0 GiB").assertExists()
        ui.onNodeWithText("0 天 0 小时 0 分钟").assertExists()
        assertTrue(
            ui.onAllNodesWithText("未提供").fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            ui.onAllNodesWithText("总量未提供", substring = true).fetchSemanticsNodes().isEmpty()
        )
    }

    @Test fun deviceDetailDistinguishesMeasuredTotalsFromExpiredCache() {
        val shared = InstrumentationRegistry.getInstrumentation().context.assets
            .open("monitor-sample.json").bufferedReader().use { JSONObject(it.readText()) }
        val fleet = Fleet.parse(shared.getJSONObject("phone").toString())
            .copy(receivedElapsed = android.os.SystemClock.elapsedRealtime())
        val prior = FleetWrites.failedReceipt.value
        val settings = SettingsState(fleet = fleet, loaded = true, fleetAuthEpoch = 1234)
        ui.setContent {
            ChajianTheme {
                DeviceDetail(settings, "seoul", {}, ui = PulseUi())
            }
        }
        val detail = ui.onNodeWithTag("device-detail")
        for (text in listOf("37.5%", "主机流量", "北京时间自 01-01 00:00:00 起统计",
                "2.0 GiB", "0.0 B", "8.0 GiB", "1.0 MiB")) {
            detail.performScrollToNode(hasText(text))
            ui.onNodeWithText(text).assertIsDisplayed()
        }
        try {
            ui.runOnIdle {
                FleetWrites.failedReceipt.value = FleetFailure(settings.fleetAuthEpoch, 0L, Part.deviceRevision.value,
                    fleet.now, fleet.receivedElapsed, "测试断网")
            }
            val warning = "刷新失败，以下为上次采样。"
            detail.performScrollToNode(hasText(warning))
            ui.onNodeWithText(warning).assertIsDisplayed()
        } finally {
            FleetWrites.failedReceipt.value = prior
        }
    }

    @Test fun monitorsAndWorkspaceUseServerClockInsteadOfDeviceWallClock() {
        fun snapshot(cpu: Int) =
            Fleet.parse(
                """{"now":1000,"nodes":{"seoul":{"seen":995,"cpu":$cpu,"memory":20}}}"""
            )
        val fleet = snapshot(10)
        val page = mutableStateOf(0)
        // A card advanced the shared receipt in manual mode while the old page was away.
        val status = PulseUi(fresh = false, fleetError = "上次页面请求失败")
        val received = android.os.SystemClock.elapsedRealtime()
        val current = mutableStateOf(SettingsState(
            fleet = fleet.copy(receivedElapsed = received), loaded = true,
        ))
        ui.setContent {
            ChajianTheme {
                if (page.value == 0) {
                    Monitors(
                        current.value,
                        status,
                        {},
                        {},
                        {},
                    )
                } else {
                    CompositionLocalProvider(LocalParts provides setOf(Part.DEVICES)) {
                        Workspace(
                            current.value,
                            status,
                            {},
                        )
                    }
                }
            }
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设备总览").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().size >= 2)
        assertTrue(ui.onAllNodesWithText("采样已过期").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithText("上次记录").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithText("上次页面请求失败", substring = true).assertDoesNotExist()

        ui.runOnIdle { page.value = 1 }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("home-date").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        ui.onNodeWithTag("home-date").assertIsDisplayed()
        ui.onNodeWithText("主机负载", substring = true).assertDoesNotExist()
        ui.onNodeWithText("台在线", substring = true).assertDoesNotExist()
        ui.onNodeWithText("10%", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("home-load-alert").assertDoesNotExist()

        ui.runOnIdle {
            current.value = current.value.copy(fleet = snapshot(99).copy(receivedElapsed = received))
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("home-load-alert").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("home-load-alert").assertIsDisplayed()
        ui.onNodeWithText("CPU 99%", substring = true).assertIsDisplayed()

        ui.runOnIdle {
            current.value = current.value.copy(fleet = snapshot(99).copy(
                receivedElapsed = (android.os.SystemClock.elapsedRealtime() - 61_000L).coerceAtLeast(0L),
            ))
        }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("home-load-alert").fetchSemanticsNodes().isEmpty()
        }
        ui.onNodeWithTag("home-date").assertIsDisplayed()
        ui.onNodeWithText("99%", substring = true).assertDoesNotExist()
        ui.onNodeWithText("主机负载", substring = true).assertDoesNotExist()
        ui.onNodeWithText("台在线", substring = true).assertDoesNotExist()

        ui.runOnIdle { page.value = 0 }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("设备总览").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("上次记录").fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("在线").fetchSemanticsNodes().size == 1)
    }

    @Test fun gatewayOverviewFiltersDetailsSearchAndManualRefresh() {
        val reads = AtomicInteger()
        val source = GatewaySource {
            if (reads.incrementAndGet() == 1) GatewayParser.parse(raw) else GatewayIssue.OFFLINE
        }
        ui.setContent {
            ChajianTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) { GatewayPanel(source, {}) }
            }
        }
        await("家庭 NAS")
        ui.onNodeWithText("自动选路").assertIsDisplayed()
        ui.onNodeWithText("当前").assertIsDisplayed()
        ui.onNodeWithText("42 ms  ·  丢包 0.5%").assertIsDisplayed()
        capture("gateway-overview")
        reveal(hasText("CPU  125.5%"))
        tap(hasText("需关注") and hasClickAction())
        reveal(hasText("books"))
        ui.onNodeWithText("photos").assertDoesNotExist()
        tap(hasText("books"))
        await("关闭详情")
        ui.onNodeWithText("512 MiB").assertExists()
        ui.onNodeWithText("1 MiB").assertExists()
        ui.onNodeWithText("2 KiB").assertExists()
        capture("gateway-container")
        ui.onNodeWithText("关闭详情").performClick()
        tap(hasContentDescription("搜索容器"))
        ui.onNodeWithTag("gateway-query").performTextInput("NOTE")
        reveal(hasText("notes"))
        ui.onNodeWithText("books").assertDoesNotExist()
        tap(hasContentDescription("关闭容器搜索"))
        assertEquals(1, reads.get())
        ui.onNodeWithContentDescription("刷新网关状态").performSemanticsAction(SemanticsActions.OnClick)
        await("暂时连不上网关")
        assertEquals(2, reads.get())
        ui.onNodeWithText("家庭 NAS").assertDoesNotExist()
    }

    @Test fun partialAndExpiredReportsRemainExplicitAtLargeFontScale() {
        val obj = JSONObject(raw).put("selected", "").put("stale", true)
        val routes = obj.getJSONArray("routes")
        repeat(routes.length()) { routes.getJSONObject(it).put("online", false).put("rttMs", 0) }
        obj.getJSONObject("snapshot").put("total", 12)
        val source = GatewaySource { GatewayParser.parse(obj.toString()) }
        ui.setContent {
            ChajianTheme {
                BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
                    CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / 320f, 1.45f)) {
                        GatewayPanel(source, {})
                    }
                }
            }
        }
        await("线路离线")
        ui.onNodeWithText("快照已过期", substring = true).assertIsDisplayed()
        ui.onNodeWithText("上报不完整", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("刷新网关状态").assertIsDisplayed()
        capture("gateway-partial")
        reveal(hasText("backup") and hasText("CPU  —"))
    }
}
