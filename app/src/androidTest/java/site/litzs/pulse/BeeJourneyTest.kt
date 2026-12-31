package site.litzs.pulse

import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.key.Key
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.beecount.*
import site.litzs.pulse.data.Part
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BeeJourneyTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var model: BeeState

    @Before fun isolated() = beeSandbox()

    private fun mount(fake: BeeFixture) {
        ui.setContent {
            val scope = rememberCoroutineScope()
            val state = remember { fake.start(scope).also { model = it } }
            LaunchedEffect(state) { state.open() }
            BeePage(state)
        }
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        ui.waitUntil(15_000) {
            ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        ui.waitForIdle()
    }

    private fun ready() = waitFor(hasContentDescription("刷新账本"))

    private fun scrollTo(matcher: SemanticsMatcher) {
        ready()
        ui.onNodeWithTag("bee-list").performScrollToNode(matcher)
    }

    private fun inList(tag: String) {
        scrollTo(hasTestTag(tag))
        ui.onNodeWithTag(tag).assertIsEnabled().performClick()
        ui.waitForIdle()
    }

    private fun localLibrary(hidden: Boolean): BeeLibrary {
        val now = LocalDateTime.now().withSecond(0).withNano(0)
        val cash = BeeWallet("合成现金", "CNY", initial = requireNotNull(beeUnits("1234.56")),
            type = "现金", rate = "1", icon = 0, color = 3)
        val card = BeeWallet("合成信用卡", "CNY", initial = requireNotNull(beeUnits("-500.00")),
            type = "信用卡", rate = "1", icon = 0, color = 1)
        val food = BeeCategory("餐饮", kind = "expense", budget = 0)
        val rent = BeeCategory("房租", kind = "expense", budget = requireNotNull(beeUnits("2500.78")))
        val entry = BeeRow(kind = "expense", amount = requireNotNull(beeUnits("88.88")),
            currency = "CNY", date = now, category = "餐饮", account = "合成现金", note = "合成流水备注")
        val rule = BeePeriodical(
            template = BeeRow(kind = "expense", amount = requireNotNull(beeUnits("777.70")),
                currency = "CNY", date = now, category = "房租", account = "合成现金", note = "周期合成备注"),
            frequency = "每月", next = now.toLocalDate().plusDays(10), id = "rule-synthetic-1",
        )
        val book = BeeBookData(
            id = "book-synthetic-1", name = "合成账本", currency = "CNY", startDay = 1,
            budget = requireNotNull(beeUnits("5000")), entries = listOf(entry), accounts = listOf(cash, card),
            categories = listOf(food, rent), schedules = listOf(rule),
        )
        return BeeLibrary(books = listOf(book), activeId = book.id, hidden = hidden)
    }

    private fun withLocalVault(hidden: Boolean, block: () -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("sections_v3", 0)
        val hadPart = prefs.contains(Part.BEECOUNT.name)
        val oldPart = prefs.getBoolean(Part.BEECOUNT.name, false)
        val file = File(context.noBackupFilesDir, "bee-local-v1.bin")
        val backup = File(file.path + ".bak")
        val old = if (file.exists()) file.readBytes() else null
        val oldBackup = if (backup.exists()) backup.readBytes() else null
        try {
            prefs.edit().putBoolean(Part.BEECOUNT.name, true).commit()
            file.delete()
            backup.delete()
            runBlocking { BeeLocalVault.save(context, localLibrary(hidden)) }
            block()
        } finally {
            if (old != null) file.writeBytes(old) else file.delete()
            if (oldBackup != null) backup.writeBytes(oldBackup) else backup.delete()
            if (hadPart) prefs.edit().putBoolean(Part.BEECOUNT.name, oldPart).commit()
            else prefs.edit().remove(Part.BEECOUNT.name).commit()
        }
    }

    private fun openLocalArea(area: String) {
        ui.onNodeWithTag("bee-local-tabs").performScrollToNode(hasTestTag("bee-local-area-$area"))
        ui.onNodeWithTag("bee-local-area-$area").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.waitForIdle()
    }

    // The list remembers its offset per tab. A budget action and a tab can both read “设置”.
    private fun localRow(text: String): SemanticsNodeInteraction {
        val list = hasTestTag("bee-local-list")
        ui.onNode(list).performScrollToNode(hasText(text))
        return ui.onNode(hasText(text) and hasAnyAncestor(list))
    }

    private fun closeLocalSheet() {
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.waitForIdle()
    }

    @Test fun selectBookRentSearchAndReadOnlyNavigation() {
        val fake = BeeFixture().apply { multi = true; write = false }
        mount(fake)
        waitFor(hasText("选择账本"))
        ui.onNodeWithText("共享示例").performClick()
        waitFor(hasText("已连接 · 只读"))
        scrollTo(hasText("共享账本仅供查阅", substring = true))
        ui.onNodeWithTag("bee-add").assertDoesNotExist()
        inList("bee-period")
        ui.onNodeWithTag("bee-month-2026-03").performScrollTo().performClick()
        scrollTo(hasText("计入统计 0 笔"))
        inList("bee-period")
        ui.onNodeWithTag("bee-current-month").performScrollTo().performClick()
        inList("bee-rent")
        scrollTo(hasText("租金流水小计", substring = true))
        scrollTo(hasText("已检查 2 / 2 笔", substring = true))
        scrollTo(hasText("命中 标签 · 租房"))
        ui.onNodeWithText("命中 标签 · 租房").performClick()
        waitFor(hasText("流水详情"))
        ui.onNodeWithContentDescription("关闭").performClick()
        inList("bee-filter")
        waitFor(hasTestTag("bee-search"))
        ui.onNodeWithTag("bee-search").performTextInput("合成")
        ui.onNodeWithTag("bee-min").performScrollTo().performTextInput("300")
        ui.onNodeWithTag("bee-max").performScrollTo().performTextInput("20")
        ui.onNodeWithTag("bee-apply").assertIsNotEnabled()
        ui.onNodeWithTag("bee-max").performTextReplacement("360")
        ui.onNodeWithTag("bee-apply").performScrollTo().performClick()
        scrollTo(hasText("已检查 2 / 2 笔", substring = true))
        assertEquals("合成", fake.calls("list_transactions").last().getString("q"))
        // The section headers exist before either response. Hold only the fixture's IO
        // worker until the balance is on screen, then wait for the verified budget.
        val releaseBudget = CountDownLatch(1)
        fake.intercept = { tool, _, _ ->
            if (tool == "list_budgets") check(releaseBudget.await(30, TimeUnit.SECONDS))
            null
        }
        try {
            inList("bee-tab-LIBRARY")
            ui.waitUntil(15_000) { fake.calls("list_budgets").isNotEmpty() }
            assertEquals("beta", fake.calls("get_account_balances").single().getString("ledger_id"))
            assertEquals("beta", fake.calls("list_budgets").single().getString("ledger_id"))
            waitFor(hasText("¥910.00"))
            ui.onNodeWithContentDescription("刷新账本").assertDoesNotExist()
        } finally {
            releaseBudget.countDown()
        }
        ui.waitUntil(15_000) { !model.busy }
        ui.runOnIdle {
            assertNull(model.problem)
            assertEquals(BeeTab.LIBRARY, model.tab)
            assertEquals(1, model.balances?.size)
            assertEquals(1, model.budgets?.size)
        }
        scrollTo(hasText("账户余额"))
        scrollTo(hasText("已用 ¥320.50 / ¥300.00"))
        scrollTo(hasText("超出 ¥20.50"))
        ui.onNodeWithText("超出 ¥20.50").assertIsDisplayed()
        assertTrue(fake.writes.isEmpty())
    }

    private fun selectRentForReview(): SemanticsNodeInteraction {
        ui.onNodeWithTag("bee-category").performScrollTo().performClick()
        waitFor(hasText("居住 / 房租"))
        ui.onNodeWithText("居住 / 房租").performClick()
        ui.waitUntil(15_000) {
            ui.onAllNodes(hasContentDescription("取消选择"))
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        waitFor(hasTestTag("bee-review") and isEnabled())
        return ui.onNodeWithTag("bee-review").performScrollTo().assertIsDisplayed().assertIsEnabled()
    }

    @Test fun onlyFinalConfirmationCanWrite() {
        val fake = BeeFixture()
        mount(fake)
        waitFor(hasTestTag("bee-add") and isEnabled())
        ui.onNodeWithTag("bee-add").performClick()
        waitFor(hasTestTag("bee-amount"))
        ui.onNodeWithTag("bee-amount").performTextInput("12.30")
        ui.onNodeWithTag("bee-review").assertIsNotEnabled()
        selectRentForReview().performClick()
        waitFor(hasTestTag("bee-confirm"))
        assertTrue(fake.writes.isEmpty())
        ui.onNodeWithContentDescription("返回修改").performClick()
        ui.onNodeWithTag("bee-amount").assertTextContains("12.30")
        ui.onNodeWithTag("bee-review").performScrollTo().performClick()
        assertTrue(fake.writes.isEmpty())
        ui.onNodeWithTag("bee-confirm").performScrollTo().performClick()
        waitFor(hasText("已记入", substring = true))
        assertEquals(1, fake.writes.size)
        assertEquals("cat1", fake.writes.single().getString("category_id"))
        assertNull(fake.saved!!.pending)
    }

    @Test fun lostReceiptRequiresVisibleReviewAndCannotBeReplayed() {
        val fake = BeeFixture().apply { fallBackNovember(); loseReceipt = true }
        mount(fake)
        waitFor(hasTestTag("bee-add") and isEnabled())
        scrollTo(hasTestTag("bee-time-boundary"))
        scrollTo(hasText("云端月报结余", substring = true))
        ui.onNodeWithTag("bee-add").performClick()
        waitFor(hasTestTag("bee-amount"))
        ui.onNodeWithTag("bee-amount").performTextInput("19.00")
        // The keyboard may still be moving the form after the separate picker closes.
        // The confirmation test above exercises touch. Here invoke the visible button
        // once so that the lost-receipt path cannot be confused with a missed tap.
        selectRentForReview().performSemanticsAction(SemanticsActions.OnClick)
        waitFor(hasTestTag("bee-confirm"))
        assertTrue(fake.writes.isEmpty())
        ui.onNodeWithTag("bee-confirm").performScrollTo().performClick()
        waitFor(hasTestTag("bee-pending") and isEnabled())
        ui.onNodeWithTag("bee-add").assertDoesNotExist()
        inList("bee-pending")
        waitFor(hasTestTag("bee-inspect"))
        ui.onNodeWithTag("bee-inspect").performScrollTo().performClick()
        scrollTo(hasTestTag("bee-review-minute"))
        ui.onNodeWithTag("bee-period").assertDoesNotExist()
        ui.onNodeWithTag("bee-filter").assertDoesNotExist()
        scrollTo(hasText("已加载 1 / 1 笔", substring = true))
        assertNotNull(fake.saved!!.pending)
        inList("bee-whole-period")
        scrollTo(hasTestTag("bee-period"))
        scrollTo(hasTestTag("bee-time-boundary"))
        inList("bee-pending")
        waitFor(hasTestTag("bee-ack"))
        ui.onNodeWithTag("bee-ack").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("bee-verified").performScrollTo().performClick()
        ui.onNodeWithTag("bee-ack").performScrollTo().assertIsEnabled().performClick()
        waitFor(hasTestTag("bee-add") and isEnabled())
        assertEquals(1, fake.writes.size)
        assertNull(fake.saved!!.pending)
    }

    @Test fun firstMeasureWaitsForTheLedgerBeforeMountingTheList() {
        val fake = BeeFixture()
        ui.setContent {
            val scope = rememberCoroutineScope()
            val state = remember { fake.start(scope).also { model = it } }
            BeePage(state)
        }
        // Hold the initial composition for one layout before opening the synthetic ledger.
        ui.onNodeWithText("正在打开").assertIsDisplayed()
        ui.onNodeWithTag("bee-list").assertDoesNotExist()
        ui.onNodeWithTag("bee-add").assertDoesNotExist()
        ui.onNodeWithContentDescription("记账连接设置").assertDoesNotExist()
        ui.runOnIdle { model.open() }
        ready()
        ui.onNodeWithTag("bee-list").assertIsDisplayed()
        ui.onNodeWithContentDescription("记账连接设置").assertHasClickAction()
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun changingEitherTargetClearsTypedTokenAndPrivateModeHidesExternalActions() {
        val fake = BeeFixture()
        mount(fake)
        waitFor(hasContentDescription("记账连接设置"))
        ui.onNodeWithContentDescription("记账连接设置").performClick()
        waitFor(hasTestTag("bee-link"))
        ui.onNodeWithTag("bee-link").assertIsNotEnabled()
        ui.onNodeWithTag("bee-pat").performScrollTo().performTextInput("bcmcp_demo_candidate")
        ui.onNodeWithTag("bee-link").assertIsEnabled()
        ui.onNodeWithTag("bee-website").performScrollTo().performTextInput("https://console.example.invalid/")
        ui.onNodeWithTag("bee-link").assertIsNotEnabled()
        ui.onNodeWithTag("bee-pat").performScrollTo().performTextInput("bcmcp_demo_candidate")
        ui.onNodeWithTag("bee-link").assertIsEnabled()
        ui.onNodeWithTag("bee-url").performScrollTo()
            .performTextReplacement("LITZBEE1|100.64.0.7|47127|" + "a".repeat(64))
        ui.onNodeWithTag("bee-link").assertIsNotEnabled()
        ui.onNodeWithTag("bee-web-candidate").assertDoesNotExist()
        ui.onNodeWithTag("bee-pat").performScrollTo().performTextInput("bcmcp_private_sample")
        ui.onNodeWithTag("bee-link").performScrollTo().performClick()
        waitFor(hasTestTag("bee-add") and isEnabled())
        ui.onNodeWithTag("bee-list").performScrollToNode(hasText("统计采用账本本位币", substring = true))
        ui.onNodeWithTag("bee-open-web").assertDoesNotExist()
        ui.onNodeWithText("打开原版 App").assertDoesNotExist()
        ui.runOnIdle { assertNull(model.site) }
        assertNotNull(fake.saved!!.connection.privateRoute)
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun afterRevocationRechooseAnAvailableBookWithoutOldRowsOrPermissions() {
        val fake = BeeFixture().apply { multi = true }
        mount(fake)
        waitFor(hasText("选择账本"))
        ui.onNodeWithText("共享示例").performClick()
        inList("bee-tab-FLOW")
        scrollTo(hasText("合成记录"))
        fake.multi = false
        fake.intercept = { tool, args, frame ->
            if (tool == "get_bookkeeping_context" && args.optString("ledger_id") == "beta")
                fake.missing(frame) else null
        }
        ui.onNodeWithContentDescription("刷新账本").performClick()
        waitFor(hasText("选择账本"))
        ui.onNodeWithText("共享示例").assertDoesNotExist()
        ui.onNodeWithText("合成记录").assertDoesNotExist()
        ui.onNodeWithTag("bee-add").assertDoesNotExist()
        ui.onNodeWithTag("bee-tab-FLOW").assertDoesNotExist()
        ui.onNodeWithText("日常示例").performClick()
        waitFor(hasTestTag("bee-add") and isEnabled())
        assertTrue(fake.writes.isEmpty())
    }

    @Test fun legacyLockOffersExternalReviewWithoutInternalLookupOrWrite() {
        val fake = BeeFixture().apply {
            saved = SavedBee(connection, Pending("legacy", "alpha", "原账本示例", "CNY", EntryType.EXPENSE,
                "12.30", java.time.Instant.parse("2026-04-16T01:00:00Z")))
        }
        mount(fake)
        inList("bee-pending")
        waitFor(hasText(BeeProblem.EXTERNAL_REVIEW.messageText))
        ui.onNodeWithTag("bee-inspect").assertDoesNotExist()
        ui.onNodeWithText("在原版网页核对").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("bee-ack").performScrollTo().assertIsNotEnabled()
        assertTrue(fake.calls("list_transactions").isEmpty())
        assertTrue(fake.writes.isEmpty())
        assertNotNull(fake.saved!!.pending)
    }

    @Test fun localUpgradePreservesOldCardsThenProtectsIntervalsAndNewWalletTypes() {
        val sample = localLibrary(hidden = false)
        val old = sample.active.copy(cards = listOf("净资产", "本期收支"), summaryStyle = 0)
        val oldData = BeeLocalJson.encode(sample.replacing(old))
        oldData.remove("cardLead")
        oldData.remove("cardNotifiedOn")
        val original = oldData.getJSONArray("books").getJSONObject(0)
        original.remove("summaryStyle")
        original.getJSONArray("schedules").getJSONObject(0).remove("interval")
        assertEquals(1, original.getInt("schema"))
        val read = BeeLocalJson.library(oldData)
        assertEquals(old, read.active)
        assertEquals(1, read.active.toJson().getInt("schema"))
        assertEquals(1, BeeLocalJson.encode(read).getInt("schema"))
        assertEquals(2, BeeBookData().toJson().getInt("schema"))

        val next = java.time.LocalDate.of(2026, 1, 31)
        val plan = old.schedules.single().copy(interval = 2, next = next, anchor = 31)
        val revised = old.copy(schedules = listOf(plan))
        val extended = read.replacing(revised).copy(cardLead = 2)
        val encoded = BeeLocalJson.encode(extended)
        assertEquals(2, encoded.getInt("schema"))
        assertEquals(2, revised.toJson().getInt("schema"))
        val loaded = BeeLocalJson.library(encoded)
        assertEquals(extended, loaded)
        assertEquals(next.plusMonths(2), loaded.active.schedules.single().following())
        val wallet = BeeWallet("合成车辆", "CNY", type = "车辆")
        assertEquals(2, old.copy(accounts = old.accounts + wallet).toJson().getInt("schema"))
        encoded.put("schema", 3)
        assertTrue(runCatching { BeeLocalJson.library(encoded) }.isFailure)
        assertEquals(1, read.active.schedules.single().interval)
    }

    @Test fun bundlePreviewKeepsTheSourceAndPausesRecoveredPlansBeforeSaving() {
        val original = localLibrary(hidden = false)
        val incoming = original.active.copy(schedules = original.active.schedules.map { it.copy(interval = 2) })
        val item = BeeBundleItem(incoming.name, "copy-1", incoming, "")
        val bad = BeeBundleItem("不能恢复的合成账本", "copy-2", null, "")
        val preview = BeeBundlePreview("desktop", "UTC", "2026-04-17", listOf(item, bad))
        val before = BeeLocalJson.encode(original).toString()
        assertTrue(runCatching { preview.apply(original, setOf(item.id, bad.id)) }.isFailure)
        assertEquals(before, BeeLocalJson.encode(original).toString())
        val restored = preview.apply(original, setOf(item.id))
        assertEquals(2, restored.books.size)
        assertEquals(original.active, restored.books.first())
        assertTrue(original.active.schedules.single().active)
        assertFalse(restored.active.schedules.single().active)
        assertEquals(2, restored.active.schedules.single().interval)
        assertTrue(runCatching { preview.apply(restored, setOf(item.id)) }.isFailure)
        assertEquals(before, BeeLocalJson.encode(original).toString())
    }

    @Test fun savingAfterACardReminderKeepsItsMarkerButRejectsAConcurrentLedgerChange() {
        withLocalVault(hidden = false) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            runBlocking {
                val before = requireNotNull(BeeLocalVault.read(context))
                val marker = "2026-04-17"
                BeeLocalVault.save(context, before.copy(cardNotifiedOn = marker))
                val updated = BeeLocalVault.save(context, before.copy(hidden = true), previous = before)
                assertEquals(marker, updated.cardNotifiedOn)
                assertTrue(updated.hidden)

                val changed = updated.replacing(updated.active.copy(name = "另一笔合成修改"))
                val latest = BeeLocalVault.save(context, changed)
                val stale = runCatching {
                    BeeLocalVault.save(context, updated.copy(hidden = false), previous = updated)
                }.exceptionOrNull()
                assertTrue(stale is BeeRevisionConflict)
                assertEquals(latest, BeeLocalVault.read(context))
            }
        }
    }

    private fun syntheticPhoto(width: Int): BeeReceipt {
        val bitmap = Bitmap.createBitmap(width, width / 2, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        try {
            bitmap.eraseColor(android.graphics.Color.BLUE)
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out))
        } finally { bitmap.recycle() }
        return BeeReceipt("image/jpeg", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }

    @Test fun desktopBundleNormalizesOnlyTransferCaptionsAndResizesEachPhoto() {
        val base = localLibrary(hidden = false).active
        val photo = syntheticPhoto(1800)
        val transfer = BeeRow("transfer", 125_000L, "CNY", LocalDateTime.of(2026, 4, 17, 10, 15),
            account = base.accounts.first().name, toAccount = base.accounts.last().name,
            noBudget = true, noStats = true)
        val plan = base.schedules.single().copy(template = transfer.copy(id = "template"), interval = 2)
        fun desktop(id: String, category: String, target: String, images: Boolean = false): JSONObject {
            val row = transfer.copy(category = category,
                receipt = if (images) photo.copy(extra = listOf(photo)) else null)
            val book = base.copy(id = id, entries = listOf(row, base.entries.single()),
                schedules = listOf(plan.copy(template = plan.template.copy(category = category))),
                coverImage = if (images) photo else null).toJson()
            book.getJSONArray("entries").getJSONObject(0).put("toCurrency", target)
            val schedule = book.getJSONArray("schedules").getJSONObject(0)
            schedule.put("clock", "09:30").getJSONObject("template").put("toCurrency", target)
            return book
        }
        val books = JSONArray().put(desktop("earlier", "转账", "CNY", images = true))
            .put(desktop("current", "", "CNY")).put(desktop("unexpected-label", "房租", "CNY"))
            .put(desktop("wrong-target", "", "USD"))
        val data = JSONObject().put("schema", 1).put("id", "synthetic").put("origin", "desktop")
            .put("zone", "UTC").put("createdAt", "2026-04-17T01:00:00Z").put("books", books)
        val password = beeId()
        val preview = beeBundleOpen(beeSeal(BEE_BUNDLE, data.toString().toByteArray(), password, false), password)
        assertEquals(4, preview.items.size)
        val restored = preview.items.take(2).map { requireNotNull(it.book) }
        for (book in restored) {
            val rule = book.schedules.single()
            assertFalse(rule.active)
            assertEquals(2, rule.interval)
            assertEquals("09:30", rule.template.date.toLocalTime().toString())
            for (entry in listOf(book.entries.first(), rule.template)) {
                assertTrue(entry.transfer && entry.category.isEmpty())
                assertEquals(transfer.toAccount, entry.toAccount)
                assertEquals(transfer.toAmount, entry.toAmount)
            }
            assertEquals("餐饮", book.entries.last().category)
        }
        assertNull(preview.items[2].book)
        assertNull(preview.items[3].book)
        val first = restored.first()
        val photos = requireNotNull(first.entries.first().receipt).images() + requireNotNull(first.coverImage)
        assertEquals(3, photos.size)
        for (saved in photos) {
            assertNotEquals(photo.data, saved.data)
            val bytes = Base64.decode(saved.data, Base64.NO_WRAP)
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            assertTrue(maxOf(opts.outWidth, opts.outHeight) in 1..BEE_RECEIPT_MAX_EDGE)
        }
        val previewBitmap = photo.previewBitmap()
        try { assertTrue(previewBitmap.width in 1..BEE_RECEIPT_MAX_EDGE) }
        finally { previewBitmap.recycle() }
    }

    @Test fun attachmentArchivePreservesNormalizedJpegAtThePhoneLimit() {
        val image = syntheticPhoto(1500)
        val sample = localLibrary(hidden = false).active
        val book = sample.copy(entries = listOf(sample.entries.single().copy(receipt = image)))
        val zip = book.attachmentZip()
        val group = attachmentPackage(zip.inputStream(), book).groups.single()
        assertEquals(0, group.invalid)
        assertEquals(0, group.converted)
        assertEquals(image, group.images)

        val empty = attachmentPackage(zip.inputStream(), sample).groups.single()
        assertEquals(0, empty.matched)
        assertEquals(0, empty.invalid)
        assertEquals(0, empty.converted)
        assertEquals(image, empty.images)
    }

    @Test fun attachmentArchiveConvertsOversizeAndCommentedJpegButKeepsExactLimit() {
        val sample = localLibrary(hidden = false).active
        val image = syntheticPhoto(BEE_RECEIPT_MAX_EDGE)
        val bytes = Base64.decode(image.data, Base64.NO_WRAP)
        val comment = "synthetic-private-comment".toByteArray()
        val marker = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, (comment.size + 2).toByte()) + comment
        val annotated = bytes.copyOfRange(0, 2) + marker + bytes.copyOfRange(2, bytes.size)
        val tagged = BeeReceipt("image/jpeg", Base64.encodeToString(annotated, Base64.NO_WRAP))
        val oversized = syntheticPhoto(BEE_RECEIPT_MAX_EDGE + 2)
        val row = sample.entries.single().copy(receipt = image.copy(extra = listOf(tagged, oversized)))
        val zip = sample.copy(entries = listOf(row)).attachmentZip()
        val group = attachmentPackage(zip.inputStream(), sample).groups.single()
        assertEquals(0, group.invalid)
        assertEquals(2, group.converted)
        val images = requireNotNull(group.images).images()
        assertEquals(3, images.size)
        assertEquals(image, images.first())
        assertNotEquals(tagged, images[1])
        val normalized = Base64.decode(images[1].data, Base64.NO_WRAP)
        assertFalse(normalized.toString(Charsets.ISO_8859_1).contains("synthetic-private-comment"))
        assertNotEquals(oversized, images.last())
    }

    @Test fun lockedSessionDropsFullScreenReceiptBeforeAnotherImageCanAppear() {
        val session = BeePrivacySession(InstrumentationRegistry.getInstrumentation().targetContext)
        session.changed(false)
        val page = mutableIntStateOf(0)
        val photos = syntheticPhoto(160).copy(extra = listOf(syntheticPhoto(240)))
        ui.setContent {
            CompositionLocalProvider(LocalBeePrivacy provides session) {
                Column { LocalReceiptPreview(photos, position = page.intValue, onPosition = { page.intValue = it }) }
            }
        }
        waitFor(hasContentDescription("本笔小票"))
        ui.onNodeWithContentDescription("本笔小票").performClick()
        waitFor(hasContentDescription("放大的本机图片"))
        ui.runOnIdle {
            page.intValue = 1
            session.changed(true)
            session.pause()
            session.result(true)
            assertFalse(session.allowed)
        }
        ui.waitForIdle()
        ui.onAllNodesWithContentDescription("放大的本机图片").assertCountEquals(0)
        ui.onAllNodesWithContentDescription("本笔小票").assertCountEquals(0)
        ui.runOnIdle {
            session.dispose()
            session.result(true)
            assertFalse(session.allowed)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun hiddenNewEntrySavesOnceWithShortcutAndDoesNotOfferContinuation() {
        withLocalVault(hidden = true) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            ui.setContent { BeeLocalDesk(0L, consumed = {}, cloud = {}) }
            waitFor(hasText("合成账本"))
            ui.onNodeWithText("记一笔").performClick()
            waitFor(hasText("确认记入本机"))
            ui.onAllNodesWithText("保存并继续").assertCountEquals(0)
            ui.onAllNodes(hasText("房租") and hasClickAction()).onFirst().performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            val amount = ui.onAllNodes(hasSetTextAction()).onFirst()
            amount.performScrollTo().performClick().performTextReplacement("12.34")
            amount.performKeyInput {
                keyDown(Key.CtrlLeft)
                keyDown(Key.ShiftLeft)
                keyDown(Key.Enter)
                keyUp(Key.Enter)
                keyUp(Key.ShiftLeft)
                keyUp(Key.CtrlLeft)
            }
            waitFor(hasText("已记入「合成账本」"))
            ui.onAllNodesWithText("确认记入本机").assertCountEquals(0)
            val rows = runBlocking { requireNotNull(BeeLocalVault.read(context)).active.entries }
            assertEquals(2, rows.size)
            assertEquals(1, rows.count { it.amount == 123_400L && it.category == "房租" })
        }
    }

    @Test fun localHiddenModeLocksPrefilledEditorsAndRestoresOriginalData() {
        withLocalVault(hidden = true) {
            ui.setContent { BeeLocalDesk(0L, consumed = {}, cloud = {}) }
            waitFor(hasText("合成账本"))
            assertTrue(ui.onAllNodesWithText("••••", substring = true).fetchSemanticsNodes().isNotEmpty())
            ui.onNodeWithContentDescription("显示金额").assertExists()
            ui.onNodeWithText("记一笔").performClick()
            waitFor(hasText("确认记入本机"))
            ui.onAllNodes(hasSetTextAction()).onFirst().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(""))
            )
            ui.onAllNodesWithText("合成流水备注").assertCountEquals(0)
            ui.onAllNodesWithText("周期合成备注").assertCountEquals(0)
            closeLocalSheet()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("确认记入本机").fetchSemanticsNodes().isEmpty() }
            openLocalArea("REPEAT")
            waitFor(hasText("周期记账"))
            waitFor(hasText(BEE_HIDDEN_EDIT_HINT))
            localRow("新建").assertIsEnabled()
            localRow("编辑").assertIsNotEnabled()
            ui.onAllNodesWithText("周期合成备注").assertCountEquals(0)
            ui.onAllNodesWithText("777.70", substring = true).assertCountEquals(0)
            openLocalArea("BUDGET")
            waitFor(hasText("每月总预算"))
            waitFor(hasText(BEE_HIDDEN_EDIT_HINT))
            localRow("修改").assertIsNotEnabled()
            ui.onAllNodesWithText("5000.00", substring = true).assertCountEquals(0)
            localRow("调整").assertIsNotEnabled()
            ui.onAllNodesWithText("2500.78", substring = true).assertCountEquals(0)
            localRow("设置").assertIsEnabled()
            openLocalArea("MONEY")
            waitFor(hasText("我的账户"))
            waitFor(hasText(BEE_HIDDEN_EDIT_HINT))
            localRow("合成现金").assertExists()
            ui.onAllNodesWithContentDescription("编辑合成现金").assertCountEquals(0)
            ui.onAllNodesWithText("1234.56", substring = true).assertCountEquals(0)
            assertTrue(ui.onAllNodesWithText("先显示金额").fetchSemanticsNodes().isNotEmpty())
            ui.onNodeWithContentDescription("显示金额").performClick()
            ui.waitUntil(15_000) {
                ui.onAllNodes(hasContentDescription("隐藏金额"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            ui.waitForIdle()
            ui.onNodeWithTag("bee-local-list").performScrollToNode(hasContentDescription("编辑合成现金"))
            ui.onNodeWithContentDescription("编辑合成现金").performClick()
            waitFor(hasText("编辑账户"))
            ui.onNode(hasSetTextAction() and hasText("1234.56")).assertExists()
            closeLocalSheet()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("编辑账户").fetchSemanticsNodes().isEmpty() }
            openLocalArea("REPEAT")
            localRow("编辑").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasText("编辑周期记账"))
            ui.onNode(hasSetTextAction() and hasText("777.70")).assertExists()
            ui.onNode(hasSetTextAction() and hasText("周期合成备注")).assertExists()
            closeLocalSheet()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("编辑周期记账").fetchSemanticsNodes().isEmpty() }
            openLocalArea("BUDGET")
            localRow("修改").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasSetTextAction() and hasText("5000.00"))
            closeLocalSheet()
            ui.waitUntil(8_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty() }
            localRow("调整").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasSetTextAction() and hasText("2500.78"))
            closeLocalSheet()
        }
    }

    @Test fun localHiddenModeHidesAndLocksExistingFilterAmountPrefill() {
        withLocalVault(hidden = false) {
            ui.setContent { BeeLocalDesk(0L, consumed = {}, cloud = {}) }
            waitFor(hasText("合成账本"))
            openLocalArea("FLOW")
            waitFor(hasText("筛选与搜索"))
            ui.onNodeWithText("筛选与搜索").performClick()
            waitFor(hasText("筛选流水"))
            ui.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextReplacement("12.34")
            ui.onAllNodes(hasSetTextAction())[2].performScrollTo().performTextReplacement("98.76")
            ui.onNodeWithText("应用筛选").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasText("金额区间"))
            ui.onNodeWithContentDescription("隐藏金额").performClick()
            ui.waitUntil(15_000) {
                ui.onAllNodes(hasContentDescription("显示金额"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            waitFor(hasText("筛选与搜索"))
            ui.onNodeWithText("筛选与搜索").performClick()
            waitFor(hasText(BEE_HIDDEN_FILTER_HINT))
            ui.onAllNodesWithText("12.34").assertCountEquals(0)
            ui.onAllNodesWithText("98.76").assertCountEquals(0)
            ui.onNodeWithText("应用筛选").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            waitFor(hasText("金额区间"))
            ui.onNodeWithContentDescription("显示金额").performClick()
            ui.waitUntil(15_000) {
                ui.onAllNodes(hasContentDescription("隐藏金额"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            ui.waitForIdle()
            waitFor(hasText("筛选与搜索"))
            ui.onNodeWithText("筛选与搜索").performClick()
            waitFor(hasText("筛选流水"))
            waitFor(hasSetTextAction() and hasText("12.34"))
            ui.onNode(hasSetTextAction() and hasText("98.76")).assertExists()
            closeLocalSheet()
        }
    }

    @Test fun localOpenGuardBlocksPrefilledPanesUntilAmountsAreShown() {
        withLocalVault(hidden = true) {
            lateinit var state: BeeLocalState
            ui.setContent {
                val context = LocalContext.current.applicationContext
                val scope = rememberCoroutineScope()
                state = remember { BeeLocalState(context, scope) }
                LaunchedEffect(state) { state.load(useDefault = true) }
                Box(Modifier.fillMaxSize())
            }
            ui.waitUntil(15_000) { state.library != null && !state.busy }
            ui.waitForIdle()
            val book = state.book
            val existing = BeePane.Edit(rule = book.schedules.single(), repeat = true)
            val wallet = BeePane.Wallet(book.accounts.first())
            val reconcile = BeePane.Reconcile(book.accounts.first())
            val entry = BeePane.Edit(row = book.entries.single())
            val repayment = BeePane.Edit(repayment = book.accounts.first())
            val cover = BeePane.Book(book.copy(cover = "合成账本说明"))
            val total = BeePane.Limit()
            val category = BeePane.Limit(book.categories.first { it.budget > 0L })
            val blankEntry = BeePane.Edit()
            val blankWallet = BeePane.Wallet()
            ui.runOnIdle {
                assertTrue(state.requiresVisibleAmounts(existing))
                assertTrue(state.requiresVisibleAmounts(entry))
                assertTrue(state.requiresVisibleAmounts(reconcile))
                assertTrue(state.requiresVisibleAmounts(wallet))
                assertTrue(state.requiresVisibleAmounts(total))
                assertTrue(state.requiresVisibleAmounts(category))
                assertFalse(state.requiresVisibleAmounts(blankEntry))
                assertFalse(state.requiresVisibleAmounts(blankWallet))
                for (pane in listOf(existing, entry, wallet, reconcile, repayment, cover, total, category)) {
                    state.open(pane)
                    assertNull(state.pane)
                    assertEquals(BEE_HIDDEN_EDIT_HINT, state.problem)
                }
                state.open(blankEntry)
                assertEquals(blankEntry, state.pane)
                state.back()
                assertNull(state.pane)
                state.open(blankWallet)
                assertEquals(blankWallet, state.pane)
                state.back()
                state.togglePrivacy()
            }
            ui.waitUntil(15_000) { state.hidden == false && !state.busy }
            ui.waitForIdle()
            ui.runOnIdle {
                for (pane in listOf(existing, entry, wallet, reconcile, repayment, cover, total, category)) {
                    assertFalse(state.requiresVisibleAmounts(pane))
                    state.open(pane)
                    assertEquals(pane, state.pane)
                    state.back()
                }
            }
        }
    }
}
