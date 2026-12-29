package site.litzs.pulse

import site.litzs.pulse.data.*
import site.litzs.pulse.ui.SubscriptionTask
import site.litzs.pulse.widget.quotaRedrawSchedule
import site.litzs.pulse.widget.quotaWidgetDescription
import org.junit.Assert.*
import org.junit.Test

class QuotaFormatTest {
    @Test fun percentagesAndBalancesUseDifferentUnits() {
        assertEquals("0%",quotaPercent(0.0))
        assertEquals("74.5%",quotaPercent(74.5))
        assertTrue(validBalance("78.80"))
        assertTrue(validBalance("-25"))
        assertFalse(validBalance("NaN"))
    }
    @Test fun elapsedResetIsNotTreatedAsReplenishment() {
        assertEquals("已到重置时间", resetHint(100,100))
        assertEquals("1分钟后重置",resetHint(101,100))
        assertEquals("2天19小时后重置",resetHint(100+67*3600L,100))
    }

    @Test fun currentWindowsKeepWeeklyQuotaWhenTheShortWindowEnds() {
        val short = QuotaWindow("5h", 0.0, 100)
        val weekly = QuotaWindow("7d", 65.0, 200)
        val codex = Subscription("codex-local", "Codex", "", windows = listOf(short, weekly))

        assertEquals(listOf(short, weekly), codex.currentQuotaWindows(99))
        assertEquals(listOf(weekly), codex.currentQuotaWindows(100))
        assertEquals(200L, listOf(codex).nextQuotaReset(100))
        assertTrue(codex.currentQuotaWindows(200).isEmpty())
        assertNull(listOf(codex).nextQuotaReset(200))
        assertEquals(listOf(short, weekly), codex.windows)
    }

    @Test fun anOmittedResetDoesNotTurnAnExplicitZeroIntoMissingData() {
        val zero = QuotaWindow("7d", 0.0)
        val go = Subscription("opencode-go", "OpenCode Go", "", windows = listOf(zero))
        val balance = Subscription("deepseek", "DeepSeek", "", balance = "2.50", currency = "CNY")

        assertEquals(zero, go.currentQuotaWindows(200).single())
        assertTrue(balance.currentQuotaWindows(200).isEmpty())
        assertEquals("2.50", balance.balance)
        assertNull(listOf(go, balance).nextQuotaReset(200))
    }

    @Test fun quotaReadingSeparatesRealZeroMissingStaleAndFailedCache() {
        val now = 1_000_000L
        val zero = Subscription(
            "opencode-go",
            "OpenCode Go",
            "",
            windows = listOf(QuotaWindow("7d", 0.0, now + 3600)),
            measuredAt = now - 10,
        )
        val valid = zero.quotaReading(now)
        assertEquals(Freshness.Valid, valid.freshness)
        assertFalse(valid.failed)
        assertEquals(listOf(0.0), valid.windows.map { it.remaining })
        assertEquals(Freshness.Valid, zero.quotaFreshness(now))

        val missing = zero.copy(measuredAt = null).quotaReading(now)
        assertEquals(Freshness.Missing, missing.freshness)
        assertTrue(missing.windows.isEmpty())
        assertTrue(missing.reason().contains("缺少采样时间"))

        val stale = zero.copy(measuredAt = now - QUOTA_DISPLAY_MAX_AGE_SECONDS - 1).quotaReading(now)
        assertEquals(Freshness.Stale, stale.freshness)
        assertTrue(stale.windows.isEmpty())
        assertTrue(stale.reason().contains("24"))

        val failedFresh = zero.quotaReading(now, failed = true)
        assertEquals(Freshness.Valid, failedFresh.freshness)
        assertTrue(failedFresh.failed)
        assertEquals(listOf(0.0), failedFresh.windows.map { it.remaining })
        val failedStale =
            zero.copy(measuredAt = now - QUOTA_DISPLAY_MAX_AGE_SECONDS - 1)
                .quotaReading(now, failed = true)
        assertTrue(failedStale.failed)
        assertEquals(Freshness.Stale, failedStale.freshness)
        assertTrue(failedStale.windows.isEmpty())

        val codexEdge = zero.copy(
            id = "codex-local",
            measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS,
        )
        assertEquals(Freshness.Valid, codexEdge.quotaReading(now).freshness)
        assertEquals(
            Freshness.Stale,
            codexEdge.copy(measuredAt = codexEdge.measuredAt!! - 1).quotaReading(now).freshness,
        )
        assertEquals(
            Freshness.Valid,
            codexEdge.copy(measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS - 1)
                .copy(id = "deepseek", balance = "1.00", currency = "CNY", windows = emptyList())
                .quotaReading(now).freshness,
        )
    }

    @Test fun codexFreshnessStaysTwoHoursAcrossAlertsWidgetsAndPages() {
        val now = 2_000_000L
        val codexKey = quotaAlertWindowKey("codex-local", "7d", now + 3600)
        val staleCodex =
            Subscription(
                "codex-local",
                "Codex",
                "",
                windows =
                    listOf(
                        QuotaWindow("5h", 0.0, now + 600),
                        QuotaWindow("7d", 5.0, now + 3600),
                    ),
                measuredAt = now - 3 * 60 * 60,
            )
        assertEquals(Freshness.Stale, staleCodex.quotaReading(now).freshness)
        assertTrue(staleCodex.quotaReading(now).windows.isEmpty())
        assertTrue(staleCodex.quotaCardWindows(now).isEmpty())
        val staleScan = scanQuotaAlerts(listOf(staleCodex), emptySet(), now, 20)
        assertTrue(staleScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("codex-local") in staleScan.unavailable)

        val prefs = QuotaAlertPrefs(enabled = true, threshold = 20)
        val active = QuotaAlertState(account = "acct", low = setOf(codexKey), noticeState = "open")
        val held = planQuotaAlert(active, "acct", prefs, staleScan, canDeliver = true)
        assertEquals(QuotaAlertAction.NONE, held.action)
        assertEquals(setOf(codexKey), held.state.low)
        assertEquals("open", held.state.noticeState)

        val other =
            Subscription(
                "go",
                "OpenCode Go",
                "",
                windows = listOf(QuotaWindow("7d", 5.0, now + 3600)),
                measuredAt = now - 3 * 60 * 60,
            )
        assertEquals(Freshness.Valid, other.quotaReading(now).freshness)
        assertEquals(listOf(5.0), other.quotaCardWindows(now).map { it.remaining })
        assertTrue(scanQuotaAlerts(listOf(other), emptySet(), now, 20).low.isNotEmpty())

        val zeroCodex =
            staleCodex.copy(
                windows = listOf(QuotaWindow("7d", 0.0, now + 3600)),
                measuredAt = now - 60,
            )
        assertEquals(Freshness.Valid, zeroCodex.quotaReading(now).freshness)
        assertEquals(listOf(0.0), zeroCodex.quotaCardWindows(now).map { it.remaining })
        assertTrue(scanQuotaAlerts(listOf(zeroCodex), emptySet(), now, 1).low.isNotEmpty())
        assertTrue(quotaWidgetDescription(listOf(zeroCodex), now, emptySet()).contains("剩余 0%"))
        val staleText = quotaWidgetDescription(listOf(staleCodex), now, emptySet())
        assertFalse(staleText.contains("%"))
        assertTrue(staleText.contains("暂无有效读数"))

        val future = staleCodex.copy(measuredAt = now + 1)
        assertEquals(Freshness.Stale, future.quotaReading(now).freshness)
        assertTrue(future.quotaCardWindows(now).isEmpty())
        assertTrue(scanQuotaAlerts(listOf(future), emptySet(), now, 20).unavailable.isNotEmpty())
        val reset = zeroCodex.copy(windows = listOf(QuotaWindow("7d", 0.0, now)))
        assertTrue(reset.quotaCardWindows(now).isEmpty())
        val resetScan = scanQuotaAlerts(listOf(reset), emptySet(), now, 20)
        assertTrue(resetScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("codex-local") in resetScan.unavailable)

        val edge = zeroCodex.copy(measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS)
        assertEquals(Freshness.Valid, edge.quotaReading(now).freshness)
        assertEquals(1, edge.quotaCardWindows(now).size)
        assertTrue(scanQuotaAlerts(listOf(edge), emptySet(), now, 20).low.isNotEmpty())
        val expiredEdge = edge.copy(measuredAt = edge.measuredAt!! - 1)
        assertEquals(Freshness.Stale, expiredEdge.quotaReading(now).freshness)
        assertTrue(expiredEdge.quotaCardWindows(now).isEmpty())
        assertTrue(scanQuotaAlerts(listOf(expiredEdge), emptySet(), now, 20).unavailable.isNotEmpty())
        val otherEdge = other.copy(measuredAt = now - QUOTA_DISPLAY_MAX_AGE_SECONDS)
        assertEquals(Freshness.Valid, otherEdge.quotaReading(now).freshness)
        val otherExpired = other.copy(measuredAt = now - QUOTA_DISPLAY_MAX_AGE_SECONDS - 1)
        assertEquals(Freshness.Stale, otherExpired.quotaReading(now).freshness)
        assertTrue(scanQuotaAlerts(listOf(otherExpired), emptySet(), now, 20).unavailable.isNotEmpty())
    }

    @Test fun staleOrFutureBalanceNeverLooksLikeCurrentBalance() {
        val now = 2_000_000L
        val fresh =
            Subscription(
                "deepseek",
                "DeepSeek",
                "",
                balance = "2.50",
                currency = "CNY",
                measuredAt = now - 60,
            )
        val stale = fresh.copy(measuredAt = now - QUOTA_DISPLAY_MAX_AGE_SECONDS - 1)
        val future = fresh.copy(measuredAt = now + 1)
        assertEquals("余额", quotaBalancePrefix(failed = false, fresh = true))
        assertEquals("上次余额", quotaBalancePrefix(failed = true, fresh = true))
        assertEquals("上次余额", quotaBalancePrefix(failed = false, fresh = false))
        assertTrue(stale.quotaCardWindows(now).isEmpty())
        assertTrue(future.quotaCardWindows(now).isEmpty())
        val freshText = quotaWidgetDescription(listOf(fresh), now, emptySet())
        assertTrue(freshText.contains("余额 2.50 CNY"))
        assertFalse(freshText.contains("上次余额"))
        assertTrue(
            quotaWidgetDescription(listOf(stale), now, emptySet())
                .contains("上次余额 2.50 CNY")
        )
        assertTrue(
            quotaWidgetDescription(listOf(future), now, emptySet())
                .contains("上次余额 2.50 CNY")
        )
        assertTrue(
            quotaWidgetDescription(listOf(fresh), now, setOf("deepseek"))
                .contains("上次余额 2.50 CNY")
        )
    }

    @Test fun staleOrMissingQuotaNeverReportsRecovery() {
        val now = 1_000_000L
        val prefs = QuotaAlertPrefs(enabled = true, threshold = 20)
        val key = quotaAlertWindowKey("go", "7d", now + 3600)
        val low = Subscription(
            "go",
            "Go",
            "",
            windows = listOf(QuotaWindow("7d", 10.0, now + 3600)),
            measuredAt = now - 60,
        )
        val first = planQuotaAlert(
            QuotaAlertState(),
            "acct",
            prefs,
            scanQuotaAlerts(listOf(low), emptySet(), now, 20),
            canDeliver = true,
        )
        assertEquals(QuotaAlertAction.POST_LOW, first.action)
        assertEquals(setOf(key), first.state.low)
        for (stale in listOf(
            low.copy(measuredAt = now - QUOTA_ALERT_MAX_AGE_SECONDS - 1),
            low.copy(measuredAt = null),
            low.copy(windows = listOf(QuotaWindow("7d", 10.0, now - 1))),
        )) {
            val plan = planQuotaAlert(
                first.state,
                "acct",
                prefs,
                scanQuotaAlerts(listOf(stale), emptySet(), now, 20),
                canDeliver = true,
            )
            assertEquals(QuotaAlertAction.NONE, plan.action)
            assertEquals(setOf(key), plan.state.low)
        }
        val recovered = planQuotaAlert(
            first.state,
            "acct",
            prefs,
            scanQuotaAlerts(
                listOf(low.copy(windows = listOf(QuotaWindow("7d", 90.0, now + 3600)))),
                emptySet(),
                now,
                20,
            ),
            canDeliver = true,
        )
        assertEquals(QuotaAlertAction.POST_RECOVERY, recovered.action)
    }

    @Test fun strictLocalTimesRoundTrip() {
        assertEquals("2026-01-19 18:30",quotaTime(parseQuotaTime("2026-01-19 18:30")))
        assertTrue(runCatching{parseQuotaTime("2026-02-30 18:30")}.isFailure)
    }

    @Test fun quotaScopeTracksBindingAndAuthorizationNotDesktopFields() {
        val pairing = Pairing("https://test.invalid/pulse", "fixture-token", "123456")
        val scope = QuotaScope(pairing, "fixture-phone", 4L)

        assertTrue(scope.sameAccount(pairing.copy(rustdeskServer = "relay.invalid", rustdeskKey = "fixture-key"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing.copy(token = "other-token"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing.copy(url = "https://other.invalid/pulse"), "fixture-phone", 4L))
        assertFalse(scope.sameAccount(pairing, "other-phone", 4L))
        assertFalse(scope.sameAccount(pairing, "fixture-phone", 5L))
        assertFalse(scope.sameAccount(null, "fixture-phone", 4L))
        assertTrue(QuotaScope(null, "", 0L).sameAccount(null, null, 0L))
    }

    @Test fun taskShowsScopeFailureAndHidesRecoveredProviderFailure() {
        val previous = SubscriptionTask(message = "old", revision = 3)
        val marked = previous.withFailure("需要重试", "codex-local", true)
        assertEquals("同步失败 · 需要重试", marked.message)
        assertEquals("codex-local", marked.failedProvider)
        assertEquals("同步失败 · 需要重试", marked.messageFor(SettingsState(quotaProviderFailures = setOf("codex-local"))))
        assertEquals("", marked.messageFor(SettingsState()))

        val scopeFailure = previous.withFailure("配对或授权已更改，请重新查询", "codex-local", false)
        assertEquals("同步失败 · 配对或授权已更改，请重新查询", scopeFailure.message)
        assertNull(scopeFailure.failedProvider)
        assertEquals(scopeFailure.message, scopeFailure.messageFor(SettingsState()))

        val fileFailure = previous.withFailure("无法读取文件", null, false)
        assertEquals("无法读取文件", fileFailure.message)
        assertEquals("无法读取文件", fileFailure.messageFor(SettingsState()))
    }

    @Test fun quotaAlertEvaluatesOnlyFreshValidPercentageWindows() {
        val now = 1_000_000L
        val atThreshold =
            Subscription(
                "go",
                "OpenCode Go",
                "",
                windows = listOf(QuotaWindow("7d", 20.0, now + 3600)),
                measuredAt = now - 60,
            )
        val atThresholdScan = scanQuotaAlerts(listOf(atThreshold), emptySet(), now, threshold = 20)
        assertEquals(setOf(quotaAlertWindowKey("go", "7d", now + 3600)), atThresholdScan.low)

        val belowBoundary =
            scanQuotaAlerts(listOf(atThreshold), emptySet(), now, threshold = 19)
        assertTrue(belowBoundary.low.isEmpty())

        val explicitZero =
            Subscription(
                "zero",
                "Zero",
                "",
                windows = listOf(QuotaWindow("5h", 0.0)),
                measuredAt = now - 60,
            )
        assertEquals(
            setOf(quotaAlertWindowKey("zero", "5h", null)),
            scanQuotaAlerts(listOf(explicitZero), emptySet(), now, threshold = 1).low,
        )

        val expiredWindow =
            Subscription(
                "expired",
                "Expired",
                "",
                windows = listOf(QuotaWindow("5h", 0.0, now - 1)),
                measuredAt = now - 60,
            )
        val expired = scanQuotaAlerts(listOf(expiredWindow), emptySet(), now, threshold = 20)
        assertTrue(expired.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("expired") in expired.unavailable)
    }

    @Test fun quotaAlertUnknownStaleFailedAndUnauthorizedNeverReportZero() {
        val now = 1_000_000L
        val zero =
            Subscription(
                "zero",
                "Zero",
                "",
                windows = listOf(QuotaWindow("7d", 0.0)),
                measuredAt = now - 60,
            )
        val missingTime = zero.copy(id = "missing", measuredAt = null)
        val stale =
            zero.copy(
                id = "stale",
                measuredAt = now - QUOTA_ALERT_MAX_AGE_SECONDS - 1,
            )
        val failed = zero.copy(id = "failed")
        val beforeAuth = zero.copy(id = "old-account")
        val balanceOnly =
            Subscription("balance", "Balance", "", balance = "0", currency = "CNY", measuredAt = now - 60)

        assertTrue(scanQuotaAlerts(listOf(missingTime), emptySet(), now, 20).low.isEmpty())
        val staleScan = scanQuotaAlerts(listOf(stale), emptySet(), now, 20)
        assertTrue(staleScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("stale") in staleScan.unavailable)

        val failedScan = scanQuotaAlerts(listOf(failed), setOf("failed"), now, 20)
        assertTrue(failedScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("failed") in failedScan.unavailable)

        val authScan =
            scanQuotaAlerts(
                listOf(beforeAuth),
                emptySet(),
                now,
                20,
                minMeasuredAt = now - 30,
            )
        assertTrue(authScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("old-account") in authScan.unavailable)

        val balanceScan = scanQuotaAlerts(listOf(balanceOnly), emptySet(), now, 20)
        assertTrue(balanceScan.low.isEmpty())
        assertTrue(quotaAlertSubscriptionHash("balance") in balanceScan.unavailable)
    }

    @Test fun quotaAlertDeduplicatesRecoversAndPreservesUnavailableData() {
        val key = quotaAlertWindowKey("go", "7d", 200L)
        val prefs = QuotaAlertPrefs(enabled = true, threshold = 20)
        val sub = Subscription("go", "Go", "", windows = listOf(QuotaWindow("7d", 10.0, 200L)), measuredAt = 100L)
        val lowScan = scanQuotaAlerts(listOf(sub), emptySet(), 100L, 20)

        val first = planQuotaAlert(QuotaAlertState(), "acct", prefs, lowScan, canDeliver = true)
        assertEquals(QuotaAlertAction.POST_LOW, first.action)
        assertEquals("open", first.state.noticeState)

        val repeated = planQuotaAlert(first.state, "acct", prefs, lowScan, canDeliver = true)
        assertEquals(QuotaAlertAction.NONE, repeated.action)
        assertEquals(setOf(key), repeated.state.low)
        assertEquals("open", repeated.state.noticeState)

        val unavailable =
            scanQuotaAlerts(listOf(sub), setOf("go"), 100L, 20)
        val held = planQuotaAlert(repeated.state, "acct", prefs, unavailable, canDeliver = true)
        assertEquals(QuotaAlertAction.NONE, held.action)
        assertEquals(setOf(key), held.state.low)
        assertEquals("open", held.state.noticeState)

        val recovered =
            planQuotaAlert(held.state, "acct", prefs, scanQuotaAlerts(
                listOf(sub.copy(windows = listOf(QuotaWindow("7d", 90.0, 300L)))), emptySet(), 100L, 20
            ), canDeliver = true)
        assertEquals(QuotaAlertAction.POST_RECOVERY, recovered.action)
        assertEquals("recovery", recovered.state.noticeState)
        assertTrue(recovered.state.low.isEmpty())

        val afterRecovery =
            planQuotaAlert(recovered.state, "acct", prefs, lowScan, canDeliver = true)
        assertEquals(QuotaAlertAction.POST_LOW, afterRecovery.action)

        val suppressed =
            planQuotaAlert(QuotaAlertState(), "acct", prefs, lowScan, canDeliver = false)
        assertEquals(QuotaAlertAction.NONE, suppressed.action)
        assertEquals(setOf(key), suppressed.state.low)
        assertEquals(
            QuotaAlertAction.POST_LOW,
            planQuotaAlert(suppressed.state, "acct", prefs, lowScan, canDeliver = true).action,
        )

        assertEquals(
            QuotaAlertAction.CLEAR,
            planQuotaAlert(repeated.state, "acct", prefs.copy(enabled = false), lowScan, true).action,
        )
        assertEquals(
            QuotaAlertAction.CLEAR,
            planQuotaAlert(repeated.state, "acct", prefs, lowScan, true, moduleEnabled = false).action,
        )
        val switched = planQuotaAlert(repeated.state, "other", prefs, lowScan, true)
        assertEquals(QuotaAlertAction.POST_LOW, switched.action)
        assertEquals("other", switched.state.account)
        assertEquals(setOf(key), switched.state.low)
    }

    @Test fun quotaAlertNamesAreScopedToCredentialAndRecoveryRequiresTheAffectedWindow() {
        val prefs = QuotaAlertPrefs(true, 20)
        val short = QuotaWindow("5h", 10.0, 150L)
        val week = QuotaWindow("7d", 85.0, 400L)
        val sub = Subscription("go", "Go", "", windows = listOf(short, week), measuredAt = 100L)
        fun scan(row: Subscription?, generation: Long = 1L, now: Long = 100L) =
            scanQuotaAlerts(listOfNotNull(row), emptySet(), now, 20, generations = mapOf("go" to generation))
        val first = planQuotaAlert(QuotaAlertState(), "phone", prefs, scan(sub), true)
        fun after(state: QuotaAlertScan) = planQuotaAlert(first.state, "phone", prefs, state, true)
        assertEquals(QuotaAlertAction.POST_LOW, first.action)
        assertEquals(QuotaAlertAction.CLEAR, after(scan(null)).action)
        assertEquals(QuotaAlertAction.NONE, after(scan(sub, now = 150L)).action)
        assertEquals(first.state.low, after(scan(sub.copy(windows = listOf(week)))).state.low)
        val full = sub.copy(windows = listOf(short.copy(remaining = 99.0, resetsAt = 350L), week))
        assertEquals(QuotaAlertAction.POST_RECOVERY, after(scan(full)).action)
        assertEquals(QuotaAlertAction.CLEAR, after(scan(full, generation = 2L)).action)
        assertEquals(QuotaAlertAction.POST_LOW, after(scan(sub, generation = 2L)).action)
        assertNotEquals(first.state.low, after(scan(sub, generation = 2L)).state.low)
    }

    @Test fun taskUsageUsesOnlyNewObservationsAndRebasesAtAReset() {
        val watch = QuotaUsage(target = 5, since = 100L)
        assertNull(watch.observe(QuotaSample(99L, 20.0, 200L)).progress)
        val start = watch.observe(QuotaSample(101L, 60.5, 200L))
        assertEquals(0.0, start.used, 0.0)
        assertEquals(start, start.observe(QuotaSample(101L, 5.0, 200L)))
        assertEquals(start, start.observe(QuotaSample(102L, Double.NaN, 200L)))
        assertEquals(start, start.observe(QuotaSample(103L, 0.0, 103L)))
        val before = start.observe(QuotaSample(120L, 58.0, 200L))
        assertEquals(2.5, before.used, 0.0)
        val nextWindow = before.observe(QuotaSample(201L, 40.0, 400L))
        assertEquals(2.5, nextWindow.used, 0.0)
        val reached = nextWindow.observe(QuotaSample(210L, 37.5, 400L))
        assertEquals(5.0, reached.used, 0.0)
        assertTrue(reached.observe(null).pending)
        assertTrue(reached.observe(QuotaSample(209L, 99.0, 400L)).pending)
        assertTrue(reached.observe(QuotaSample(410L, 98.0, 600L)).pending)
        assertFalse(reached.copy(done = true).observe(null).pending)
        val completed = QuotaWatch(task = reached.copy(done = true))
        assertFalse(completed.active)
        assertTrue(completed.copy(daily = reached.copy(done = true)).active)
    }

    @Test fun aLocalDayStartsAtMidnightAndNeverChargesThePreviousDay() {
        val zone = java.time.ZoneOffset.ofHours(8)
        val midnight = 16L * 3600L
        val yesterday = quotaDayStart(midnight - 1, zone)
        val today = quotaDayStart(midnight, zone)
        assertEquals(midnight, today)
        val old = QuotaUsage(5, yesterday, QuotaSample(midnight - 1, 80.0, null), 6.0, done = true)
        assertTrue(old.onDay(yesterday).done)
        val daily = old.onDay(today)
        assertFalse(daily.done)
        assertFalse(old.copy(done = false).onDay(today).observe(null).pending)
        assertNull(daily.observe(QuotaSample(midnight - 1, 80.0, null)).progress)
        val baseline = daily.observe(QuotaSample(midnight + 3, 45.0, null))
        assertEquals(0.0, baseline.used, 0.0)
        assertEquals(5.0, baseline.observe(QuotaSample(midnight + 4, 40.0, null)).used, 0.0)
    }

    @Test fun quotaGoalsBelongToOneAccountAndOneWindowWithIndependentStartingTimes() {
        val row = Subscription("synthetic", "Example", "", measuredAt = 99L,
            windows = listOf(QuotaWindow("7d", 70.0), QuotaWindow("5h", 91.0)))
        fun meter(key: String, sub: Subscription = row, failed: Boolean = false) =
            QuotaMeter(sub, key, sub.name, generation = 1L, visible = true, failed = failed, now = 120L, minimum = 0L)
        val a = meter("a")
        val b = meter("b")
        val initial = a.project(QuotaWatch(), 10L)
        assertEquals("5h", initial.window)
        val goals = initial.copy(task = 5, daily = 7, low = 15)
        val watch = a.edit(QuotaWatch(), goals, false, 100L, 10L, "first")
        assertEquals(100L, watch.captureSince)
        assertTrue(a.project(watch, 10L).capturing)
        assertFalse(a.project(watch.copy(captureFailed = true), 10L).capturing)
        assertTrue(a.project(watch.copy(captureFailed = true), 10L).captureFailed)
        assertNull(watch.task?.progress)
        assertEquals(99L, watch.daily?.previous?.at)
        assertEquals(91.0, checkNotNull(watch.daily?.previous).remaining, 0.0)
        assertNull(b.project(QuotaWatch(), 10L).task)
        assertTrue(runCatching { b.edit(QuotaWatch(), goals, false, 100L, 10L, "other") }.isFailure)
        assertTrue(runCatching { a.edit(watch, goals, false, 100L, 10L, "stale") }.isFailure)
        assertNull(meter("a", failed = true).sample(watch))
        assertNull(meter("a", row.copy(windows = row.windows.take(1))).sample(watch))
        val projected = a.project(watch, 10L)
        val updated = a.edit(watch, projected.copy(low = 10), false, 110L, 10L, "low")
        assertEquals("first", updated.captureVersion)
        assertEquals(watch.task, updated.task)
        assertEquals(watch.daily, updated.daily)
        val restart = a.edit(updated, a.project(updated, 10L), true, 115L, 10L, "restart")
        assertEquals("restart", restart.captureVersion)
        assertEquals(115L, restart.task?.since)
        assertEquals(watch.daily, restart.daily)
        assertEquals("", restart.pause(117L).captureVersion)

        val sent = watch.copy(task = null, daily = checkNotNull(watch.daily).copy(used = 7.0, done = true), low = null)
        val stopped = a.edit(sent, a.project(sent, 10L).copy(daily = null), false, 118L, 10L, "stop")
        assertNull(stopped.daily)
        assertFalse(stopped.active)
        assertFalse(stopped.empty)
        val again = a.edit(stopped, a.project(stopped, 10L).copy(daily = 5), false, 119L, 10L, "again")
        assertTrue(checkNotNull(again.daily).done)
        assertFalse(checkNotNull(again.onDay(130L).daily).done)
        assertTrue(stopped.onDay(130L).empty)
    }

    @Test fun temporaryQuotaFilesDoNotShareHistoryOrStartAutomaticGoals() {
        val old = quotaWatchKey("phone", "same", 0L, "", 1L)
        val next = quotaWatchKey("phone", "same", 0L, "", 2L)
        assertNotEquals(old, next)
        assertNotEquals(next, quotaWatchKey("phone", "same", 0L, null, 2L))
        assertEquals(quotaWatchKey("phone", "same", 0L, null, 2L),
            quotaWatchKey("phone", "same", 0L, null, 3L))
        val row = Subscription("same", "Local", "", measuredAt = 100L,
            windows = listOf(QuotaWindow("5h", 91.0)), source = QUOTA_DOCUMENT_SOURCE)
        val meter = QuotaMeter(row, next, row.name, 0L, true, false, 101L, 0L, canMonitor = false)
        val item = meter.project(QuotaWatch(), 10L)
        assertFalse(item.canMonitor)
        for (goal in listOf(item.copy(task = 5), item.copy(daily = 5))) {
            assertTrue(runCatching { meter.edit(QuotaWatch(), goal, false, 101L, 10L, "version") }.isFailure)
        }

        val member = row.copy(id = "member", name = " Local\u2069 ")
        val provider = row.copy(id = "direct", name = "Provider", source = "合成服务读数")
        val linked = SettingsState(
            subscriptions = listOf(row, member, provider),
            quotaDocument = "content://fixture/second", quotaDocumentEpoch = 2L,
            quotaDocumentRows = setOf(quotaDigest(member.id)), quotaDocumentFailed = true,
            quotaProviderFailures = setOf(provider.id),
        )
        assertFalse(linked.linkedQuotaRow(row))
        assertTrue(linked.linkedQuotaRow(member))
        assertFalse(linked.linkedQuotaRow(provider))
        assertEquals(setOf(member.id, provider.id), linked.quotaFailures)
        assertEquals(setOf(provider.id), linked.copy(quotaDocument = "").quotaFailures)
        assertTrue(linked.copy(quotaDocumentRows = null).linkedQuotaRow(row))
        assertEquals("", linked.quotaWatchSource(row))
        assertNull(linked.quotaWatchSource(provider))
        val extended = linked.copy(quotaDocumentRows = setOf(quotaDigest(row.id), quotaDigest(member.id)))
        assertEquals(linked.quotaDocument, extended.quotaWatchSource(row))
        assertNotEquals(next, quotaWatchKey("phone", row.id, 0L, extended.quotaWatchSource(row), 2L))
        assertEquals("Local · 1", linked.quotaAccountName(row))
        assertEquals("Local · 2", linked.copy(hiddenSubscriptions = setOf(row.id)).quotaAccountName(member))
        assertEquals("Provider", linked.quotaAccountName(provider))
        val collision = linked.copy(subscriptions = listOf(row, member, provider.copy(name = "Local · 1")))
        assertEquals(3, collision.subscriptions.map { collision.quotaAccountName(it) }.distinct().size)
    }

    @Test fun quotaAlertThresholdPrefsAreOptionalAndBounded() {
        assertFalse(QuotaAlertPrefs().enabled)
        assertEquals(20, QuotaAlertPrefs().threshold)
        QuotaAlertPrefs(threshold = 1).validated()
        QuotaAlertPrefs(threshold = 100).validated()
        assertTrue(runCatching { QuotaAlertPrefs(threshold = 0).validated() }.isFailure)
        assertTrue(runCatching { QuotaAlertPrefs(threshold = 101).validated() }.isFailure)
    }

    @Test fun quotaRedrawFollowsEachSourceAndPreservesTheNextBoundaryAfterExpiry() {
        val now = 2_000_000L
        val balance = Subscription("deepseek", "合成余额", "", balance = "5.00",
            currency = "CNY", measuredAt = now - 86_400L)
        val later = balance.copy(id = "second", measuredAt = now - 86_000L)
        val codex = balance.copy(id = AiProvider.CODEX.id, measuredAt = now - 7_100L)
        val rows = listOf(later, codex, balance)
        assertEquals(Freshness.Valid, balance.quotaFreshness(now))
        assertEquals(now + 1L, quotaRedrawSchedule(rows, now).at)
        assertEquals(Freshness.Stale, balance.quotaFreshness(now + 1L))
        assertTrue(quotaWidgetDescription(listOf(balance), now + 1L, emptySet()).contains("上次余额"))
        val due = quotaRedrawSchedule(rows, now + 1L)
        assertTrue(due.immediate)
        assertEquals(now + 1L, due.at)
        assertEquals(now + 101L, quotaRedrawSchedule(rows, now + 1L, afterReset = true).at)
        assertEquals(now + 401L, quotaRedrawSchedule(rows, now + 101L, afterReset = true).at)
        assertNull(quotaRedrawSchedule(rows, now + 401L, afterReset = true).at)
        assertNull(quotaRedrawSchedule(listOf(balance.copy(measuredAt = null)), now).at)
        assertNull(quotaRedrawSchedule(listOf(balance.copy(measuredAt = now + 30L)), now).at)
        val document = balance.copy(id = "file", source = QUOTA_DOCUMENT_SOURCE, measuredAt = now)
        assertEquals(now + 86_401L, quotaRedrawSchedule(listOf(document), now).at)
    }

    @Test fun quotaWidgetRedrawsAtCodexStaleBoundaryAndExpiredSampleOnlyOnce() {
        val now = 2_000_000L
        val reset = now + 10_000L
        val codex =
            Subscription(
                AiProvider.CODEX.id,
                "Codex",
                "",
                windows = listOf(QuotaWindow("7d", 50.0, reset)),
                measuredAt = now,
            )
        val fresh = quotaRedrawSchedule(listOf(codex), now)
        assertEquals(now + CODEX_QUOTA_MAX_AGE_SECONDS + 1L, fresh.at)
        assertFalse(fresh.immediate)
        val boundary =
            quotaRedrawSchedule(
                listOf(codex.copy(measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS)),
                now,
            )
        assertEquals(now + 1L, boundary.at)
        assertFalse(boundary.immediate)
        val resetSoon =
            quotaRedrawSchedule(
                listOf(codex.copy(windows = listOf(QuotaWindow("7d", 50.0, now + 1_000L)))),
                now,
            )
        assertEquals(now + 1_000L, resetSoon.at)
        assertFalse(resetSoon.immediate)
        val other =
            Subscription(
                "deepseek",
                "DeepSeek",
                "",
                balance = "2.50",
                currency = "CNY",
                windows = listOf(QuotaWindow("7d", 50.0, reset)),
                measuredAt = now,
            )
        val otherPlan = quotaRedrawSchedule(listOf(other), now)
        assertEquals(reset, otherPlan.at)
        assertFalse(otherPlan.immediate)
        val expired = codex.copy(measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS - 1L)
        val due = quotaRedrawSchedule(listOf(expired), now)
        assertEquals(now, due.at)
        assertTrue(due.immediate)
        val noSpin = quotaRedrawSchedule(listOf(expired), now, afterReset = true)
        assertEquals(reset, noSpin.at)
        assertFalse(noSpin.immediate)
        val noSpinAgain = quotaRedrawSchedule(listOf(expired), now + 1L, afterReset = true)
        assertEquals(reset, noSpinAgain.at)
        assertFalse(noSpinAgain.immediate)
        val expiredNoReset =
            Subscription(
                AiProvider.CODEX.id,
                "Codex",
                "",
                balance = "2.50",
                currency = "CNY",
                measuredAt = now - CODEX_QUOTA_MAX_AGE_SECONDS - 1L,
            )
        val dueNoReset = quotaRedrawSchedule(listOf(expiredNoReset), now)
        assertEquals(now, dueNoReset.at)
        assertTrue(dueNoReset.immediate)
        val afterNoReset = quotaRedrawSchedule(listOf(expiredNoReset), now, afterReset = true)
        assertNull(afterNoReset.at)
        assertFalse(afterNoReset.immediate)
        val future = quotaRedrawSchedule(listOf(codex.copy(measuredAt = now + 10L)), now)
        // A future timestamp is already not fresh; it still preserves the
        // normal reset boundary and never creates an immediate expiry redraw.
        assertEquals(reset, future.at)
        assertFalse(future.immediate)
    }

    @Test fun alertRecordsAreAccountScopedAndNeverClaimUserVisibility() {
        val scope = "a".repeat(64)
        val otherScope = "b".repeat(64)
        val read = AlertRecord(
            AlertKind.RSS,
            "合成来源 · 晨报",
            AlertOutcome.SKIPPED_READ,
            "定时前已读，不再提醒",
            dataTime = 1_700_000_000L,
            scheduledTime = 1_700_000_600L,
            attemptTime = 1_700_000_700L,
            id = "read-1",
        )
        val encoded = encodeAlertRecord(scope, read)
        assertEquals(read, decodeAlertRecord(scope, encoded))
        assertNull(decodeAlertRecord(otherScope, encoded))
        assertTrue(filterAlertRecords(otherScope, listOf(encoded)).isEmpty())

        val submitted = AlertRecord(
            AlertKind.OPS,
            "服务器巡检 · 重复故障",
            AlertOutcome.SUBMITTED,
            "持续故障 2 项",
            dataTime = 1_700_000_100L,
            attemptTime = 1_700_000_900L,
            id = "repeat-1",
        )
        val records = filterAlertRecords(scope, listOf(encoded, encodeAlertRecord(scope, submitted)))
        assertEquals(listOf("repeat-1", "read-1"), records.map { it.id })
        assertTrue(submitted.reasonText().contains("不代表用户已经看到"))
        assertTrue(read.reasonText().contains("定时前已读"))
        assertTrue(alertVisibilityText().contains("未知"))
        assertEquals("时间未知", alertTimeText(0L))
        assertEquals(AlertOutcome.SKIPPED_QUIET, AlertOutcome.valueOf("SKIPPED_QUIET"))
        assertTrue(AlertOutcome.SUBMITTED_DELAYED.defaultReason.contains("省电"))
    }
}
