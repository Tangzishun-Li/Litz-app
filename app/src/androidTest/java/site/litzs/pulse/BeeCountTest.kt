package site.litzs.pulse

import java.time.Instant
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import site.litzs.pulse.beecount.*

/** Synthetic FastMCP fixtures. Nothing in this suite opens a socket. */
internal class BeeFixture : BeeWire, BeeStore {
    val connection = BeeConnection.of("https://books.example.invalid/cloud/", "bcmcp_synthetic_fixture")
    var saved: SavedBee? = SavedBee(connection)
    var role = "editor"
    var write = true
    var multi = false
    var loseReceipt = false
    var accessOnWrite = false
    var wrongLedger = false
    var staleCursor = false
    var attempts = 0
    var lockFails = false
    var failAfterLock = false
    var rejectCandidate = false
    var monthlyUnavailable = false
    var failPageTwo = false
    val frames = CopyOnWriteArrayList<JSONObject>()
    val writes = CopyOnWriteArrayList<JSONObject>()

    fun start(scope: CoroutineScope): BeeState = BeeState(scope, this,
        { BeeClient(BeeProtocol(it, this)) }, { Instant.parse("2026-04-16T14:10:03Z") })

    override suspend fun read() = saved
    override suspend fun replace(connection: BeeConnection) { saved = SavedBee(connection) }
    override suspend fun lock(connection: BeeConnection, pending: Pending) {
        if (lockFails) throw BeeFailure(BeeProblem.STORAGE)
        check(saved?.pending == null)
        saved = SavedBee(connection, pending)
        if (failAfterLock) throw BeeFailure(BeeProblem.STORAGE)
    }
    override suspend fun resolve(connection: BeeConnection, key: String) {
        check(saved?.pending?.key == key)
        saved = SavedBee(connection)
    }
    override suspend fun remove() { saved = null }

    fun context(id: String?): JSONObject {
        val books = JSONArray().put(JSONObject("""{"id":"alpha","name":"日常示例","currency":"CNY","month_start_day":10}"""))
        if (multi) books.put(JSONObject("""{"id":"beta","name":"共享示例","currency":"CNY","month_start_day":10,"shared":true}"""))
        val scopes = JSONArray().put("mcp:read")
        if (write) scopes.put("mcp:write")
        val value = JSONObject().put("time_zone", "Asia/Shanghai").put("pat_scopes", scopes).put("ledgers", books)
        if (!multi || id != null) {
            value.put("selected_ledger_id", id ?: "alpha").put("role", role).put("currency", "CNY")
                .put("dictionary", JSONObject("""{
                  "categories":[{"sync_id":"cat1","name":"房租","kind":"expense","parent_name":"居住"},
                                {"sync_id":"cat2","name":"分成","kind":"income"}],
                  "accounts":[{"sync_id":"account1","name":"现金示例","currency":"CNY"}],
                  "tags":[{"sync_id":"tag1","name":"租房"}]
                }"""))
        } else value.put("selection_required", true).put("selected_ledger_id", JSONObject.NULL)
        return value
    }

    override suspend fun send(connection: BeeConnection, frame: JSONObject, version: String?): String {
        if (rejectCandidate && connection.identity != this.connection.identity) throw BeeFailure(BeeProblem.AUTH)
        frames += frame
        val method = frame.getString("method")
        if (method == "notifications/initialized") return ""
        val result = if (method == "initialize") {
            JSONObject("""{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}""")
        } else {
            check(method == "tools/call")
            check(version == "2025-06-18")
            val params = frame.getJSONObject("params")
            val args = params.getJSONObject("arguments")
            val ledger = args.optString("ledger_id", "alpha")
            val data: JSONObject = when (params.getString("name")) {
                "get_bookkeeping_context" -> context(if (args.has("ledger_id")) ledger else null)
                "get_analytics_summary" -> if (monthlyUnavailable) {
                    throw BeeFailure(BeeProblem.NETWORK)
                } else if (args.getString("period") == "2026-03") {
                    JSONObject("""{
                        "ledger_id":"$ledger","currency":"CNY","period":"2026-03","scope":"month",
                        "range":{"start_at":"2026-03-09T16:00:00Z","end_at":"2026-04-09T15:59:59Z"},
                        "income":0,"expense":0,"balance":0,"transaction_count":0,"top_categories":[],"series":[]
                    }""")
                } else JSONObject("""{
                    "ledger_id":"$ledger","currency":"CNY","period":"2026-04","scope":"month",
                    "range":{"start_at":"2026-04-09T16:00:00Z","end_at":"2026-05-09T15:59:59Z"},
                    "income":1200.00,"expense":320.50,"balance":879.50,"transaction_count":2,
                    "top_categories":[{"name":"房租","total":320.5}],
                    "series":[{"bucket":"2026-04-12","income":1200,"expense":320.50}]
                }""")
                "list_transactions" -> {
                    val second = args.has("cursor")
                    if (second && failPageTwo) throw BeeFailure(BeeProblem.NETWORK)
                    JSONObject().put("ledger_id", if (wrongLedger) "elsewhere" else ledger)
                        .put("currency", "CNY").put("total", 2).put("has_more", !second)
                        .put("next_cursor", if (second) JSONObject.NULL else "page-b")
                        .put("revision", if (second && staleCursor) 4 else 3)
                        .put("items", JSONArray().put(JSONObject("""{
                            "ledger_id":"$ledger","sync_id":"${if (second) "tx2" else "tx1"}",
                            "tx_type":"expense","amount":320.50,"currency_code":"CNY",
                            "category_name":"日用","account_name":"现金示例","note":"合成记录",
                            "tag_ids":${if (second) """["tag1"]""" else "[]"},"tags":"",
                            "happened_at":"2026-04-12T11:10:00+00:00","native_amount":null
                        }""")))
                }
                "get_account_balances" -> JSONObject("""{
                    "accounts":[{"account_id":"account1","name":"现金示例","balance":910,
                    "currency":"CNY","income":1110,"expense":200,"hidden":false}],
                    "coverage":{"ledger_ids":["$ledger"],"partial":true}
                }""")
                "list_budgets" -> JSONObject("""{"result":[
                    {"ledger_id":"$ledger","type":"category","category_name":"房租","period":"monthly",
                    "amount":300,"spent":320.5,"currency":"CNY","enabled":true}
                ]}""")
                "create_transaction" -> {
                    check(saved?.pending?.key == args.optString("idempotency_key"))
                    attempts++
                    writes += args
                    if (loseReceipt) throw BeeFailure(BeeProblem.NETWORK)
                    if (accessOnWrite) throw BeeFailure(BeeProblem.ACCESS)
                    JSONObject("""{"operation_id":"op-one","status":"created","sync_id":"t-one",
                        "sync_ids":["t-one"],"created_count":1}""")
                        .put("ledger_id", if (wrongLedger) "other" else ledger)
                        .put("amount", args.get("amount")).put("tx_type", args.get("tx_type"))
                        .put("happened_at", args.get("happened_at"))
                }
                else -> error("Unexpected MCP tool")
            }
            JSONObject().put("structuredContent", data).put("isError", false)
        }
        return JSONObject().put("jsonrpc", "2.0").put("id", frame.getLong("id")).put("result", result).toString()
    }
}

private suspend fun BeeState.idle() {
    withTimeout(12_000L) { while (busy) delay(10L) }
}

private fun BeeState.prepare() {
    newEntry()
    draft = Draft(EntryType.EXPENSE, "12.30", "cat1", "account1",
        LocalDateTime.parse("2026-04-17T09:06:11"), "测试条目")
    review()
}

class BeeCountTest {

    @Test fun onlyAllowHttpsNoRedirectCredentialsOrAutomaticRetries() {
        val token = "bcmcp_synthetic_fixture"
        for (bad in listOf("http://example.invalid", "https://name@example.invalid", "https://example.invalid/?q=a",
                "https://example.invalid/#x", "https://example.invalid/../", "https://example.invalid/%2f",
                "https://example.invalid/" + token, "https://example.invalid/含特殊字符", "https:///example.invalid", "https://example.invalid\\other")) {
            assertTrue(runCatching { BeeConnection.of(bad, token) }.isFailure)
        }
        val c = BeeConnection.of("https://books.example.invalid/prefix/api/v1/mcp/", token)
        assertEquals("https://books.example.invalid/prefix/api/v1/mcp", c.endpoint.toString())
        assertEquals("https://books.example.invalid/prefix/", c.web.toString())
        assertFalse(c.toString().contains(token))
        val req = BeeHttp.request(c, JSONObject().put("id", 9), "2025-06-18")
        assertEquals("Bearer $token", req.header("Authorization"))
        assertTrue(req.body!!.isOneShot())
        assertFalse(req.url.toString().contains(token))
        assertFalse(BeeHttp.client.followRedirects)
        assertFalse(BeeHttp.client.followSslRedirects)
        assertFalse(BeeHttp.client.retryOnConnectionFailure)
        assertTrue(BeeHttp.client.interceptors.isEmpty() && BeeHttp.client.networkInterceptors.isEmpty())
        val redirect = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(307)
            .message("redirect").header("Location", "https://redirect.invalid/").body("".toResponseBody()).build()
        redirect.use {
            assertEquals(BeeProblem.REDIRECT, (runCatching { BeeHttp.decode(it, false) }.exceptionOrNull() as BeeFailure).problem)
        }
    }

    @Test fun fastMcpStructuredListsTextFallbackAndRedactedErrors() {
        val wrapped = JSONObject("""{"structuredContent":{"result":[{"id":"one"}]}}""")
        assertEquals("one", (BeeProtocol.payload(wrapped) as JSONArray).getJSONObject(0).getString("id"))
        val fallback = JSONObject().put("content", JSONArray().put(
            JSONObject().put("type","text").put("text", """{"role":"viewer"}""")))
        assertEquals("viewer", (BeeProtocol.payload(fallback) as JSONObject).getString("role"))
        val error = JSONObject().put("isError", true).put("content", JSONArray().put(
            JSONObject().put("type", "text").put("text","CURSOR_INVALIDATED private_sample")))
        val failure = runCatching { BeeProtocol.payload(error) }.exceptionOrNull() as BeeFailure
        assertEquals(BeeProblem.CHANGED, failure.problem)
        assertFalse(failure.toString().contains("private_sample"))
    }

    @Test fun chooseLedgerFirstAndVerifyOfficialReportingShape(): Unit = runBlocking {
        val fake = BeeFixture().apply { multi = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        assertNull(model.ledger)
        assertEquals(3, fake.frames.size)
        model.choose("beta")
        model.idle()
        assertEquals("beta", model.ledger!!.id)
        assertEquals("¥879.50", money(model.summary!!.balance, "CNY"))
        assertEquals(1, model.summary!!.series.size)
        assertEquals("房租", model.summary!!.ranks.single().name)
        val args = fake.frames.last().getJSONObject("params").getJSONObject("arguments")
        assertEquals("beta", args.getString("ledger_id"))
        assertEquals(480, args.getInt("tz_offset_minutes"))
        model.search(Filter(rent = true, text = "合成"))
        model.idle()
        val page = model.page!!
        assertEquals(2, page.entries.size)
        assertNull(page.cursor)
        assertEquals("标签 · 租房", page.entries.last().rentReason())
        val request = fake.frames.last().getJSONObject("params").getJSONObject("arguments")
        assertEquals("2026-04-10T00:00+08:00", request.getString("date_from"))
        assertEquals("2026-05-10T00:00+08:00", request.getString("date_to"))
        assertEquals("page-b", request.getString("cursor"))
        model.go(BeeTab.LIBRARY)
        model.idle()
        assertEquals("¥910.00", money(model.balances!!.single().amount, "CNY"))
        assertEquals("¥320.50", money(model.budgets!!.single().spent, "CNY"))
        model.choose("alpha")
        model.idle()
        assertNull(model.page)
        assertNull(model.balances)
        assertNull(model.budgets)
    }

    @Test fun ledgerMismatchAndChangedPagesAreNotShown(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        fake.wrongLedger = true
        model.go(BeeTab.FLOW)
        model.idle()
        assertNull(model.page)
        assertEquals(BeeProblem.RESPONSE, model.problem)
        fake.wrongLedger = false
        fake.staleCursor = true
        model.search(Filter(rent = true))
        model.idle()
        assertEquals(BeeProblem.CHANGED, model.problem)
        assertNull(model.page)
    }

    @Test fun roleAndScopeRecheckedAfterPreview(): Unit = runBlocking {
        val fake = BeeFixture().apply { write = false }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.newEntry()
        assertNull(model.draft)
        fake.write = true
        model.refresh()
        model.idle()
        model.prepare()
        assertNotNull(model.preview)
        fake.role = "viewer"
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.DENIED, model.problem)
        assertNull(model.books)
        assertEquals(0, fake.attempts)
    }

    @Test fun previewIsReadOnlyDoubleConfirmSubmitsOnce(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        val key = model.preview!!.key
        assertEquals(0, fake.attempts)
        model.confirm()
        model.confirm()
        model.idle()
        model.confirm()
        assertEquals(1, fake.attempts)
        val payload = fake.writes.single()
        assertEquals(key, payload.getString("idempotency_key"))
        assertEquals("alpha", payload.getString("ledger_id"))
        assertEquals("cat1", payload.getString("category_id"))
        assertEquals("account1", payload.getString("account_id"))
        assertEquals("2026-04-17T01:06:00Z", payload.getString("happened_at"))
        assertNull(fake.saved!!.pending)
        assertNull(model.problem)
    }

    @Test fun failedLocalLockBlocksWriteAndLostResponseCannotReplay(): Unit = runBlocking {
        val fake = BeeFixture().apply { lockFails = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.STORAGE, model.problem)
        assertEquals(0, fake.attempts)
        fake.lockFails = false
        fake.loseReceipt = true
        model.confirm()
        model.idle()
        assertEquals(1, fake.attempts)
        assertEquals(BeeProblem.UNKNOWN, model.problem)
        val restored = fake.start(this)
        restored.open()
        restored.idle()
        restored.newEntry()
        assertNull(restored.draft)
        assertNotNull(restored.pending)
        assertEquals("Asia/Shanghai", restored.pending!!.zone.id)
        restored.inspectPending()
        restored.idle()
        restored.sheet = BeeSheet.PENDING
        restored.acknowledge()
        restored.idle()
        assertNull(restored.pending)
        assertEquals(1, fake.attempts)
    }

    @Test fun wrongReceiptLedgerRequiresExplicitReconciliation(): Unit = runBlocking {
        val fake = BeeFixture().apply { wrongLedger = true }
        val state = fake.start(this)
        state.open()
        state.idle()
        state.prepare()
        state.confirm()
        state.idle()
        assertEquals(BeeProblem.UNKNOWN, state.problem)
        assertNotNull(fake.saved!!.pending)
        assertEquals(1, fake.attempts)
    }

    @Test fun replacingConnectionDoesNotInvalidatePreviousAccountOnError(): Unit = runBlocking {
        val fake = BeeFixture()
        val state = fake.start(this)
        state.open()
        state.idle()
        val url = "https://alternative.example.invalid"
        fake.rejectCandidate = true
        state.sheet = BeeSheet.CONNECTION
        state.link(url, "bcmcp_candidate_example")
        state.idle()
        assertEquals(BeeProblem.AUTH, state.problem)
        assertEquals(fake.connection.identity, fake.saved!!.connection.identity)
        assertEquals(fake.connection.web, state.site)
        assertNotNull(state.summary)
        fake.rejectCandidate = false
        fake.multi = true
        state.link(url, "bcmcp_candidate_example")
        state.idle()
        assertNull(state.problem)
        assertNull(state.summary)
        assertNull(state.ledger)
        assertEquals("alternative.example.invalid", state.site!!.host)
        assertNotEquals(fake.connection.identity, fake.saved!!.connection.identity)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun newPeriodInvalidatesPageAndAmountRangeOnlyTouchesQuery(): Unit = runBlocking {
        val fake = BeeFixture()
        val state = fake.start(this)
        state.open()
        state.idle()
        state.search(Filter(text = "示例", kind = EntryType.EXPENSE, accountId = "account1",
            categoryId = "cat1", tagId = "tag1", minimum = "300.50", maximum = "400"))
        state.idle()
        val sent = fake.frames.last().getJSONObject("params").getJSONObject("arguments")
        assertEquals("account1", sent.getString("account_id"))
        assertEquals("cat1", sent.getString("category_id"))
        assertEquals("tag1", sent.getString("tag_id"))
        assertEquals("expense", sent.getString("tx_type"))
        assertEquals(300.5, sent.getDouble("min_amount"), 0.0)
        assertEquals(400, sent.getInt("max_amount"))
        state.go(BeeTab.SUMMARY)
        state.idle()
        state.period(YearMonth.of(2026, 3))
        state.idle()
        assertNull(state.page)
        assertEquals(0, state.summary!!.count)
        state.period(null)
        state.idle()
        assertEquals(2, state.summary!!.count)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun guideToPendingWhenMarkerExistsButVerificationReadFailed(): Unit = runBlocking {
        val fake = BeeFixture().apply { failAfterLock = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.LOCKED, model.problem)
        assertEquals(fake.saved!!.pending, model.pending)
        assertNull(model.preview)
        model.confirm()
        model.clear()
        model.idle()
        assertNotNull(fake.saved!!.pending)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun incomeWithTagOnlyWritesOnceEvenIfReportRefreshFails(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        model.newEntry()
        model.draft = Draft(EntryType.INCOME, "1200", "cat2", null,
            LocalDateTime.parse("2026-04-12T14:09:39"), tagId = "tag1", excluded = true, outsideBudget = true)
        model.review()
        assertEquals("租房", model.preview!!.tag!!.name)
        fake.monthlyUnavailable = true
        model.confirm()
        model.idle()
        val payload = fake.writes.single()
        assertEquals("income", payload.getString("tx_type"))
        assertEquals("租房", payload.getJSONArray("tags").getString(0))
        assertTrue(payload.getBoolean("exclude_from_stats") && payload.getBoolean("exclude_from_budget"))
        assertFalse(payload.has("account_id"))
        assertNull(model.pending)
        assertEquals(BeeProblem.NETWORK, model.problem)
        assertTrue(model.status!!.contains("已记入"))
        model.confirm()
        fake.monthlyUnavailable = false
        model.refresh()
        model.idle()
        assertNotNull(model.summary)
        assertEquals(1, fake.attempts)
    }

    @Test fun partialRentScanDoesNotLoseCursorOnIntermittentNetwork(): Unit = runBlocking {
        val fake = BeeFixture().apply { failPageTwo = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.search(Filter(rent = true))
        model.idle()
        assertEquals(BeeProblem.NETWORK, model.problem)
        assertEquals("page-b", model.page!!.cursor)
        assertEquals(1, model.page!!.entries.size)
        fake.failPageTwo = false
        model.more()
        model.idle()
        assertNull(model.problem)
        assertEquals(2, model.page!!.entries.size)
        assertNull(model.page!!.cursor)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun honorHalfOpenDatesTypeAndScopeEvenForMalformedResponses() {
        val context = BeeFixture().context("alpha")
        val books = BeeData.context(context, "alpha")
        val month = MonthWindow.of(YearMonth.of(2026, 4), 10, books.zone)
        val filter = Filter(kind = EntryType.EXPENSE)
        val row = JSONObject("""{"ledger_id":"alpha","sync_id":"t1","tx_type":"expense",
            "amount":22,"currency_code":"CNY","category_name":"居住","tags":"","native_amount":null}""")
        val data = JSONObject("""{"ledger_id":"alpha","currency":"CNY","revision":4,"total":1,
            "has_more":false,"next_cursor":null}""").put("items", JSONArray().put(row))
        row.put("happened_at", "2026-04-09T16:00:00Z")
        assertEquals(month.startInstant, BeeData.page(data, books, month, filter).entries.single().time)
        row.put("happened_at", "2026-05-09T16:00:00Z")
        assertTrue(runCatching { BeeData.page(data, books, month, filter) }.isFailure)
        row.put("happened_at", "2026-04-10T00:00:00Z").put("tx_type", "transfer")
        assertTrue(runCatching { BeeData.page(data, books, month, filter) }.isFailure)
        val forbidden = context.put("pat_scopes", JSONArray().put("mcp:write"))
        assertEquals(BeeProblem.DENIED, (runCatching { BeeData.context(forbidden, "alpha") }
            .exceptionOrNull() as BeeFailure).problem)
    }

    @Test fun classifyAuthRateInvalidHtmlAndBodyLimitWithoutEchoingRemoteText() {
        val request = BeeHttp.request(BeeFixture().connection, JSONObject(), null)
        fun problem(code: Int, mime: String, data: String): BeeProblem {
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("remote").body(data.toResponseBody(mime.toMediaType())).build()
            val failure = response.use { runCatching { BeeHttp.decode(it, false) }.exceptionOrNull() as BeeFailure }
            assertFalse(failure.toString().contains("private_sample"))
            return failure.problem
        }
        assertEquals(BeeProblem.AUTH, problem(401, "application/json", "private_sample"))
        assertEquals(BeeProblem.DENIED, problem(403, "application/json", "private_sample"))
        assertEquals(BeeProblem.RATE, problem(429, "application/json", "private_sample"))
        assertEquals(BeeProblem.WEB_PAGE, problem(200, "text/html", "private_sample"))
        assertEquals(BeeProblem.TOO_LARGE, problem(200, "application/json", "0".repeat(3 * 1024 * 1024 + 1)))
    }

    @Test fun privateServiceWorksWithoutWebAndKeepsPendingAcrossTargetChange(): Unit = runBlocking {
        val fake = BeeFixture().apply { saved = null; accessOnWrite = true }
        val model = fake.start(this)
        val privateTarget = "LITZBEE1|100.64.0.7|47127|" + "a".repeat(64)
        model.link(privateTarget, "bcmcp_sample_private")
        model.idle()
        assertTrue(model.connected)
        assertNull(model.site)
        assertNotNull(model.summary)
        assertEquals(privateTarget, model.serviceAddress)
        model.prepare()
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.ACCESS, model.problem)
        assertNotNull(model.pending)
        val firstIdentity = fake.saved!!.connection.identity
        val requests = fake.frames.size
        model.link("https://alternate.example.invalid", "bcmcp_explicit_replacement")
        model.idle()
        assertEquals(BeeProblem.LOCKED, model.problem)
        assertEquals(requests, fake.frames.size)
        assertEquals(firstIdentity, fake.saved!!.connection.identity)
        assertEquals(1, fake.attempts)
    }

    @Test fun changedTargetCannotSilentlyUseOldTokenEvenWhenWebIsSeparate(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        val requests = fake.frames.size
        model.link("https://alternate.example.invalid/", "", "https://console.example.invalid/")
        model.idle()
        assertEquals(BeeProblem.TOKEN, model.problem)
        assertEquals(requests, fake.frames.size)
        assertEquals(fake.connection.identity, fake.saved!!.connection.identity)
        model.link("https://alternate.example.invalid/", "bcmcp_explicit_replacement", "https://console.example.invalid/")
        model.idle()
        assertEquals("console.example.invalid", model.site!!.host)
        assertEquals("alternate.example.invalid", fake.saved!!.connection.endpoint.host)
        assertFalse(fake.saved!!.connection.token == fake.connection.token)
        assertTrue(fake.writes.isEmpty())
    }
}
