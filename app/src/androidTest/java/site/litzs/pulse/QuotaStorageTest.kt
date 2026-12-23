package site.litzs.pulse

import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.graphics.toArgb
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import site.litzs.pulse.data.*
import site.litzs.pulse.desktop.PcRelay
import site.litzs.pulse.ops.*
import site.litzs.pulse.widget.*
import org.junit.Assert.*
import org.junit.Test

class QuotaStorageTest {
    @Test fun oldAndNewRecordsRoundTrip(){
        val old=decodeSubscriptions("""[{"id":"old","name":"订阅","expireDate":"2027-01-10","note":"原备注"}]""").single()
        assertEquals("原备注",old.note)
        assertTrue(old.windows.isEmpty())
        val record=old.copy(windows=listOf(QuotaWindow("5h",0.0,123L),QuotaWindow("7d",74.0)),balance="78.80",currency="CNY",measuredAt=100L)
        assertEquals(record,decodeSubscriptions(encodeSubscriptions(listOf(record))).single())
    }
    @Test fun rejectsPartialOrFutureFormatWithoutCommitting(){
        for(raw in listOf(
            """{"version":2,"subscriptions":[]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","windows":[{"label":"7d","remaining":101}],"measuredAt":10}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"test","balance":"5","currency":"CNY"}]}""",
            """{"version":1,"subscriptions":[{"id":"a","name":"one"},{"id":"a","name":"two"}]}"""
        )) assertTrue(runCatching{importQuotaSnapshot(raw)}.isFailure)
    }

    @Test fun codexRefreshFailureAndRecoveryKeepTheRightSample() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank())
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val balance = Subscription("fixture-quota-balance", "合成余额", "", balance = "2.50", currency = "CNY")
        var response: String? = null
        val service = QuotaService(context) { _, path, body ->
            assertEquals("/codex", path)
            assertNull(body)
            response ?: throw IOException("离线测试")
        }

        try {
            repo.saveSubscriptions(listOf(Subscription(id, "Codex", ""), balance))
            assertTrue(runCatching { service.codex() }.exceptionOrNull() is IOException)
            val first = SettingsRepository(context).current()
            val empty = first.subscriptions.single { it.id == id }
            assertNull(empty.measuredAt)
            assertTrue(empty.windows.isEmpty())
            val missing = quotaWidgetDescription(listOf(empty), 100, first.quotaFailures)
            assertTrue(missing.contains("最近同步失败"))
            assertTrue(missing.contains("暂无有效读数"))
            assertFalse(missing.contains("%"))

            response = """{"id":"codex-local","name":"Codex","measuredAt":90,"windows":[
                {"label":"5h","remaining":0,"resetsAt":100},
                {"label":"7d","remaining":65,"resetsAt":200}]}
            """.trimIndent()
            service.codex()
            val cached = repo.current().subscriptions.single { it.id == id }
            assertEquals(90L, cached.measuredAt)

            response = null
            assertEquals(listOf("Codex"), service.refreshVisible())
            val failed = SettingsRepository(context).current()
            assertEquals(cached, failed.subscriptions.single { it.id == id })
            assertTrue(quotaWidgetDescription(listOf(cached), 99, failed.quotaFailures).contains("上次剩余 0%"))
            val weekly = quotaWidgetDescription(listOf(cached), 100, failed.quotaFailures)
            assertTrue(weekly.contains("每周额度（7 天） 上次剩余 65%"))
            assertTrue(weekly.contains(quotaTime(90)))
            assertFalse(weekly.contains("5 小时额度"))
            assertFalse(quotaWidgetDescription(listOf(cached), 200, failed.quotaFailures).contains("%"))

            response = """{"id":"codex-local","name":"Codex","measuredAt":101,"windows":[
                {"label":"7d","remaining":65,"resetsAt":200}]}
            """.trimIndent()
            assertTrue(service.refreshVisible().isEmpty())
            val recovered = SettingsRepository(context).current()
            val fresh = recovered.subscriptions.single { it.id == id }
            assertEquals(101L, fresh.measuredAt)
            assertFalse(id in recovered.quotaFailures)
            val combined = quotaWidgetDescription(listOf(fresh, balance), 105, recovered.quotaFailures)
            assertTrue(combined.contains("剩余 65%"))
            assertTrue(combined.contains("余额 2.50 CNY"))
            assertFalse(combined.contains("同步失败"))
            assertEquals(balance, recovered.subscriptions.single { it.id == balance.id })
        } finally {
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
            repo.removeSubscription(balance.id)
        }
    }

    @Test fun snapshotImportClearsReplacedFailuresOnly() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank() &&
            before.hiddenSubscriptions.isEmpty() && !before.quotaDocumentFailed)
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val unrelated = Subscription("fixture-glm", "GLM", "")
        val doc = "content://fixture/quota-snapshot"
        val fresh = Subscription(
            id,
            "Codex",
            "",
            windows = listOf(QuotaWindow("7d", 72.0, (original.measuredAt ?: 0L) + 7200L)),
            measuredAt = (original.measuredAt ?: 0L) + 60L,
            source = QUOTA_DOCUMENT_SOURCE,
        )
        try {
            val scope = repo.quotaScope()
            repo.saveSubscriptions(listOf(unrelated))
            repo.markQuotaProviderFailed(id, scope)
            repo.markQuotaProviderFailed("fixture-glm", scope)
            repo.importSubscriptions(listOf(fresh), doc, true)
            val imported = SettingsRepository(context).current()
            assertFalse(id in imported.quotaProviderFailures)
            assertFalse(id in imported.quotaFailures)
            assertTrue("fixture-glm" in imported.quotaProviderFailures)
            assertEquals(fresh, imported.visibleSubscriptions.single { it.id == id })

            repo.markQuotaDocumentFailed(doc)
            val failedDoc = SettingsRepository(context).current()
            assertTrue(failedDoc.quotaDocumentFailed)
            assertTrue(id in failedDoc.quotaFailures)

            val newer = fresh.copy(
                windows = listOf(QuotaWindow("7d", 74.0, fresh.windows.single().resetsAt)),
                measuredAt = fresh.measuredAt!! + 60L,
            )
            repo.importSubscriptions(listOf(newer), doc, false)
            val refreshed = SettingsRepository(context).current()
            assertFalse(refreshed.quotaDocumentFailed)
            assertFalse(id in refreshed.quotaFailures)
            assertTrue("fixture-glm" in refreshed.quotaProviderFailures)
            assertEquals(newer, refreshed.visibleSubscriptions.single { it.id == id })
        } finally {
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            repo.unlinkQuotaDocument()
            repo.removeSubscription("fixture-glm")
            for (other in before.quotaProviderFailures - id) {
                repo.markQuotaProviderFailed(other, repo.quotaScope())
            }
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
        }
    }

    @Test fun authorizationChangeClearsFailuresAndRejectsLateWrites() = runBlocking {
        val fixture = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("sandbox") == "1")
        check(PhoneIdentity.HUB == "https://test.invalid/pulse")
        val context = fixture.targetContext
        val repo = SettingsRepository(context)
        val before = repo.current()
        check(before.servicesReady && before.quotaDocument.isBlank() && !before.quotaDocumentFailed)
        val id = AiProvider.CODEX.id
        val original = before.subscriptions.single { it.id == id }
        val unrelated = Subscription("fixture-glm", "GLM", "")
        val fingerprint = PhoneIdentity.fingerprint()
        val staleScope = repo.quotaScope()
        val reset = System.currentTimeMillis() / 1000 + 3600
        val cached = original.copy(
            windows = listOf(QuotaWindow("7d", 42.0, reset)),
            measuredAt = (original.measuredAt ?: 0L) + 600L,
            source = "官方用量 · 服务器",
        )
        try {
            repo.saveSubscriptions(listOf(unrelated))
            repo.saveProviderReading(cached)
            repo.markQuotaProviderFailed(id, staleScope)
            repo.markQuotaProviderFailed("fixture-glm", staleScope)
            val seeded = repo.current()
            assertEquals(cached, seeded.subscriptions.single { it.id == id })
            assertTrue(seeded.quotaProviderFailures.containsAll(setOf(id, "fixture-glm")))

            val priorRelay = requireNotNull(PcRelay.scope(repo))
            repo.lockPhone()
            assertNull(PcRelay.scope(repo))
            val locked = SettingsRepository(context).current()
            assertNull(locked.pairing)
            assertTrue(locked.quotaProviderFailures.isEmpty())
            assertFalse(locked.quotaDocumentFailed)

            repo.useLocally()
            assertTrue(repo.canEnter())
            assertNull(PcRelay.scope(repo))
            repo.authorizePhone(fingerprint)
            assertNotEquals(priorRelay, requireNotNull(PcRelay.scope(repo)))
            val reauthorized = SettingsRepository(context).current()
            assertTrue(reauthorized.servicesReady)
            assertTrue(reauthorized.quotaProviderFailures.isEmpty())
            val currentScope = repo.quotaScope()
            assertFalse(staleScope.sameAccount(currentScope.pairing, currentScope.binding, currentScope.authEpoch))

            val late = cached.copy(measuredAt = cached.measuredAt!! + 10)
            assertFalse(repo.saveProviderReading(late, staleScope))
            repo.markQuotaProviderFailed(id, staleScope)
            val afterLate = SettingsRepository(context).current()
            assertEquals(cached, afterLate.subscriptions.single { it.id == id })
            assertTrue(afterLate.quotaProviderFailures.isEmpty())

            repo.markQuotaProviderFailed(id, currentScope)
            assertTrue(SettingsRepository(context).current().quotaProviderFailures.single() == id)
            val older = cached.copy(
                windows = listOf(QuotaWindow("7d", 50.0, reset)),
                measuredAt = cached.measuredAt!! - 30,
            )
            assertTrue(repo.saveProviderReading(older, currentScope))
            val afterOlder = SettingsRepository(context).current()
            assertFalse(id in afterOlder.quotaProviderFailures)
            assertEquals(cached, afterOlder.subscriptions.single { it.id == id })

            val lateService = QuotaService(context) { _, path, _ ->
                assertEquals("/codex", path)
                runBlocking { repo.authorizePhone(fingerprint) }
                """{"id":"codex-local","name":"Codex","measuredAt":${cached.measuredAt!! + 999},"windows":[
                    {"label":"7d","remaining":88,"resetsAt":${System.currentTimeMillis() / 1000 + 7200}}]}"""
            }
            assertTrue(runCatching { lateService.codex() }.isFailure)
            val afterService = SettingsRepository(context).current()
            assertEquals(cached, afterService.subscriptions.single { it.id == id })
            assertTrue(afterService.quotaProviderFailures.isEmpty())
        } finally {
            if (repo.quotaScope().binding.isEmpty()) repo.authorizePhone(fingerprint)
            repo.saveSubscriptions(listOf(original))
            repo.saveProviderReading(original)
            repo.unlinkQuotaDocument()
            repo.removeSubscription("fixture-glm")
            for (other in before.quotaProviderFailures - id) {
                repo.markQuotaProviderFailed(other, repo.quotaScope())
            }
            if (id in before.quotaProviderFailures) repo.markQuotaProviderFailed(id, repo.quotaScope())
        }
    }

    @Test fun widgetPlateRendersCurrentAndFailedQuotaWindows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis() / 1000
        val codex = Subscription(
            "codex-local",
            "Codex",
            "",
            windows = listOf(QuotaWindow("5h", 0.0, now + 3600), QuotaWindow("7d", 65.0, now + 86_400)),
            measuredAt = now,
        )
        val balance = Subscription("deepseek", "DeepSeek", "", balance = "2.50", currency = "CNY", measuredAt = now)
        for ((w, h) in listOf(154f to 88f, 250f to 110f, 324f to 151f, 290f to 270f)) {
            for ((at, failures) in listOf((now + 3600) to emptySet<String>(), (now + 1) to setOf("codex-local"))) {
                val single = Board.render(context, w, h, 620_000) { quota(listOf(codex), true, at, failures) }
                assertTrue(single.width > 0 && single.height > 0)
                single.recycle()
                val multi = Board.render(context, w, h, 620_000) { quota(listOf(codex, balance), true, at, failures) }
                assertTrue(multi.width > 0 && multi.height > 0)
                multi.recycle()
            }
        }
    }

    @Test fun deviceFacesRenderActionHeaderCompactAt250x110WithoutOverlap() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis() / 1000
        val devices =
            listOf(
                Device("LINUX", "Linux 主机", "Linux", "linux"),
                Device("WINDOWS", "Windows 主机", "Windows", "windows"),
                Device("SEOUL", "服务器", "服务器", "seoul"),
                Device("STUDIO", "工作室", "工作室", "studio"),
                Device("LIBRARY", "音乐库", "音乐库", "library"),
                Device("LIVING", "客厅", "客厅", "living"),
            )
        val rows =
            devices.mapIndexed { i, d ->
                DeviceReading(
                    d,
                    13.0 + i * 7,
                    31.0 + i * 9,
                    now - i,
                    listOf(12f, 19f, 9f, 24f, 15f, 20f),
                    29.0 + i * 5,
                )
            }
        fun signature(b: Bitmap): Long {
            var hash = 1125899906842597L
            val stepX = (b.width / 17).coerceAtLeast(1)
            val stepY = (b.height / 11).coerceAtLeast(1)
            var y = 0
            while (y < b.height) {
                var x = 0
                while (x < b.width) {
                    hash = 31 * hash + b.getPixel(x, y)
                    x += stepX
                }
                y += stepY
            }
            return hash
        }
        for ((scale, count) in listOf(1f to 3, 1f to 6, 1.3f to 6, 1.7f to 3, 1.7f to 6)) {
            val cfg = Configuration(base.resources.configuration).apply { fontScale = scale }
            val context = base.createConfigurationContext(cfg)
            val selected = rows.take(count)
            val signatures = mutableSetOf<Long>()
            for (face in Face.entries) {
                val bmp =
                    WidgetPlate.render(
                        context,
                        face,
                        selected,
                        250f,
                        110f,
                        now = now,
                        style = PlateStyle(showArt = false),
                        budget = 620_000,
                        actionHeader = true,
                    )
                assertTrue(bmp.width > 0 && bmp.height > 0)
                assertEquals(
                    (250.0 / 110.0),
                    bmp.width.toDouble() / bmp.height.toDouble(),
                    .04,
                )
                val sx = bmp.width / 250f
                val sy = bmp.height / 110f
                fun px(xDp: Float, yDp: Float): Int =
                    bmp.getPixel((xDp * sx).roundToInt(), (yDp * sy).roundToInt())
                val bg = face.bg.toArgb()
                // Touch targets end at 48dp; content starts below, so the 44..48dp gap stays background.
                for (x in listOf(70f, 125f, 180f)) {
                    for (y in listOf(45.5f, 46.5f)) {
                        assertTrue(
                            "gap painted face=$face scale=$scale count=$count y=$y",
                            px(x, y) == bg,
                        )
                    }
                }
                assertTrue("edit control missing face=$face scale=$scale", px(28f, 38f) != bg)
                assertTrue("refresh control missing face=$face scale=$scale", px(222f, 38f) != bg)
                var nonBackground = 0
                for (x in 20..230 step 10) {
                    for (y in 52..100 step 6) {
                        if (px(x.toFloat(), y.toFloat()) != bg) nonBackground++
                    }
                }
                assertTrue("content missing face=$face scale=$scale count=$count", nonBackground > 10)
                if (count == 3) signatures += signature(bmp)
                bmp.recycle()
            }
            if (count == 3) assertEquals("faces must remain distinct at $scale", 6, signatures.size)
        }
        val customCfg = Configuration(base.resources.configuration).apply { fontScale = 1.7f }
        val customContext = base.createConfigurationContext(customCfg)
        val failed = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now)
        val maxTimeWidth = 88f
        assertTrue(
            deviceActionTitleEnd(250f, maxTimeWidth, false) <=
                deviceActionTimeLeft(250f, maxTimeWidth) - 6f + .01f,
        )
        for (face in Face.entries) {
            val bmp =
                WidgetPlate.render(
                    customContext,
                    face,
                    rows.take(6),
                    250f,
                    110f,
                    now = now,
                    style = PlateStyle(caption = "海岸电台超长自定义名称", showArt = false),
                    budget = 620_000,
                    notice = failed,
                    actionHeader = true,
                )
            assertTrue(bmp.width > 0 && bmp.height > 0)
            val sx = bmp.width / 250f
            val sy = bmp.height / 110f
            assertTrue(
                "custom header gap painted face=$face",
                bmp.getPixel((125f * sx).roundToInt(), (46f * sy).roundToInt()) == face.bg.toArgb(),
            )
            bmp.recycle()
        }
    }

    @Test fun opsWidgetLayoutsRenderFailureCapacityAndBackupReadably() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dm = context.resources.displayMetrics
        val full =
            "巡检正常  ·  原因 磁盘空间  ·  服务器 4 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
                "活动事件 1  ·  备份失败 2 · 待传 1  ·  空书库 1 项无归档"
        val compactState = opsWidgetCompactState(true, false, RefreshPhase.FAILED, "巡检正常")
        val compact =
            RemoteViews(context.packageName, R.layout.ops_widget_compact).apply {
                setTextViewText(R.id.ops_widget_state, compactState)
                setViewVisibility(R.id.ops_widget_title, View.GONE)
                setViewVisibility(R.id.ops_widget_detail, View.GONE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }
        val compactRoot = compact.apply(context, FrameLayout(context))
        compactRoot.measure(
            View.MeasureSpec.makeMeasureSpec((140f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((70f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        compactRoot.layout(0, 0, compactRoot.measuredWidth, compactRoot.measuredHeight)
        val state = compactRoot.findViewById<TextView>(R.id.ops_widget_state)
        val refresh = compactRoot.findViewById<TextView>(R.id.ops_widget_refresh)
        assertEquals(View.VISIBLE, state.visibility)
        assertEquals(compactState, state.text.toString())
        assertTrue(state.text.toString().contains("刷新失败"))
        assertTrue(state.text.toString().contains("巡检正常"))
        assertTrue(state.width > 0 && state.height > 0)
        assertTrue(state.lineCount in 2..3)
        for (line in 0 until state.lineCount) {
            assertEquals(0, state.layout.getEllipsisCount(line))
        }
        assertEquals(View.VISIBLE, refresh.visibility)
        val dp48 = (48f * dm.density).roundToInt()
        assertTrue(refresh.width >= dp48 - 1)
        assertTrue(refresh.height >= dp48 - 1)

        val standard = opsWidgetDetailText(full, OPS_WIDGET_STANDARD)
        val standardRoot =
            RemoteViews(context.packageName, R.layout.ops_widget).apply {
                setTextViewText(R.id.ops_widget_title, "巡检与备份")
                setTextViewText(R.id.ops_widget_state, "巡检正常")
                setTextViewText(R.id.ops_widget_detail, standard)
                setViewVisibility(R.id.ops_widget_title, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_detail, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }.apply(context, FrameLayout(context))
        standardRoot.measure(
            View.MeasureSpec.makeMeasureSpec((180f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((90f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        standardRoot.layout(0, 0, standardRoot.measuredWidth, standardRoot.measuredHeight)
        val standardDetail = standardRoot.findViewById<TextView>(R.id.ops_widget_detail)
        assertEquals(View.VISIBLE, standardDetail.visibility)
        assertTrue(standardDetail.text.toString().contains("NAS 容量 剩余 42%"))
        assertTrue(standardDetail.text.toString().contains("备份失败 2"))
        assertTrue(standardDetail.width > 0 && standardDetail.height > 0)
        assertTrue(standardDetail.lineCount in 1..2)
        assertEquals(0, standardDetail.layout.getEllipsisCount(standardDetail.lineCount - 1))

        val largeRoot =
            RemoteViews(context.packageName, R.layout.ops_widget_large).apply {
                setTextViewText(R.id.ops_widget_title, "巡检与备份")
                setTextViewText(R.id.ops_widget_state, "巡检正常")
                setTextViewText(R.id.ops_widget_detail, opsWidgetDetailText(full, OPS_WIDGET_LARGE))
                setViewVisibility(R.id.ops_widget_title, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_detail, View.VISIBLE)
                setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
            }.apply(context, FrameLayout(context))
        largeRoot.measure(
            View.MeasureSpec.makeMeasureSpec((320f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((140f * dm.density).roundToInt(), View.MeasureSpec.EXACTLY),
        )
        largeRoot.layout(0, 0, largeRoot.measuredWidth, largeRoot.measuredHeight)
        val largeDetail = largeRoot.findViewById<TextView>(R.id.ops_widget_detail)
        assertEquals(View.VISIBLE, largeDetail.visibility)
        assertTrue(largeDetail.text.toString().contains("NAS 容量 剩余 42%"))
        assertTrue(largeDetail.text.toString().contains("备份失败 2"))
        assertTrue(largeDetail.text.toString().contains("空书库 1 项无归档"))
        assertTrue(largeDetail.width > 0 && largeDetail.height > 0)
        assertTrue(largeDetail.lineCount in 1..6)
        assertEquals(0, largeDetail.layout.getEllipsisCount(largeDetail.lineCount - 1))
    }
}
