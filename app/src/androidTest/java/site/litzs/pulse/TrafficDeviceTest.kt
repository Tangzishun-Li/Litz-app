package site.litzs.pulse

import android.content.ClipboardManager
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

internal fun syntheticOwned(now: Long): List<OwnedNode> {
    val zone = ZoneId.of("Asia/Shanghai")
    val day = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    val start = day.atStartOfDay(zone).toEpochSecond()
    val mib = 1024L * 1024
    return listOf(
        OwnedNode("coast", "海岸一号", maxOf(start, now - 18), day.toString(), 3584 * mib, 15872 * mib,
            67584 * mib, 315392 * mib, 2 * mib, 642L * 1024, 3),
        OwnedNode("grove", "林间二号", maxOf(start, now - 125), day.toString(), 840 * mib, 6912 * mib),
    )
}

internal suspend fun seedOwnedTraffic(c: android.content.Context): OwnedSnapshot {
    check(PhoneIdentity.HUB == "https://test.invalid/pulse" && Build.HARDWARE in setOf("ranchu", "goldfish"))
    val payload = ownedJson(syntheticOwned(System.currentTimeMillis() / 1000)).toString()
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture")
            .code(200).body(payload.toResponseBody()).build()
    }.build()
    try {
        OwnedTraffic.refresh(c, OwnedTraffic.load(c).owner, client)
        return OwnedTraffic.state.value.also { check(it.nodes.size == 2 && !it.failed) }
    } finally {
        client.dispatcher.executorService.shutdown()
    }
}

class TrafficDeviceTest {
    private val c = InstrumentationRegistry.getInstrumentation().targetContext
    private val vault = TrafficVault(c)
    private val secret = "test-url-never-print-this"
    private val link = "https://example.invalid/client?token=" + secret
    private val gib = 1024L * 1024 * 1024
    private val now
        get() = System.currentTimeMillis() / 1000

    private val safe
        get() =
            InstrumentationRegistry.getArguments().getString("sandbox") == "1" &&
                Build.HARDWARE in setOf("goldfish", "ranchu") &&
                vault.load().all { it.address.startsWith("https://example.invalid/") }

    @Test fun ownedProtocolRejectsInvalidAndAmbiguousRowsIndependently() {
        val tick = Instant.parse("2026-03-01T16:13:00Z").epochSecond
        val (a, b) = syntheticOwned(tick)
        fun envelope(vararg rows: JSONObject) = JSONObject().put("version", 1)
            .put("nodes", org.json.JSONArray(rows.toList()))
        assertEquals(listOf(a, b), parseOwned(ownedJson(listOf(a, b)), tick))
        assertEquals(emptyList<OwnedNode>(), parseOwned(envelope(), tick))
        assertEquals(listOf(b), parseOwned(envelope(a.json(), a.json(), b.json()), tick))
        for ((key, value) in listOf(
            "at" to tick + 1, "day" to "2026-03-01", "upload" to -1, "download" to "4",
            "upload" to 1.75, "label" to "https://example.invalid/", "id" to "Bad",
            "label" to "hidden\u202ename", "id" to "a".repeat(33), "day" to JSONObject.NULL,
        )) assertEquals(listOf(b), parseOwned(envelope(a.json().put(key, value), b.json()), tick))
        val stripped = parseOwned(envelope(b.json().put("users", -1).put("rx", "3").put("link", link)), tick)
        assertEquals(listOf(b), stripped)
        assertFalse(ownedJson(stripped).toString().contains(secret))
        assertTrue(runCatching { parseOwned(envelope(a.json()).put("version", "1"), tick) }.isFailure)
        assertTrue(runCatching { parseOwned(envelope(a.json()).put("version", 2), tick) }.isFailure)
        assertTrue(runCatching { parseOwned(ownedJson(List(9) { a.copy(id = "n" + it) }), tick) }.isFailure)
    }

    @Test fun ownedSignedQueriesAreIsolatedBoundedAndCancelled(): Unit = runBlocking {
        if (!safe) return@runBlocking
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val prior = vault.load()
        val plan = RefreshPlan.TRAFFIC
        val rule = plan.clock(c)
        val detached = plan.detached(c)
        val start = CountDownLatch(1)
        val release = CountDownLatch(1)
        var slow = false
        var code = 200
        var reply = ownedJson(syntheticOwned(now)).toString()
        var executed = 0
        var signed = false
        var slowCall: okhttp3.Call? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            executed++
            val r = chain.request()
            signed = r.method == "GET" && r.url.toString() == PhoneIdentity.EDGE + "/traffic/owned" &&
                r.body == null && r.header("X-Pulse-Sig") != null && r.header("Cookie") == null &&
                r.header("Authorization") == null
            if (slow) {
                slowCall = chain.call()
                start.countDown()
                release.await(12, TimeUnit.SECONDS)
            }
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body(reply.toResponseBody()).build()
        }.build()
        try {
            val owner = OwnedTraffic.load(c).owner
            assertTrue(owner.isNotEmpty())
            OwnedTraffic.refresh(c, "another-scope", client)
            assertEquals(0, executed)
            plan.set(c, 0)
            vault.save(emptyList())
            OwnedTraffic.refresh(c, owner, client)
            assertTrue(signed)
            val first = OwnedTraffic.state.value.nodes
            assertEquals(2, first.size)
            assertTrue(plan.installed(c))
            assertFalse(TrafficStore.installed(c))
            assertFalse(plan.accept(c, androidx.work.Data.EMPTY))
            plan.set(c, 60)
            assertTrue(plan.accept(c, androidx.work.Data.EMPTY))
            assertTrue(WorkManager.getInstance(c).getWorkInfosForUniqueWork(plan.work)
                .get(8, TimeUnit.SECONDS).any { !it.state.isFinished })
            val encrypted = File(c.noBackupFilesDir, "litz-private-owned-traffic-v1.bin").readBytes()
            assertFalse(encrypted.decodeToString().contains(first.first().label))
            OwnedTraffic.stop(c)
            assertEquals(first, OwnedTraffic.load(c).nodes)
            reply = " ".repeat(32769) + ownedJson(first)
            OwnedTraffic.refresh(c, owner, client)
            assertTrue(OwnedTraffic.state.value.failed)
            assertEquals(first, OwnedTraffic.state.value.nodes)
            val key = TrafficStore.save(c, null, "测试套餐", link, TrafficRoute.PHONE, 0)
            code = 404
            OwnedTraffic.refresh(c, owner, client)
            assertTrue(OwnedTraffic.state.value.nodes.isEmpty())
            assertFalse(OwnedTraffic.installed(c))
            assertEquals(key, vault.load().single().line.id)
            assertTrue(plan.installed(c))
            code = 200
            reply = ownedJson(first).toString()
            slow = true
            val running = launch(Dispatchers.IO) { OwnedTraffic.refresh(c, owner, client) }
            assertTrue(start.await(8, TimeUnit.SECONDS))
            try {
                assertTrue(OwnedTraffic.state.value.loading)
                OwnedTraffic.refresh(c, owner, client)
                assertEquals(4, executed)
                Part.TRAFFIC.change(c, false)
                assertTrue(slowCall?.isCanceled() == true)
                assertTrue(OwnedTraffic.state.value.owner.isEmpty())
                OwnedTraffic.refresh(c, owner, client)
                assertEquals(4, executed)
            } finally {
                release.countDown()
            }
            running.join()
            Part.TRAFFIC.change(c, true)
            assertTrue(OwnedTraffic.load(c).nodes.isEmpty())
            assertEquals(key, vault.load().single().line.id)
        } finally {
            release.countDown()
            client.dispatcher.executorService.shutdown()
            OwnedTraffic.stop(c, forget = true)
            vault.save(prior)
            if (!Part.TRAFFIC.enabled(c)) Part.TRAFFIC.change(c, true)
            TrafficStore.load(c)
            plan.save(c, rule, detached)
        }
    }

    @Test
    fun routesAndSignature(): Unit = runBlocking {
        if (!safe) return@runBlocking
        val pairing = SettingsRepository(c).current().pairing
        assertNotNull(pairing)
        val paths = mutableListOf<String>()
        var directCode = 200
        var hasHeader = true
        var allowRelay = true
        var proof = false
        val engine =
            OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor { chain ->
                    val request = chain.request()
                    val relay =
                        request.url.host ==
                            PhoneIdentity.EDGE.substringAfter("://").substringBefore("/")
                    paths.add(if (relay) "seoul" else "phone")
                    val code = if (relay) 200 else directCode
                    val response =
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(code)
                            .message("fixture")
                    if (relay) {
                        val stream = okio.Buffer()
                        request.body!!.writeTo(stream)
                        val payload = JSONObject(stream.readUtf8())
                        proof =
                            request.method == "POST" &&
                                request.url.encodedPath.endsWith("/traffic/query") &&
                                !request.url.toString().contains(secret) &&
                                request.header("X-Pulse-Sig") != null &&
                                payload.length() == 1 &&
                                payload.optString("url") == link
                        response.body(
                            """{"status":"ok","usage":{"upload":1,"download":3,"total":21,"expire":0}}"""
                                .toResponseBody()
                        )
                    } else {
                        if (hasHeader)
                            response.header(
                                "Subscription-Userinfo",
                                "upload=1; download=3; total=18; expire=0",
                            )
                        if (directCode == 302)
                            response.header("Location", "https://unrelated.invalid/other")
                        response.body("sensitive list is never part of the result".toResponseBody())
                    }
                    response.build()
                }
                .build()
        val net = TrafficNetwork(engine)
        suspend fun checkRoute(r: TrafficRoute, expected: List<String>): TrafficReply {
            paths.clear()
            val result = net.read(link, r, pairing) { allowRelay }
            assertEquals(expected, paths)
            return result
        }
        assertEquals(14L, checkRoute(TrafficRoute.AUTO, listOf("phone")).usage?.remaining)
        hasHeader = false
        assertEquals(LookupState.MISSING, checkRoute(TrafficRoute.PHONE, listOf("phone")).state)
        assertEquals(17L, checkRoute(TrafficRoute.AUTO, listOf("phone", "seoul")).usage?.remaining)
        assertTrue(proof)
        assertEquals(TrafficRoute.SEOUL, checkRoute(TrafficRoute.SEOUL, listOf("seoul")).route)
        directCode = 403
        assertEquals(17L, checkRoute(TrafficRoute.AUTO, listOf("phone", "seoul")).usage?.remaining)
        directCode = 302
        assertEquals(LookupState.REDIRECT, checkRoute(TrafficRoute.PHONE, listOf("phone")).state)
        directCode = 429
        assertEquals(LookupState.LIMITED, checkRoute(TrafficRoute.AUTO, listOf("phone")).state)
        allowRelay = false
        paths.clear()
        assertTrue(
            runCatching { net.read(link, TrafficRoute.AUTO, pairing) { false } }.exceptionOrNull()
                is kotlinx.coroutines.CancellationException
        )
        assertTrue(paths.isEmpty())
        engine.dispatcher.executorService.shutdown()
    }

    @Test
    fun sensitiveCopyAndSchedule(): Unit = runBlocking {
        if (!safe) return@runBlocking
        val prior = vault.load()
        val plan = RefreshPlan.TRAFFIC
        val frequency = plan.minutes(c)
        val work = WorkManager.getInstance(c)
        fun scheduled() =
            work.getWorkInfosForUniqueWork(plan.work).get(5, TimeUnit.SECONDS).any {
                !it.state.isFinished
            }
        try {
            vault.save(emptyList())
            val key = TrafficStore.save(c, null, "复制测试", link, TrafficRoute.PHONE, 0)
            plan.set(c, 120)
            assertTrue(scheduled())
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                TrafficStore.copy(c, key)
                activity.onActivity { app ->
                    val clip = app.getSystemService(ClipboardManager::class.java).primaryClip
                    assertTrue(
                        "Copy must retain the original value",
                        clip?.getItemAt(0)?.text?.toString() == link,
                    )
                    assertTrue(
                        clip
                            ?.description
                            ?.extras
                            ?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                    )
                }
            }
            Part.TRAFFIC.change(c, false)
            assertFalse(scheduled())
            assertFalse(Part.TRAFFIC.enabled(c))
            Part.TRAFFIC.change(c, true)
            assertTrue(scheduled())
            plan.set(c, 0)
            assertFalse(scheduled())
        } finally {
            vault.save(prior)
            if (!Part.TRAFFIC.enabled(c)) Part.TRAFFIC.change(c, true)
            plan.set(c, frequency)
            TrafficStore.load(c)
            plan.schedule(c)
        }
    }

    @Test
    fun encryptedLifecycle(): Unit = runBlocking {
        if (!safe) return@runBlocking
        val prior = vault.load()
        try {
            vault.save(emptyList())
            assertFalse(TrafficStore.installed(c))
            val id = TrafficStore.save(c, null, "测试服务", link, TrafficRoute.PHONE, 0)
            val bytes = File(c.noBackupFilesDir, "traffic-v1.dat").readBytes()
            assertFalse(bytes.decodeToString().contains(secret))
            assertEquals(link, vault.load().single().address)
            assertFalse(Highlights.get(c, Part.TRAFFIC).json().contains(secret))
            assertTrue(
                runCatching { TrafficStore.save(c, null, "重复", link, TrafficRoute.AUTO, 0) }
                    .exceptionOrNull() is DuplicateAddress
            )
            val old = vault.load().single()
            vault.save(
                listOf(
                    StoredTraffic(
                        old.line.copy(
                            usage = TrafficUsage(1, 2, 16, 9999),
                            checked = 110,
                            state = LookupState.OK,
                        ),
                        old.address,
                    )
                )
            )
            TrafficStore.save(c, id, "新名称", "", TrafficRoute.PHONE, 0)
            assertEquals(13L, vault.load().single().line.usage.remaining)
            assertEquals(link, vault.load().single().address)
            assertEquals("新名称", TrafficStore.rows.value!!.single().label)
            assertEquals("13 B", Highlights.get(c, Part.TRAFFIC).traffic.single().left)
            // .invalid is reserved for tests. A failed refresh must not erase the previous reading.
            TrafficStore.poll(c, id)
            assertEquals(13L, vault.load().single().line.usage.remaining)
            assertTrue(vault.load().single().line.hasError)
            assertEquals(110L, vault.load().single().line.checked)
            TrafficStore.save(c, id, "新套餐", link + "-changed", TrafficRoute.AUTO, 0)
            assertNull(vault.load().single().line.usage.total)
            TrafficStore.delete(c, id)
            assertFalse(vault.exists())
            assertTrue(Highlights.get(c, Part.TRAFFIC).traffic.isEmpty())
        } finally {
            vault.save(prior)
            TrafficStore.load(c)
            RefreshPlan.TRAFFIC.schedule(c)
        }
    }

    @Test
    fun subscriptionSamples(): Unit = runBlocking {
        if (!safe) return@runBlocking
        val data =
            listOf(
                StoredTraffic(
                    TrafficLine(
                        "test1",
                        "海岸月付",
                        TrafficRoute.AUTO,
                        0,
                        TrafficUsage(5 * gib, 72 * gib, 200 * gib, now + 19 * 86400 + 4500),
                        now - 125,
                        now - 125,
                        LookupState.OK,
                        TrafficRoute.SEOUL,
                    ),
                    link,
                ),
                StoredTraffic(
                    TrafficLine(
                        "test2",
                        "备用套餐",
                        TrafficRoute.PHONE,
                        0,
                        TrafficUsage(gib / 2, 44 * gib, 50 * gib, now + 2 * 86400 + 4200),
                        now - 310,
                        now - 310,
                        LookupState.OK,
                        TrafficRoute.PHONE,
                    ),
                    link + "-2",
                ),
                StoredTraffic(
                    TrafficLine(
                        "test3",
                        "临时订阅",
                        TrafficRoute.SEOUL,
                        0,
                        TrafficUsage(),
                        0,
                        now - 600,
                        LookupState.MISSING,
                        TrafficRoute.SEOUL,
                    ),
                    link + "-3",
                ),
            )
        vault.save(data)
        TrafficStore.load(c)
        val cards = Highlights.get(c, Part.TRAFFIC)
        assertEquals(3, cards.traffic.size)
        assertEquals("123 GiB", cards.traffic.first().left)
        assertEquals(1, cards.b)
        assertFalse(cards.json().contains(secret))
        RefreshPlan.TRAFFIC.schedule(c)
    }
}
