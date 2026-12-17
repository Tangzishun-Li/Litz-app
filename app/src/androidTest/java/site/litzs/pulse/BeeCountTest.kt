package site.litzs.pulse

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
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
    var role = "owner"
    var now = Instant.parse("2026-04-16T14:10:03Z")
    var editContext: (JSONObject) -> Unit = {}
    var intercept: ((String, JSONObject, JSONObject) -> String?)? = null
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

    fun calls(tool: String) = frames.mapNotNull {
        val params = it.optJSONObject("params")
        if (params?.optString("name") == tool) params.getJSONObject("arguments") else null
    }

    fun reply(frame: JSONObject, result: JSONObject) =
        JSONObject().put("jsonrpc", "2.0").put("id", frame.getLong("id")).put("result", result).toString()

    fun payload(frame: JSONObject, data: JSONObject) =
        reply(frame, JSONObject().put("structuredContent", data).put("isError", false))

    fun denied(frame: JSONObject, message: String) = reply(frame, JSONObject()
        .put("isError", true).put("content", JSONArray()
            .put(JSONObject().put("type", "text").put("text", "synthetic"))
            .put(JSONObject().put("type", "text").put("text", message))))

    fun missing(frame: JSONObject) = denied(frame, "Error executing tool get_bookkeeping_context: Ledger not found")

    fun ambiguous(frame: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", frame.getLong("id"))
        .put("error", JSONObject().put("code", -32602).put("message", "Ambiguous ledger identifier")).toString()

    fun transactions(frame: JSONObject, at: Instant?): String {
        val items = JSONArray()
        if (at != null) items.put(JSONObject("""{"ledger_id":"alpha","sync_id":"synthetic-time",
            "tx_type":"expense","amount":12.30,"currency_code":"CNY","category_name":"房租"}""")
            .put("happened_at", at.toString()))
        return payload(frame, JSONObject("""{"ledger_id":"alpha","currency":"CNY","revision":9,
            "has_more":false,"next_cursor":null}""").put("items", items).put("total", items.length()))
    }

    fun fallBackNovember() {
        now = Instant.parse("2026-12-01T04:30:18Z") // 23:30 on the last day in New York.
        editContext = { data ->
            data.put("time_zone", "America/New_York")
            data.getJSONArray("ledgers").getJSONObject(0).put("month_start_day", 1)
        }
        intercept = { tool, args, frame ->
            when (tool) {
                "get_analytics_summary" -> payload(frame, JSONObject("""{
                    "ledger_id":"alpha","currency":"CNY","period":"2026-11","scope":"month",
                    "range":{"start_at":"2026-11-01T04:00:00Z","end_at":"2026-12-01T03:59:59Z"},
                    "income":0,"expense":0,"balance":0,"transaction_count":0,"top_categories":[],"series":[]
                }"""))
                "list_transactions" -> {
                    val from = OffsetDateTime.parse(args.getString("date_from")).toInstant()
                    val until = OffsetDateTime.parse(args.getString("date_to")).toInstant()
                    val row = Instant.parse("2026-12-01T04:30:00Z")
                    transactions(frame, row.takeIf { it >= from && it < until })
                }
                else -> null
            }
        }
    }

    fun start(scope: CoroutineScope): BeeState = BeeState(scope, this,
        { BeeClient(BeeProtocol(it, this)) }, { now })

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
        val books = JSONArray().put(JSONObject("""{"id":"alpha","owner_user_id":"owner-a","shared":false,"name":"日常示例","currency":"CNY","month_start_day":10}"""))
        if (multi) books.put(JSONObject("""{"id":"beta","owner_user_id":"owner-b","name":"共享示例","currency":"CNY","month_start_day":10,"shared":true}"""))
        val scopes = JSONArray().put("mcp:read")
        if (write) scopes.put("mcp:write")
        val value = JSONObject().put("time_zone", "Asia/Shanghai").put("pat_scopes", scopes).put("ledgers", books)
        if (!multi || id != null) {
            value.put("selected_ledger_id", id ?: "alpha").put("role", if (id == "beta") "editor" else role).put("currency", "CNY")
                .put("dictionary", JSONObject("""{
                  "categories":[{"sync_id":"cat1","name":"房租","kind":"expense","parent_name":"居住"},
                                {"sync_id":"cat2","name":"分成","kind":"income"}],
                  "accounts":[{"sync_id":"account1","name":"现金示例","currency":"CNY"}],
                  "tags":[{"sync_id":"tag1","name":"租房"}]
                }""").put("owner_user_id", if (id == "beta") "owner-b" else "owner-a"))
        } else value.put("selection_required", true).put("selected_ledger_id", JSONObject.NULL)
        return value.also(editContext)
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
            val methodName = params.getString("name")
            if (methodName == "create_transaction") {
                check(saved?.pending?.key == args.optString("idempotency_key"))
                attempts++
                writes += args
            }
            intercept?.invoke(methodName, args, frame)?.let { return it }
            val data: JSONObject = when (methodName) {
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
                    val from = OffsetDateTime.parse(args.getString("date_from")).toInstant()
                    val until = OffsetDateTime.parse(args.getString("date_to")).toInstant()
                    if (until == from.plusSeconds(60)) return transactions(frame, from)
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
                    "accounts":[{"account_id":"account1","owner_user_id":"${if (ledger == "beta") "owner-b" else "owner-a"}",
                    "name":"现金示例","balance":910,
                    "currency":"CNY","income":1110,"expense":200,"hidden":false}],
                    "coverage":{"ledger_ids":["$ledger"],"partial":true}
                }""")
                "list_budgets" -> JSONObject("""{"result":[
                    {"ledger_id":"$ledger","type":"category","category_name":"房租","period":"monthly",
                    "amount":300,"spent":320.5,"currency":"CNY","enabled":true}
                ]}""")
                "create_transaction" -> {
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
        return reply(frame, result)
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
        val args = fake.calls("get_analytics_summary").single()
        assertEquals("beta", args.getString("ledger_id"))
        assertEquals(480, args.getInt("tz_offset_minutes"))
        model.search(Filter(rent = true, text = "合成"))
        model.idle()
        val page = model.page!!
        assertEquals(2, page.entries.size)
        assertNull(page.cursor)
        assertEquals("标签 · 租房", page.entries.last().rentReason())
        val request = fake.calls("list_transactions").last()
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
        val sent = fake.calls("list_transactions").single()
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
        assertEquals(month.flows.startInstant, BeeData.page(data, books, month, filter).entries.single().time)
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

    @Test fun replacingOnlyOwnerCannotCarryAConfiguredPreviewToAnotherBook(): Unit = runBlocking {
        for (replacement in listOf("owner", "missing-ledger-owner", "missing-dictionary-owner", "wrong-dictionary")) {
            val fake = BeeFixture()
            val model = fake.start(this)
            model.open()
            model.idle()
            model.newEntry()
            model.draft = Draft(EntryType.EXPENSE, "12.30", "cat1", null,
                LocalDateTime.parse("2026-04-17T09:06:00"))
            model.review()
            assertEquals("owner-a", model.preview!!.ledger.ownerId)
            fake.editContext = { data ->
                val book = data.getJSONArray("ledgers").getJSONObject(0)
                val dictionary = data.getJSONObject("dictionary")
                when (replacement) {
                    "owner" -> {
                        book.put("owner_user_id", "owner-b")
                        dictionary.put("owner_user_id", "owner-b")
                    }
                    "missing-ledger-owner" -> book.remove("owner_user_id")
                    "missing-dictionary-owner" -> dictionary.remove("owner_user_id")
                    else -> dictionary.put("owner_user_id", "owner-b")
                }
            }
            model.confirm()
            model.idle()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            assertNull(model.preview)
            assertNull(model.draft)
            assertNull(model.summary)
            assertNull(model.ledger)
            assertNull(fake.saved!!.pending)
            assertEquals(0, fake.attempts)
        }
    }

    @Test fun sharedEditorsStayReadOnlyAndSelectionCannotFollowChangedOwner(): Unit = runBlocking {
        val fake = BeeFixture().apply { multi = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.choose("beta")
        model.idle()
        assertEquals("editor", model.books!!.role)
        assertTrue(model.books!!.scopes.contains("mcp:write"))
        assertEquals("owner-b", model.books!!.verifiedOwner)
        assertNotNull(model.summary)
        model.newEntry()
        assertNull(model.draft)
        fake.editContext = { data ->
            data.getJSONArray("ledgers").getJSONObject(1).put("owner_user_id", "owner-c")
            data.optJSONObject("dictionary")?.put("owner_user_id", "owner-c")
        }
        model.refresh()
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        assertNull(model.ledger)
        assertNull(model.summary)
        assertEquals(1, fake.calls("get_analytics_summary").size)
        fake.editContext = {}
        model.choose("beta")
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        assertEquals(1, fake.calls("get_analytics_summary").size)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun missingOwnerCannotGrantWritePermissionOrTrustDictionaryContents() {
        for (bad in listOf(null, JSONObject.NULL, "", "   ", " owner-a", 7, JSONObject())) {
            for (onBook in listOf(true, false)) {
                val context = BeeFixture().context("alpha")
                val field = if (onBook) context.getJSONArray("ledgers").getJSONObject(0)
                    else context.getJSONObject("dictionary")
                field.put("owner_user_id", bad)
                val set = BeeData.context(context, "alpha")
                assertNull(set.verifiedOwner)
                assertFalse(set.canWrite)
                assertTrue(set.categories.isEmpty() && set.accounts.isEmpty() && set.tags.isEmpty())
            }
        }
    }

    @Test fun duplicateIdGroupIsIsolatedAndEmptyNamesStayReadableWithoutIdentifiers(): Unit = runBlocking {
        val fake = BeeFixture().apply {
            multi = true
            editContext = { data ->
                val books = data.getJSONArray("ledgers")
                books.put(JSONObject(books.getJSONObject(1).toString()).put("owner_user_id", "owner-c"))
                books.put(JSONObject(books.getJSONObject(0).toString()).put("name", JSONObject.NULL)
                    .put("id", "opaque-id-1"))
                books.put(JSONObject(books.getJSONObject(0).toString()).put("name", "   ")
                    .put("id", "opaque-id-2"))
            }
        }
        val model = fake.start(this)
        model.open()
        model.idle()
        val set = model.books!!
        assertEquals(2, set.conflicts)
        assertEquals(listOf("alpha", "opaque-id-1", "opaque-id-2"), set.ledgers.map { it.id })
        assertEquals(listOf("日常示例", "未命名账本 1", "未命名账本 2"), set.ledgers.map { it.name })
        model.choose("beta")
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        assertTrue(fake.calls("get_bookkeeping_context").all { !it.has("ledger_id") })
        assertTrue(fake.calls("get_analytics_summary").isEmpty())
        val targeted = runCatching { BeeData.context(fake.context("beta"), "beta") }.exceptionOrNull()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, (targeted as BeeFailure).problem)
        model.choose("opaque-id-1")
        model.idle()
        assertNotNull(model.summary)
        assertFalse(model.books!!.canWrite)
        model.newEntry()
        assertNull(model.draft)
        model.choose("alpha")
        model.idle()
        assertNotNull(model.summary)
        assertTrue(model.books!!.canWrite)
        model.prepare()
        assertNotNull(model.preview)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun pendingMarkerRoundTripsAndNeverOpensAReplacementOrLegacyBook(): Unit = runBlocking {
        val fake = BeeFixture().apply { loseReceipt = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        model.confirm()
        model.idle()
        val marker = fake.saved!!.pending!!
        assertEquals("owner-a", marker.ownerId)
        assertFalse(fake.writes.single().has("owner_user_id"))
        assertFalse(fake.writes.single().has("expected_owner"))
        val encoded = marker.vaultJson()
        assertEquals(marker, Pending.fromVault(JSONObject(encoded.toString())))
        assertFalse(encoded.has("note"))
        fake.editContext = { data ->
            data.getJSONArray("ledgers").getJSONObject(0)
                .put("owner_user_id", "owner-b").put("name", "另一本账")
            data.getJSONObject("dictionary").put("owner_user_id", "owner-b")
        }
        model.inspectPending()
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        assertNull(model.ledger)
        assertNull(model.page)
        assertEquals(marker, model.pending)
        assertTrue(fake.calls("list_transactions").isEmpty())
        val restored = fake.start(this)
        restored.open()
        restored.idle()
        assertNull(restored.ledger)
        restored.inspectPending()
        restored.idle()
        assertTrue(fake.calls("list_transactions").isEmpty())
        assertEquals(marker, fake.saved!!.pending)
        encoded.remove("owner_user_id")
        val legacy = Pending.fromVault(encoded)
        assertNull(legacy.ownerId)
        fake.saved = SavedBee(fake.connection, legacy)
        fake.editContext = {}
        val old = fake.start(this)
        old.open()
        old.idle()
        val before = fake.frames.size
        old.inspectPending()
        old.idle()
        assertEquals(BeeProblem.EXTERNAL_REVIEW, old.problem)
        assertEquals(before, fake.frames.size)
        assertEquals(legacy, fake.saved!!.pending)
        old.clear()
        old.idle()
        assertEquals(BeeProblem.LOCKED, old.problem)
        old.sheet = BeeSheet.PENDING
        old.acknowledge()
        old.idle()
        assertNull(fake.saved!!.pending)
        assertEquals(1, fake.attempts)
    }

private suspend fun BeeState.populatePrivateData() {
        search(Filter(text = "合成", rent = true, accountId = "account1"))
        idle()
        go(BeeTab.LIBRARY)
        idle()
        assertNotNull(summary)
        assertNotNull(page)
        assertNotNull(balances)
        assertNotNull(budgets)
        assertTrue(books!!.categories.isNotEmpty())
        detail = page!!.entries.first()
        sheet = BeeSheet.DETAIL
    }

    private fun BeeState.assertContentCleared() {
        assertTrue(connected)
        assertNull(ledger)
        assertNull(window)
        assertNull(summary)
        assertNull(page)
        assertNull(balances)
        assertNull(budgets)
        assertNull(draft)
        assertNull(preview)
        assertNull(detail)
        assertNull(sheet)
        assertNull(status)
        assertEquals(BeeTab.SUMMARY, tab)
        assertEquals(Filter(), filter)
        books?.let {
            assertNull(it.verifiedOwner)
            assertEquals("", it.role)
            assertTrue(it.scopes.isEmpty())
            assertTrue(it.categories.isEmpty() && it.accounts.isEmpty() && it.tags.isEmpty())
            assertFalse(it.canWrite)
        }
    }

    @Test fun revokeClearsEverythingBeforeIdlessReloadAndNeverOpensAnAutomaticReplacement(): Unit = runBlocking {
        for (failure in listOf("missing", "ambiguous", "reload-failed")) {
            val fake = BeeFixture().apply { multi = true }
            val model = fake.start(this)
            model.open()
            model.idle()
            model.choose("beta")
            model.idle()
            model.populatePrivateData()
            fake.multi = false
            val before = fake.frames.size
            var clearedBeforeReload = false
            fake.intercept = { tool, args, frame ->
                when {
                    tool != "get_bookkeeping_context" -> null
                    args.has("ledger_id") -> if (failure == "ambiguous") fake.ambiguous(frame) else fake.missing(frame)
                    else -> {
                        model.assertContentCleared()
                        assertNull(model.books)
                        clearedBeforeReload = true
                        if (failure == "reload-failed") throw BeeFailure(BeeProblem.NETWORK)
                        null
                    }
                }
            }
            model.refresh()
            model.idle()
            assertTrue(clearedBeforeReload)
            assertEquals(before + 2, fake.frames.size)
            assertEquals("beta", fake.calls("get_bookkeeping_context").takeLast(2).first().getString("ledger_id"))
            assertFalse(fake.calls("get_bookkeeping_context").last().has("ledger_id"))
            model.assertContentCleared()
            if (failure == "reload-failed") {
                assertNull(model.books)
                assertEquals(BeeProblem.NETWORK, model.problem)
            } else {
                assertEquals("alpha", model.books!!.ledgers.single().id)
                assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            }
            model.newEntry()
            assertNull(model.draft)
            for (tab in BeeTab.entries) {
                model.go(tab)
                model.idle()
                assertNull(model.page)
                assertNull(model.summary)
                assertNull(model.balances)
            }
            assertEquals(before + 2, fake.frames.size)
            fake.intercept = null
            model.refresh()
            model.idle()
            model.assertContentCleared()
            assertEquals("alpha", model.books!!.ledgers.single().id)
            model.choose("alpha")
            model.idle()
            assertTrue(model.books!!.canWrite)
            assertNotNull(model.summary)
            assertEquals(fake.connection.identity, fake.saved!!.connection.identity)
            assertTrue(fake.writes.isEmpty())
        }
    }

    @Test fun revokePreventsConfirmationAndClearsPreviewAndDictionary(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        assertNotNull(model.preview)
        fake.intercept = { tool, args, frame ->
            if (tool == "get_bookkeeping_context" && args.has("ledger_id")) fake.missing(frame) else null
        }
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        model.assertContentCleared()
        assertNull(fake.saved!!.pending)
        model.confirm()
        assertEquals(0, fake.attempts)
    }

    @Test fun missingReportsAndAmbiguousBalancesClearPagesAndStopSecondaryReads(): Unit = runBlocking {
        for (target in listOf("list_transactions", "get_analytics_summary", "get_account_balances")) {
            val fake = BeeFixture()
            val model = fake.start(this)
            model.open()
            model.idle()
            fake.intercept = { tool, _, frame ->
                when {
                    tool != target -> null
                    tool == "list_transactions" -> fake.payload(frame, JSONObject("""{"items":[],"total":0}"""))
                    tool == "get_analytics_summary" -> fake.payload(frame, JSONObject())
                    else -> fake.ambiguous(frame)
                }
            }
            when (target) {
                "list_transactions" -> model.go(BeeTab.FLOW)
                "get_analytics_summary" -> model.refresh()
                else -> model.go(BeeTab.LIBRARY)
            }
            model.idle()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            model.assertContentCleared()
            assertTrue(fake.calls("list_budgets").isEmpty())
            assertTrue(fake.writes.isEmpty())
        }
    }

    @Test fun refusedFinalWriteDropsPrivateStateRetainsLockAndNeverRetries(): Unit = runBlocking {
        for ((code, expected) in listOf(401 to BeeProblem.AUTH, 403 to BeeProblem.DENIED,
                200 to BeeProblem.LEDGER_UNAVAILABLE)) {
            val fake = BeeFixture()
            val model = fake.start(this)
            model.open()
            model.idle()
            model.populatePrivateData()
            model.dismiss()
            model.prepare()
            val frozen = model.preview!!
            fake.intercept = { tool, _, frame ->
                when {
                    tool != "create_transaction" -> null
                    code == 200 -> fake.payload(frame, JSONObject("""{"status":"ledger_not_found",
                        "message":"Ledger not found or has been deleted: opaque","ledger_id":"alpha"}"""))
                    else -> Response.Builder().request(BeeHttp.request(fake.connection, frame, "2025-06-18"))
                        .protocol(Protocol.HTTP_1_1).code(code).message("denied").body("".toResponseBody())
                        .build().use { BeeHttp.decode(it, false) }
                }
            }
            val before = fake.frames.size
            model.confirm()
            model.idle()
            model.assertContentCleared()
            assertEquals(expected, model.problem)
            assertEquals(before + if (code == 200) 3 else 2, fake.frames.size)
            if (code != 200) assertNull(model.books)
            assertEquals(Pending(frozen), model.pending)
            assertEquals(model.pending, fake.saved!!.pending)
            assertEquals(fake.connection.identity, fake.saved!!.connection.identity)
            model.confirm()
            model.newEntry()
            assertNull(model.draft)
            model.clear()
            model.idle()
            assertEquals(BeeProblem.LOCKED, model.problem)
            fake.intercept = { tool, args, frame ->
                if (tool == "get_bookkeeping_context" && args.has("ledger_id")) fake.missing(frame) else null
            }
            model.inspectPending()
            model.idle()
            model.assertContentCleared()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            assertEquals(Pending(frozen), model.pending)
            assertEquals(model.pending, fake.saved!!.pending)
            assertEquals(1, fake.attempts)
        }
    }

    @Test fun pendingOwnerRemovedBetweenContextAndResponseNeverShowsReturnedEntries(): Unit = runBlocking {
        val fake = BeeFixture().apply { loseReceipt = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        model.confirm()
        model.idle()
        val marker = model.pending!!
        fake.intercept = { tool, _, frame ->
            if (tool == "list_transactions") {
                fake.editContext = { data ->
                    data.getJSONArray("ledgers").getJSONObject(0).put("owner_user_id", "owner-b")
                    data.getJSONObject("dictionary").put("owner_user_id", "owner-b")
                }
                fake.transactions(frame, marker.instant)
            } else null
        }
        model.inspectPending()
        model.idle()
        assertEquals(1, fake.calls("list_transactions").size)
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        model.assertContentCleared()
        assertEquals(marker, model.pending)
        assertEquals(marker, fake.saved!!.pending)
        assertEquals(1, fake.attempts)
    }

    @Test fun fixedReportAndLocalMonthHaveDistinctVerifiedCoverageAndOnlyOneNovemberMatch(): Unit = runBlocking {
        val fake = BeeFixture().apply { fallBackNovember() }
        val model = fake.start(this)
        model.open()
        model.idle()
        val report = fake.calls("get_analytics_summary").single()
        assertEquals(-240, report.getInt("tz_offset_minutes"))
        assertEquals("2026-11", report.getString("period"))
        assertEquals(0, model.summary!!.count)
        model.go(BeeTab.FLOW)
        model.idle()
        val november = fake.calls("list_transactions").single()
        assertEquals("2026-11-01T00:00-04:00", november.getString("date_from"))
        assertEquals("2026-12-01T00:00-05:00", november.getString("date_to"))
        assertEquals(Instant.parse("2026-12-01T04:30:00Z"), model.page!!.entries.single().time)
        model.period(YearMonth.of(2026, 12))
        model.idle()
        val december = fake.calls("list_transactions").last()
        assertEquals(november.getString("date_to"), december.getString("date_from"))
        assertEquals(0, model.page!!.total)
        assertEquals(0, fake.attempts)
    }

    @Test fun pendingMinuteSurvivesLostReceiptReopeningAndServerTimeZoneChange(): Unit = runBlocking {
        val fake = BeeFixture().apply { fallBackNovember(); loseReceipt = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.newEntry()
        model.draft = model.draft!!.copy(amount = "12.30", categoryId = "cat1")
        model.review()
        val original = model.preview!!.instant
        assertEquals(Instant.parse("2026-12-01T04:30:00Z"), original)
        model.confirm()
        model.idle()
        val marker = model.pending!!
        assertEquals(BeeProblem.UNKNOWN, model.problem)
        assertEquals(original, marker.instant)
        fake.editContext = { data ->
            data.put("time_zone", "Asia/Tokyo")
            data.getJSONArray("ledgers").getJSONObject(0).put("month_start_day", 1)
        }
        val again = fake.start(this)
        again.open()
        again.idle()
        again.inspectPending()
        again.idle()
        assertNull(again.problem)
        assertEquals(1, fake.calls("get_analytics_summary").size)
        assertEquals(YearMonth.of(2026, 12), again.window!!.month)
        val focused = fake.calls("list_transactions").single()
        assertEquals("expense", focused.getString("tx_type"))
        assertEquals("2026-12-01T04:30Z", focused.getString("date_from"))
        assertEquals("2026-12-01T04:31Z", focused.getString("date_to"))
        assertEquals(original, again.page!!.entries.single().time)
        assertEquals(marker, fake.saved!!.pending)
        again.refresh()
        again.idle()
        assertEquals(original, again.page!!.entries.single().time)
        assertEquals(original, again.filter.reviewInstant)
        again.search(Filter())
        again.idle()
        assertNull(again.filter.reviewInstant)
        assertEquals("2026-12-01T00:00+09:00", fake.calls("list_transactions").last().getString("date_from"))
        assertEquals(marker, again.pending)
        again.inspectPending()
        again.idle()
        again.sheet = BeeSheet.PENDING
        again.acknowledge()
        again.idle()
        assertNull(again.filter.reviewInstant)
        assertNull(fake.saved!!.pending)
        assertEquals(1, fake.attempts)
    }

    @Test fun emptyOrOutOfRangePendingMinuteKeepsLockAndDoesNotLeakIntoOtherTabs(): Unit = runBlocking {
        val fake = BeeFixture().apply { loseReceipt = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        model.confirm()
        model.idle()
        val marker = model.pending!!
        var at: Instant? = marker.instant.plusSeconds(60)
        fake.intercept = { tool, _, frame -> if (tool == "list_transactions") fake.transactions(frame, at) else null }
        model.inspectPending()
        model.idle()
        assertEquals(BeeProblem.CHANGED, model.problem)
        assertNull(model.page)
        at = null
        model.inspectPending()
        model.idle()
        assertNull(model.problem)
        assertTrue(model.page!!.entries.isEmpty())
        assertEquals(marker, model.pending)
        model.go(BeeTab.SUMMARY)
        model.idle()
        assertNull(model.page)
        assertEquals(Filter(), model.filter)
        assertNotNull(model.summary)
        assertEquals(marker, fake.saved!!.pending)
        model.newEntry()
        assertNull(model.draft)
        assertEquals(1, fake.attempts)
    }

    @Test fun swappedSharedBookCannotPublishSummaryRowsOrBudgetsFromASecondOwner(): Unit = runBlocking {
        for (target in listOf("get_analytics_summary", "list_transactions", "list_budgets")) {
            val fake = BeeFixture().apply { multi = true }
            val model = fake.start(this)
            model.open()
            model.idle()
            fake.intercept = { tool, _, _ ->
                if (tool == target) fake.editContext = { data ->
                    data.getJSONArray("ledgers").getJSONObject(1).put("owner_user_id", "new-owner")
                    data.optJSONObject("dictionary")?.put("owner_user_id", "new-owner")
                }
                null
            }
            model.choose("beta")
            model.idle()
            if (target != "get_analytics_summary") {
                assertNotNull(model.summary)
                model.go(if (target == "list_transactions") BeeTab.FLOW else BeeTab.LIBRARY)
                model.idle()
            }
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            model.assertContentCleared()
            assertTrue(fake.writes.isEmpty())
        }
    }

    @Test fun accountBalancesRequireTheSelectedOwnerEvenWhenExternalIdMatches(): Unit = runBlocking {
        for (owner in listOf("other", null)) {
            val fake = BeeFixture()
            val model = fake.start(this)
            model.open()
            model.idle()
            fake.intercept = { tool, _, frame ->
                if (tool == "get_account_balances") {
                    val value = JSONObject("""{"accounts":[{"account_id":"account1","name":"合成账户",
                        "currency":"CNY","balance":23,"income":25,"expense":2}],
                        "coverage":{"ledger_ids":["alpha"]}}""")
                    value.getJSONArray("accounts").getJSONObject(0).put("owner_user_id", owner)
                    fake.payload(frame, value)
                } else null
            }
            model.go(BeeTab.LIBRARY)
            model.idle()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            model.assertContentCleared()
            assertTrue(fake.calls("list_budgets").isEmpty())
        }
    }

    @Test fun successfulLookingReceiptCannotReleaseLockAfterOwnerChange(): Unit = runBlocking {
        val fake = BeeFixture()
        val model = fake.start(this)
        model.open()
        model.idle()
        model.prepare()
        val marker = Pending(model.preview!!)
        fake.intercept = { tool, _, _ ->
            if (tool == "create_transaction") fake.editContext = { data ->
                data.getJSONArray("ledgers").getJSONObject(0).put("owner_user_id", "after-create")
                data.getJSONObject("dictionary").put("owner_user_id", "after-create")
            }
            null
        }
        model.confirm()
        model.idle()
        assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
        model.assertContentCleared()
        assertEquals(marker, model.pending)
        assertEquals(marker, fake.saved!!.pending)
        assertEquals(1, fake.calls("get_analytics_summary").size)
        assertEquals(1, fake.attempts)
    }

    @Test fun writePayloadRequiresAnIdentifiablePersonalLedger() {
        val books = BeeData.context(BeeFixture().context("alpha"), "alpha")
        val draft = Draft(EntryType.EXPENSE, "5.20", "cat1", null, LocalDateTime.parse("2026-04-14T10:15"))
        val ok = requireNotNull(Preview.make(books, draft))
        assertEquals("alpha", BeeData.arguments(ok).getString("ledger_id"))
        for (invalid in listOf(ok.ledger.copy(shared = true), ok.ledger.copy(named = false),
                ok.ledger.copy(ownerId = null))) {
            val failure = runCatching { BeeData.arguments(ok.copy(ledger = invalid)) }.exceptionOrNull()
            assertEquals(BeeProblem.DENIED, (failure as BeeFailure).problem)
        }
    }

    @Test fun expandingPendingMinuteOrPagingCannotShowReplacementLedgerUnderOriginalTitle(): Unit = runBlocking {
        for (pageTwo in listOf(false, true)) {
            val fake = BeeFixture().apply { loseReceipt = true }
            val model = fake.start(this)
            model.open()
            model.idle()
            model.prepare()
            model.confirm()
            model.idle()
            val marker = model.pending!!
            model.inspectPending()
            model.idle()
            assertEquals(marker.instant, model.page!!.entries.single().time)
            if (pageTwo) {
                model.search(Filter())
                model.idle()
                assertEquals("page-b", model.page!!.cursor)
            }
            fake.editContext = { data ->
                data.getJSONArray("ledgers").getJSONObject(0).put("name", "另一本账")
                    .put("owner_user_id", "owner-b").put("shared", true)
                data.put("role", "editor").getJSONObject("dictionary").put("owner_user_id", "owner-b")
            }
            if (pageTwo) model.more() else model.search(Filter())
            model.idle()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            model.assertContentCleared()
            assertEquals(marker, model.pending)
            assertEquals(marker, fake.saved!!.pending)
            assertEquals(1, fake.attempts)

            // Explicitly opening the replacement is allowed. It must not unlock or review the original.
            model.choose("alpha")
            model.idle()
            assertEquals("另一本账", model.ledger!!.name)
            assertEquals("owner-b", model.books!!.verifiedOwner)
            assertFalse(model.books!!.canWrite)
            model.go(BeeTab.FLOW)
            model.idle()
            assertNotNull(model.page)
            val before = fake.calls("list_transactions").size
            model.inspectPending()
            model.idle()
            assertEquals(before, fake.calls("list_transactions").size)
            assertEquals(marker, model.pending)
            assertEquals(1, fake.attempts)
        }
    }

    @Test fun personalReadsAlsoRecheckOwnerWhenAResponseOmitsIt(): Unit = runBlocking {
        for (target in listOf("get_analytics_summary", "list_transactions", "list_budgets")) {
            val fake = BeeFixture()
            val model = fake.start(this)
            model.open()
            model.idle()
            fake.intercept = { tool, _, _ ->
                if (tool == target) fake.editContext = { data ->
                    data.getJSONArray("ledgers").getJSONObject(0).put("owner_user_id", "owner-b")
                    data.getJSONObject("dictionary").put("owner_user_id", "owner-b")
                }
                null
            }
            when (target) {
                "get_analytics_summary" -> model.period(YearMonth.of(2026, 3))
                "list_transactions" -> model.go(BeeTab.FLOW)
                else -> model.go(BeeTab.LIBRARY)
            }
            model.idle()
            assertEquals(BeeProblem.LEDGER_UNAVAILABLE, model.problem)
            model.assertContentCleared()
            assertTrue(fake.writes.isEmpty())
        }
    }

    @Test fun refreshingFocusedMinuteRecomputesPeriodAfterZoneAndStartDayChangesOnlyForReview(): Unit = runBlocking {
        val fake = BeeFixture().apply { fallBackNovember(); loseReceipt = true }
        val model = fake.start(this)
        model.open()
        model.idle()
        model.newEntry()
        model.draft = model.draft!!.copy(amount = "12.30", categoryId = "cat1")
        model.review()
        model.confirm()
        model.idle()
        val marker = model.pending!!
        model.inspectPending()
        model.idle()
        assertEquals(YearMonth.of(2026, 11), model.window!!.month)
        assertEquals(marker.instant, model.page!!.entries.single().time)
        var day = 1
        fake.editContext = { data ->
            data.put("time_zone", "Asia/Tokyo")
            data.getJSONArray("ledgers").getJSONObject(0).put("month_start_day", day)
        }
        model.refresh()
        model.idle()
        assertEquals(marker.instant, model.filter.reviewInstant)
        assertEquals(YearMonth.of(2026, 12), model.window!!.month)
        model.search(Filter())
        model.idle()
        assertEquals("2026-12-01T00:00+09:00", fake.calls("list_transactions").last().getString("date_from"))
        assertEquals(marker.instant, model.page!!.entries.single().time)
        model.inspectPending()
        model.idle()
        day = 10
        model.refresh()
        model.idle()
        assertEquals(YearMonth.of(2026, 11), model.window!!.month)
        model.search(Filter())
        model.idle()
        assertEquals("2026-11-10T00:00+09:00", fake.calls("list_transactions").last().getString("date_from"))
        assertEquals(marker.instant, model.page!!.entries.single().time)
        model.period(YearMonth.of(2025, 5))
        model.idle()
        day = 1
        model.refresh()
        model.idle()
        assertEquals(YearMonth.of(2025, 5), model.window!!.month)
        assertEquals(marker, model.pending)
        assertEquals(1, fake.attempts)
    }
}
