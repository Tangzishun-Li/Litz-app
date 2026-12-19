package site.litzs.pulse

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import site.litzs.pulse.beecount.*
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
}
