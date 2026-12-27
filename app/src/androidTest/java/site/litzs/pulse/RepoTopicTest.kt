package site.litzs.pulse

import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.TopicSource
import site.litzs.pulse.ui.TopicDesk
import site.litzs.pulse.ui.TopicDeskState
import site.litzs.pulse.ui.theme.ChajianTheme

/** Local fixtures only. Do not sign in, fetch a public feed or publish an article. */
class RepoTopicTest {
    @get:Rule(order = 1) val failureFrame = FailureFrame()
    @get:Rule val ui = createComposeRule()
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val site = "https://studio.example.invalid"
    private val uid = "00000000-0000-4000-8000-000000000001"
    private val fields = TopicFields(stage = TopicStage.TRIED, tried = true, selected = true,
        score = 8, tag = "工具", note = "合成私人笔记", summary = "合成摘要",
        referenceUrl = "https://example.invalid/link", imageUrl = "https://example.invalid/image.png")

    @Before fun sandbox() {
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        check(Part.BLOG.enabled(ctx))
        BlogStudio.forget()
    }

    @After fun disconnect() { BlogStudio.forget() }

    private fun topic(version: Int): JSONObject = fields.json()
        .put("repo", "Demo/Example").put("source", "radar").put("id", uid).put("version", version)
        .put("publishedIn", JSONArray().put(JSONObject().put("title", "合成文章").put("path", "/demo")))
        .put("drafts", JSONArray().put(JSONObject().put("title", "合成草稿").put("id", "demo")))

    private fun reply(r: Request, contents: JSONObject, status: Int = 200): Response = Response.Builder()
        .request(r).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .apply {
            if (r.url.encodedPath.endsWith("/login"))
                header("Set-Cookie", "studio_session=fixture; Secure; HttpOnly; Path=/")
        }.body(contents.toString().toResponseBody()).build()

    private fun Request.data(): JSONObject {
        val buffer = Buffer()
        checkNotNull(body).writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test fun cookieCrudAcceptsOnlyEditableFieldsAndFailsClosedOnOldServers(): Unit = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        var code = 200
        var schema = 1
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            requests += r
            val value = when (r.method) {
                "GET" -> JSONObject().put("schema", schema).put("items", JSONArray().put(topic(1)))
                "PUT" -> topic(2).put("score", JSONObject.NULL)
                else -> topic(1)
            }
            reply(r, value, code)
        }.build()
        val studio = BlogStudio.create(site, engine)
        studio.login("fixture", "")
        assertEquals(1, requests.size)
        requests.clear()
        val read = studio.topics(ctx).single()
        assertEquals(fields, read.draft.fields)
        assertEquals(listOf("合成文章"), read.publishedIn)
        assertEquals(listOf("合成草稿"), read.drafts)
        val fresh = TopicDraft("Demo/Example", TopicSource.RADAR, fields, site)
        val saved = studio.saveTopic(ctx, fresh).draft
        val updated = studio.saveTopic(ctx, saved.copy(fields = fields.copy(score = null))).draft
        assertEquals(2, updated.version)
        assertNull(updated.fields.score)
        assertEquals(listOf("GET", "POST", "PUT"), requests.map { it.method })
        assertTrue(requests.all { it.header("Cookie") == "studio_session=fixture" && it.header("Origin") == site &&
            it.header("X-Studio") == "1" && it.url.host == "studio.example.invalid" })
        assertEquals("/api/studio/repo-topics/$uid", requests.last().url.encodedPath)
        val editable = setOf("stage", "tried", "selected", "score", "tag", "summary", "note", "referenceUrl", "imageUrl")
        assertEquals(editable + setOf("repo", "source"), requests[1].data().keys().asSequence().toSet())
        val payload = requests.last().data()
        assertEquals(editable + "version", payload.keys().asSequence().toSet())
        assertEquals(1, payload.getInt("version"))
        assertTrue(payload.has("score") && payload.isNull("score"))
        assertTrue(runCatching { studio.saveTopic(ctx, fresh.copy(site = "https://other.invalid")) }.isFailure)
        assertEquals(3, requests.size)
        code = 409
        for (conflict in listOf(fresh, saved))
            assertEquals(409, (runCatching { studio.saveTopic(ctx, conflict) }.exceptionOrNull() as StudioError).status)
        code = 404
        assertEquals(404, (runCatching { studio.topics(ctx) }.exceptionOrNull() as StudioError).status)
        code = 200
        schema = 2
        assertTrue(runCatching { studio.topics(ctx) }.exceptionOrNull() is StudioError)
        assertSame(studio, BlogStudio.active)
        code = 401
        assertTrue(runCatching { studio.topics(ctx) }.isFailure)
        assertNull(BlogStudio.active)
        val count = requests.size
        assertTrue(runCatching { studio.saveTopic(ctx, fresh) }.isFailure)
        assertEquals(count, requests.size)
    }

    @Test fun phoneUsesOnlySignedDocumentEnvelopeForAllThreeOperations(): Unit = runBlocking {
        val prefs = ctx.getSharedPreferences("litz_local_routes_v1", 0)
        val original = prefs.getString("blog", null)
        val origin = "https://test.invalid"
        val requests = CopyOnWriteArrayList<Request>()
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            requests += r
            val envelope = JSONObject(r.data().getString("document"))
            val body = when (envelope.getString("method")) {
                "GET" -> JSONObject().put("schema", 1).put("items", JSONArray())
                "POST" -> topic(1)
                else -> topic(2)
            }
            reply(r, body)
        }.build()
        try {
            prefs.edit().putString("blog", origin).commit()
            val (studio, documents) = BlogStudio.connectPhoneDocuments(ctx, engine)
            assertTrue(documents.isEmpty())
            assertSame(studio, BlogStudio.active)
            assertTrue(studio.topics(ctx).isEmpty())
            val one = studio.saveTopic(ctx, TopicDraft("Demo/Example", TopicSource.RADAR, fields, origin))
            studio.saveTopic(ctx, one.draft)
            assertTrue(requests.all { it.method == "POST" && it.url.toString() == "$origin/api/studio/device-documents" &&
                it.header("Cookie") == null && it.header("Authorization") == null && it.header("X-Pulse-Sig") != null })
            assertEquals(4, requests.map { it.header("X-Pulse-Nonce") }.distinct().size)
            val docs = requests.map { JSONObject(it.data().getString("document")) }
            assertEquals(listOf("/documents", TOPIC_PATH, TOPIC_PATH, "$TOPIC_PATH/$uid"), docs.map { it.getString("path") })
            assertEquals(listOf("GET", "GET", "POST", "PUT"), docs.map { it.getString("method") })
            assertTrue(docs.drop(1).none { it.optJSONObject("payload")?.has("action") == true })
            prefs.edit().putString("blog", "https://other.invalid").commit()
            assertTrue(runCatching { studio.topics(ctx) }.isFailure)
            assertEquals(4, requests.size)
            assertNull(BlogStudio.active)
        } finally {
            prefs.edit().putString("blog", original).commit()
        }
    }

    @Test fun replacingSessionInvalidatesInflightResponseAndDisablingKeepsLocalDrafts(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = TopicDrafts(ctx)
        val initial = TopicDraft("Demo/Isolation", TopicSource.STARS, fields, site)
        val next = initial.copy(fields = fields.copy(note = "第二份本机笔记"))
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            if (r.method == "GET") {
                entered.countDown()
                release.await(6, TimeUnit.SECONDS)
            }
            reply(r, JSONObject().put("schema", 1).put("items", JSONArray().put(topic(1))))
        }.build()
        val first = BlogStudio.create(site, engine)
        val second = BlogStudio.create("https://second.example.invalid", engine)
        val closing = TopicDraft("Demo/BeforeStop", TopicSource.STARS, site = second.site)
        try {
            store.replace(null, initial)
            store.replace(initial, next)
            assertTrue(runCatching { store.replace(initial, null) }.isFailure)
            assertTrue(store.list(null).none { it.local == next.local })
            assertTrue(store.list(second.site).none { it.local == next.local })
            first.login("fixture", "")
            val pending = async(Dispatchers.IO) { runCatching { first.topics(ctx) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            second.login("fixture", "")
            release.countDown()
            assertTrue(pending.await().isFailure)
            assertSame(second, BlogStudio.active)
            val state = TopicDeskState(ctx, this, second)
            state.edit(closing)
            val edit = checkNotNull(state.editor)
            edit.value = closing.copy(fields = fields)
            assertNull(edit.stored)
            Part.BLOG.change(ctx, false)
            state.stop()
            withTimeout(8_000) { while (edit.stored == null) delay(10) }
            assertFalse(Part.BLOG.enabled(ctx))
            assertNull(BlogStudio.active)
            assertTrue(runCatching { second.topics(ctx) }.isFailure)
            assertTrue(runCatching { store.replace(next, null) }.isFailure)
            Part.BLOG.change(ctx, true)
            assertEquals(next, store.list(site).single { it.local == next.local })
            assertTrue(store.list(site).none { it.local == closing.local })
            assertEquals(edit.value, store.list(second.site).single { it.local == closing.local })
        } finally {
            release.countDown()
            if (!Part.BLOG.enabled(ctx)) Part.BLOG.change(ctx, true)
            store.list(site).firstOrNull { it.local == initial.local }?.let { store.replace(it, null) }
            store.list(second.site).firstOrNull { it.local == closing.local }?.let { store.replace(it, null) }
        }
    }

    @Test fun forbiddenHidesRemoteTopicsAndDetailsButKeepsSessionAndSealedEdit(): Unit = runBlocking {
        val store = TopicDrafts(ctx)
        val requests = CopyOnWriteArrayList<Request>()
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            requests += r
            val data = when {
                r.url.encodedPath.endsWith("/documents") -> JSONObject().put("items", JSONArray())
                r.method == "GET" -> JSONObject().put("schema", 1).put("items", JSONArray().put(topic(1)))
                else -> JSONObject()
            }
            reply(r, data, if (r.method == "PUT") 403 else 200)
        }.build()
        val studio = BlogStudio.create(site, engine)
        studio.login("fixture", "")
        val state = TopicDeskState(ctx, this, studio)
        suspend fun settle() = withTimeout(10_000) { while (state.busy) delay(10) }
        state.load(null)
        settle()
        state.refresh()
        settle()
        val prior = checkNotNull(state.remote).single().draft
        val revised = prior.copy(fields = fields.copy(note = "权限撤回前的修改"))
        try {
            state.edit(prior)
            val edit = checkNotNull(state.editor)
            edit.value = revised
            state.sync(edit, revised)
            settle()
            assertNull(state.remote)
            assertNull(state.editor)
            assertTrue(state.refreshRequired && studio.topicPermission.value.denied)
            assertTrue(state.local.orEmpty().none { it.id == prior.id })
            assertSame(studio, BlogStudio.active)
            assertTrue(studio.articles().isEmpty())
            assertEquals(revised, store.list(site).single { it.local == prior.local })
            state.load(null)
            settle()
            assertTrue(state.local.orEmpty().none { it.id == prior.id })
            assertTrue(runCatching { studio.saveTopic(ctx, revised) }.isFailure)
            assertEquals(1, requests.count { it.method == "PUT" })
            state.refresh()
            settle()
            assertFalse(studio.topicPermission.value.denied)
            assertEquals(revised, state.local.orEmpty().single { it.local == prior.local })
        } finally {
            store.list(site).firstOrNull { it.local == prior.local }?.let { store.replace(it, null) }
        }
    }

    @Test fun staleConfirmationKeepsLocalNoteAndRequiresFreshComparison(): Unit = runBlocking {
        val store = TopicDrafts(ctx)
        val requests = CopyOnWriteArrayList<Request>()
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val payload = when (r.method) {
                "GET" -> JSONObject().put("schema", 1).put("items",
                    JSONArray().put(topic(if (requests.any { it.method == "PUT" }) 2 else 1)))
                else -> JSONObject()
            }
            requests += r
            reply(r, payload, if (r.method == "PUT") 409 else 200)
        }.build()
        val studio = BlogStudio.create(site, engine)
        studio.login("fixture", "")
        requests.clear()
        val state = TopicDeskState(ctx, this, studio)
        suspend fun settle() = withTimeout(10_000) { while (state.busy) delay(10) }
        state.load(null)
        settle()
        assertTrue(requests.isEmpty())
        state.refresh()
        settle()
        val prior = checkNotNull(state.remote).single().draft
        val revised = prior.copy(fields = fields.copy(note = "尚未同步的试用记录"))
        try {
            state.edit(prior)
            val edit = checkNotNull(state.editor)
            edit.value = revised
            state.sync(edit, revised)
            settle()
            assertTrue(state.refreshRequired)
            assertTrue(state.warning.contains("已保留"))
            assertEquals(revised, store.list(site).single { it.local == prior.local })
            state.refresh()
            settle()
            assertFalse(state.refreshRequired)
            assertEquals(revised, checkNotNull(state.editor).value)
            assertEquals(2, checkNotNull(state.remote).single().draft.version)
            // Reusing the stale confirmation must fail without attempting an overwrite.
            state.sync(edit, revised)
            settle()
            assertEquals(listOf("GET", "PUT", "GET"), requests.map { it.method })
            assertEquals(revised, store.list(site).single { it.local == prior.local })
            val archived = TopicFields.parse(fields.copy(stage = TopicStage.ARCHIVED).forStudio().json())
            assertFalse(archived.selected)
            assertTrue(TopicFields.parse(fields.copy(tried = false).forStudio().json()).tried)
        } finally {
            store.list(site).firstOrNull { it.local == prior.local }?.let { store.replace(it, null) }
        }
    }

    @Test fun discoveryDateIsReadOnlyAndLegacyCreationTimeUsesTheDisplayZone() {
        val utc = "2026-03-15T23:45:00.000Z"
        val east = ZoneOffset.ofHours(8)
        val west = ZoneOffset.ofHours(-7)
        val entry = topic(1).put("createdAt", utc).put("discoveredOn", "2024-02-29")
        val list = JSONObject().put("schema", 1).put("items", JSONArray().put(entry))
        val row = RepoTopic.list(list, site).single()
        assertEquals("发现 2024-02-29", row.dateLabel(east))
        assertEquals(row.dateLabel(east), row.dateLabel(west))
        val fresh = TopicDraft("Demo/Example", TopicSource.RADAR, fields, site)
        assertEquals("发现 2024-02-29", RepoTopic.receipt(entry, fresh).dateLabel(east))
        val legacy = topic(2).put("createdAt", utc)
        val saved = RepoTopic.receipt(legacy, row.draft)
        assertEquals("入库 2026-03-16", saved.dateLabel(east))
        assertEquals("入库 2026-03-15", saved.dateLabel(west))
        for (bad in listOf("", "2025-02-29", "2026-3-15", utc, JSONObject.NULL, 42)) {
            assertEquals("入库 2026-03-16", RepoTopic.parse(legacy.put("discoveredOn", bad), site).dateLabel(east))
        }
        assertNull(RepoTopic.receipt(topic(1), fresh).dateLabel(east))
        assertNull(RepoTopic.parse(topic(1).put("createdAt", "invalid").put("discoveredOn", ""), site).dateLabel(east))
        for (obj in listOf(fresh.request(site), row.draft.request(site), row.draft.localCopy(), row.draft.fields.json())) {
            assertFalse(obj.has("createdAt"))
            assertFalse(obj.has("discoveredOn"))
        }
    }

    @Test fun receiptChecksEveryEditableValueAndIdentityWithoutNormalizingTheResponse() {
        val prior = RepoTopic.parse(topic(1), site).draft
        val changed = mapOf<String, Any>(
            "repo" to "Example/Other", "source" to "manual",
            "id" to "00000000-0000-4000-8000-000000000002", "version" to 1,
            "stage" to "writing", "tried" to false, "selected" to false, "score" to JSONObject.NULL,
            "tag" to "其他", "note" to "", "summary" to "新摘要",
            "referenceUrl" to "https://example.invalid/Link", "imageUrl" to "https://example.invalid/Image.png",
        )
        for ((key, value) in changed) {
            assertTrue(key, runCatching { RepoTopic.receipt(topic(2).put(key, value), prior) }.exceptionOrNull() is StudioError)
            assertTrue(key, runCatching { RepoTopic.receipt(topic(2).apply { remove(key) }, prior) }.exceptionOrNull() is StudioError)
        }
        val fresh = TopicDraft("Demo/Example", TopicSource.RADAR, fields.copy(
            tried = false, summary = "  ${fields.summary}\n", tag = "  工具 ", note = "\n${fields.note} ",
        ), site)
        assertEquals(uid, RepoTopic.receipt(topic(1), fresh).draft.id)
        assertEquals(fields, TopicFields.parse(fresh.request(site)))
        assertTrue(runCatching { RepoTopic.receipt(topic(1).put("source", "stars"), fresh) }.isFailure)
        assertTrue(runCatching { RepoTopic.receipt(topic(1).put("note", ""), fresh) }.isFailure)
    }

    @Test fun wrongOrIncompletePutReceiptRetainsExactDraftUntilAcknowledged(): Unit = runBlocking {
        val store = TopicDrafts(ctx)
        var puts = 0
        val engine = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val response = when (r.method) {
                "GET" -> JSONObject().put("schema", 1).put("items", JSONArray().put(topic(1)))
                "PUT" -> when (++puts) {
                    1 -> topic(2) // Old score 8 instead of the explicitly requested null.
                    2 -> topic(2).apply { remove("score") }
                    else -> topic(2).put("score", JSONObject.NULL)
                }
                else -> JSONObject()
            }
            reply(r, response)
        }.build()
        val studio = BlogStudio.create(site, engine)
        studio.login("fixture", "")
        val state = TopicDeskState(ctx, this, studio)
        suspend fun settle() = withTimeout(10_000) { while (state.busy) delay(10) }
        state.load(null)
        settle()
        state.refresh()
        settle()
        val prior = checkNotNull(state.remote).single().draft
        val revised = prior.copy(fields = fields.copy(score = null, note = "  ${fields.note}\n"))
        try {
            state.edit(prior)
            val edit = checkNotNull(state.editor)
            edit.value = revised
            repeat(2) {
                state.sync(edit, revised)
                settle()
                assertTrue(state.refreshRequired)
                assertTrue(state.warning.contains("重新读取"))
                assertSame(edit, state.editor)
                assertEquals(revised, store.list(site).single { it.local == revised.local })
                assertEquals(1, checkNotNull(state.remote).single().draft.version)
                state.refresh()
                settle()
            }
            state.sync(edit, revised)
            settle()
            assertEquals(3, puts)
            assertNull(state.editor)
            assertTrue(store.list(site).none { it.local == revised.local })
            assertEquals(revised.fields.forStudio(), checkNotNull(state.remote).single().draft.fields)
        } finally {
            store.list(site).firstOrNull { it.local == revised.local }?.let { store.replace(it, null) }
        }
    }

    @Test fun discardWinsAgainstBothQueuedAndAlreadyStartedFirstAutosave(): Unit = runBlocking {
        val store = TopicDrafts(ctx)
        val state = TopicDeskState(ctx, this, null)
        suspend fun settle() = withTimeout(10_000) { while (state.busy) delay(10) }
        state.load(null)
        settle()
        for (discardFirst in listOf(true, false)) {
            val initial = TopicDraft("Demo/Discard", TopicSource.MANUAL)
            state.edit(initial)
            val edit = checkNotNull(state.editor)
            edit.value = initial.copy(fields = fields)
            assertNull(edit.stored)
            try {
                // Queue both orderings behind the same editor mutex, without timing sleeps.
                val flush: Job
                edit.lock.lock()
                try {
                    if (discardFirst) { state.discard(); yield() }
                    flush = launch(start = CoroutineStart.UNDISPATCHED) { state.autoSave(edit) }
                    if (!discardFirst) { state.discard(); yield() }
                } finally {
                    edit.lock.unlock()
                }
                flush.join()
                settle()
                assertTrue(state.warning.isEmpty())
                assertNull(state.editor)
                assertTrue(edit.discarded)
                state.autoSave(edit) // Late lifecycle flush from the dismissed screen.
                assertTrue(store.list(null).none { it.local == initial.local })
                assertTrue(state.local.orEmpty().none { it.local == initial.local })
            } finally {
                store.list(null).firstOrNull { it.local == initial.local }?.let { store.replace(it, null) }
            }
        }
    }

    @Test fun radarScoreSeedsANewTopicButAnExistingDraftRequiresExplicitAdoption(): Unit = runBlocking {
        val store = TopicDrafts(ctx)
        val initial = TopicDraft("Demo/KeepScore", TopicSource.MANUAL, fields)
        val fromRadar = TopicDraft("demo/keepscore", TopicSource.RADAR, TopicFields(score = 10))
        val state = TopicDeskState(ctx, this, null)
        val before = store.list(null)
        check(before.none { it.repo.equals(initial.repo, true) })
        try {
            store.replace(null, initial)
            state.load(fromRadar)
            withTimeout(10_000) { while (state.busy) delay(10) }
            val edit = checkNotNull(state.editor)
            assertEquals(initial, edit.value)
            assertEquals(10, edit.radarScore)
            assertFalse(edit.dirty)
            state.pick("Demo/NewScore", TopicSource.RADAR, 7)
            val fresh = checkNotNull(state.editor)
            assertEquals(7, fresh.value.fields.score)
            assertNull(fresh.radarScore)
            assertEquals(initial, store.list(null).single { it.local == initial.local })
        } finally {
            store.list(null).firstOrNull { it.local == initial.local }?.let { store.replace(it, null) }
        }
        assertEquals(before, store.list(null))
    }

    @Test fun radarPickerPersistsOnlyChosenRepoAndItsNewNote() {
        val store = TopicDrafts(ctx)
        val repo = "Demo/Chosen"
        val draftNote = "本机试用心得"
        val before = runBlocking { store.list(null) }
        check(before.none { it.repo.equals(repo, true) })
        fun waitFor(matcher: SemanticsMatcher) {
            ui.waitUntil(12_000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
        }
        try {
            ui.setContent { ChajianTheme { TopicDesk {} } }
            waitFor(hasTestTag("topics-page-RADAR"))
            ui.onNodeWithTag("topics-page-RADAR").performScrollTo().performClick()
            ui.onNodeWithText("粘贴链接").performScrollTo().performClick()
            ui.onNodeWithTag("topics-paste").performTextReplacement(
                "https://github.com/$repo?discard=sample\nhttps://github.com/Demo/Other\ndemo/chosen")
            ui.onNodeWithText("识别仓库").performScrollTo().performClick()
            waitFor(hasText("已在本机识别 2 个不同仓库", substring = true))
            assertEquals(before, runBlocking { store.list(null) })
            ui.onNodeWithTag("topics-picker").performScrollToNode(hasText(repo))
            ui.onNodeWithText(repo).performClick()
            waitFor(hasTestTag("topic-note"))
            ui.onNodeWithText("选入下一期").performScrollTo().performClick()
            ui.onNodeWithTag("topic-note").performScrollTo().performTextReplacement(draftNote)
            ui.onNodeWithTag("topic-note").assertTextContains(draftNote)
            ui.onNodeWithTag("topic-sync").assertDoesNotExist()
            // The IME moves the footer outside Compose's clock. Let it settle before one real tap.
            Espresso.closeSoftKeyboard()
            ui.waitForIdle()
            val keep = ui.onNodeWithTag("topic-keep").assertHasClickAction()
            var bounds = keep.fetchSemanticsNode().boundsInRoot
            var settledAt = SystemClock.elapsedRealtime()
            ui.waitUntil(6_000) {
                val now = keep.fetchSemanticsNode().boundsInRoot
                if (bounds != now) {
                    bounds = now
                    settledAt = SystemClock.elapsedRealtime()
                }
                bounds.width > 0 && bounds.height > 0 && SystemClock.elapsedRealtime() - settledAt >= 350
            }
            keep.assertIsDisplayed().assertIsEnabled().performClick()
            waitFor(hasText("已保存到本机，未发送给站点"))
            val stored = runBlocking { store.list(null) }.filterNot { it in before }.single()
            assertEquals(repo, stored.repo)
            assertTrue(stored.fields.selected)
            assertEquals(draftNote, stored.fields.note)
            assertEquals(TopicSource.RADAR, stored.source)
            assertFalse(stored.localCopy().toString().contains("discard"))
        } finally {
            runBlocking { store.list(null).filter { it.repo == repo && it !in before }.forEach { store.replace(it, null) } }
        }
    }
}
