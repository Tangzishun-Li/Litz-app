package site.litzs.pulse

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.ops.*
import site.litzs.pulse.rss.*
import site.litzs.pulse.widget.*

/**
 * Synthetic 13-card widget gallery. Canvas entries use Board/WidgetPlate directly;
 * RemoteViews entries are inflated, measured and drawn in this instrumentation
 * process. None of these images come from an AppWidgetHost, launcher, real device,
 * ColorOS desktop, user profile or network service.
 */
internal object WidgetGalleryRenderer {
    private data class Shot(val file: String, val engine: String, val note: String)

    fun render(base: Context, output: File) {
        output.mkdirs()
        output.listFiles()
            ?.filter { it.name.startsWith("widget-card-") || it.name == "widget-gallery-manifest.txt" }
            ?.forEach { it.delete() }
        val shots = mutableListOf<Shot>()
        val now = System.currentTimeMillis() / 1000

        fun scaled(scale: Float): Context =
            base.createConfigurationContext(
                Configuration(base.resources.configuration).apply { fontScale = scale },
            )

        fun save(name: String, engine: String, note: String, bitmap: Bitmap) {
            val file = File(output, "$name.png")
            try {
                FileOutputStream(file).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            check(file.length() > 0) { "empty widget gallery file $name" }
            shots += Shot(file.name, engine, note)
        }

        fun canvas(
            name: String,
            scale: Float,
            width: Float,
            height: Float,
            note: String,
            budget: Int = 620_000,
            notice: RefreshNotice? = null,
            editVisible: Boolean = false,
            refreshEnabled: Boolean = true,
            draw: Board.() -> Unit,
        ) {
            val ctx = scaled(scale)
            val bitmap =
                Board.render(
                    ctx, width, height, budget,
                    notice = notice, editVisible = editVisible, refreshEnabled = refreshEnabled,
                    draw = draw,
                )
            save(name, "Canvas", "Android Board/WidgetPlate Canvas renderer · synthetic · $note", bitmap)
        }

        fun renderRemote(
            context: Context,
            views: RemoteViews,
            widthDp: Float,
            heightDp: Float,
        ): Pair<Bitmap, View> {
            val d = context.resources.displayMetrics.density
            val w = max(1, (widthDp * d).roundToInt())
            val h = max(1, (heightDp * d).roundToInt())
            val parent = FrameLayout(context)
            val root = views.apply(context, parent)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, w, h)
            check(root.measuredWidth > 0 && root.measuredHeight > 0)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            return bitmap to root
        }

        fun remote(
            name: String,
            scale: Float,
            width: Float,
            height: Float,
            note: String,
            validate: (View) -> Unit = {},
            build: (Context) -> RemoteViews,
        ) {
            val ctx = scaled(scale)
            val (bitmap, root) = renderRemote(ctx, build(ctx), width, height)
            validate(root)
            save(name, "RemoteViews", "actual RemoteViews inflated/measured/drawn in instrumentation · synthetic · $note", bitmap)
        }

        @Suppress("UNCHECKED_CAST")
        fun restorePrefs(prefs: SharedPreferences, snapshot: Map<String, *>) {
            val edit = prefs.edit().clear()
            snapshot.forEach { (key, value) ->
                when (value) {
                    is Boolean -> edit.putBoolean(key, value)
                    is String -> edit.putString(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Set<*> -> {
                        edit.putStringSet(key, value as Set<String>)
                    }
                    else -> Unit
                }
            }
            edit.apply()
        }

        fun restoreBool(prefs: SharedPreferences, keys: List<String>, prior: Map<String, Pair<Boolean, Boolean>>) {
            val edit = prefs.edit()
            keys.forEach { key ->
                val (had, value) = prior.getValue(key)
                if (had) edit.putBoolean(key, value) else edit.remove(key)
            }
            edit.apply()
        }

        fun lower(value: String) = value.lowercase()
        fun dim(w: Float, h: Float) = "${w.roundToInt()}x${h.roundToInt()}"
        fun fs(scale: Float) = "fs" + (if (scale == 1f) "1.0" else scale.toString())

        // 1. Device monitoring: six original faces, actionHeader=true, 250x110 and 1.7.
        val devices =
            listOf(
                Device("PC", "主电脑", "主电脑", "pc", "个人设备"),
                Device("LINUX", "Linux 主机", "Linux", "linux"),
                Device("WINDOWS", "Windows 主机", "Windows", "windows"),
                Device("SEOUL", "服务器", "服务器", "seoul"),
                Device("STUDIO", "工作室", "工作室", "studio"),
                Device("LIBRARY", "音乐库", "音乐库", "library"),
            )
        val deviceRows =
            devices.mapIndexed { index, device ->
                DeviceReading(
                    device,
                    13.0 + index * 7,
                    31.0 + index * 9,
                    now - index * 45 - 1,
                    listOf(12f, 18f, 16f, 21f, 15f, 20f),
                    29.0 + index * 5,
                )
            }
        for (face in Face.entries) {
            val f = lower(face.name)
            for ((count, scale, notice, suffix) in listOf(
                PlateShot(3, 1f, null, "3dev"),
                PlateShot(3, 1.7f, null, "3dev"),
                PlateShot(6, 1f, null, "6dev"),
                PlateShot(6, 1.7f, null, "6dev"),
            )) {
                val ctx = scaled(scale)
                val rows = deviceRows.take(count)
                val ts = WidgetSizing.textScale(scale)
                val header = deviceHeaderHeight(true, 110f)
                val usable = deviceContentUsable(110f, header, true)
                val compact = 110f < 90f || (true && usable < 75f)
                val plan = WidgetCards.deviceCompactPlan(face, count, ts, usable)
                val title = compactDeviceTitle(face.title, count, compact, plan.shown)
                val bitmap =
                    WidgetPlate.render(
                        ctx, face, rows, 250f, 110f, now = now,
                        style = PlateStyle(), budget = 620_000, notice = notice, actionHeader = true,
                    )
                val name = "widget-card-device-$f-${suffix}-250x110-${fs(scale)}-actionHeader${if (notice == null) "" else "-${lower(notice.phase.name)}"}"
                save(name, "Canvas", "Android WidgetPlate Canvas renderer · synthetic · actionHeader=true; face=$f; devices=$count; shown=${plan.shown}; title=$title", bitmap)
            }
            val wideCtx = scaled(1f)
            val wide =
                WidgetPlate.render(
                    wideCtx, face, deviceRows, 360f, 150f, now = now,
                    style = PlateStyle(), budget = 620_000, actionHeader = true,
                )
            save("widget-card-device-$f-6dev-360x150-fs1.0-actionHeader-wide", "Canvas",
                "Android WidgetPlate Canvas renderer · synthetic · actionHeader=true; face=$f; devices=6; wide", wide)
        }
        for (face in listOf(Face.GRAPH, Face.ORBIT)) {
            for ((phase, label) in listOf(
                RefreshPhase.REFRESHING to "refreshing",
                RefreshPhase.FAILED to "refresh-failed",
                RefreshPhase.STALE to "stale",
            )) {
                val notice = RefreshNotice(phase, if (phase == RefreshPhase.FAILED) "刷新失败" else "", now - 30)
                val ctx = scaled(1.7f)
                val bitmap =
                    WidgetPlate.render(
                        ctx, face, deviceRows.take(6), 250f, 110f, now = now,
                        style = PlateStyle(), budget = 620_000, notice = notice, actionHeader = true,
                    )
                save("widget-card-device-${lower(face.name)}-6dev-250x110-fs1.7-actionHeader-$label", "Canvas",
                    "Android WidgetPlate Canvas renderer · synthetic · face=${face.name}; devices=6; state=$label", bitmap)
            }
        }

        // 2. AI quota: single period, single service dual-period, multi-service, failure/expired.
        val codex =
            Subscription(
                "gallery-codex", "Codex", "",
                windows = listOf(
                    QuotaWindow("5h", 12.5, now + 3600),
                    QuotaWindow("7d", 62.5, now + 86400),
                ),
                measuredAt = now,
            )
        val codexOne = codex.copy(windows = listOf(QuotaWindow("7d", 62.5, now + 86400)))
        val deepseek = Subscription("gallery-deepseek", "DeepSeek", "", balance = "12.80", currency = "CNY", measuredAt = now)
        val qwen =
            Subscription(
                "gallery-qwen", "通义千问", "",
                windows = listOf(QuotaWindow("7d", 3.5, now + 2 * 86400), QuotaWindow("5h", 0.0, now + 600)),
                measuredAt = now,
            )
        val expired =
            Subscription(
                "gallery-old", "已过期服务", expireDate = "2025-01-01",
                windows = listOf(QuotaWindow("7d", 0.0, now - 3600)),
                measuredAt = now - 7200,
            )
        val singleStale =
            Subscription(
                "gallery-codex-stale", "Codex", "",
                windows = listOf(QuotaWindow("7d", 32.0, now + 86400)),
                measuredAt = now - 7200,
            )
        val quotaMulti = listOf(codex, deepseek, qwen)
        canvas("widget-card-quota-single-180x90-fs1.0", 1f, 180f, 90f,
            "AI subscription; single Codex; 180x90 minimum") {
            quota(listOf(codexOne), true, now, emptySet())
        }
        canvas("widget-card-quota-single-250x110-fs1.0", 1f, 250f, 110f,
            "AI subscription; single Codex dual period; 250x110") {
            quota(listOf(codex), true, now, emptySet())
        }
        canvas("widget-card-quota-multi-250x110-fs1.0", 1f, 250f, 110f,
            "AI subscription; multi-service; 250x110") {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-multi-320x140-fs1.0", 1f, 320f, 140f,
            "AI subscription; multi-service; common 320x140") {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-multi-320x140-fs1.7", 1.7f, 320f, 140f,
            "AI subscription; multi-service; 1.7 font") {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-single-250x110-fs1.7-expired-failed", 1.7f, 250f, 110f,
            "AI subscription; expired/failed old reading; 250x110; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 60)) {
            quota(listOf(expired), true, now, setOf("gallery-old"))
        }
        canvas("widget-card-quota-multi-250x110-fs1.7-failed", 1.7f, 250f, 110f,
            "AI subscription; multi-service failure; 250x110; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 60)) {
            quota(quotaMulti, true, now, setOf("gallery-deepseek", "gallery-qwen"))
        }
        canvas("widget-card-quota-multi-250x110-fs1.0-updating", 1f, 250f, 110f,
            "AI subscription; multi-service updating; 250x110",
            notice = RefreshNotice(RefreshPhase.REFRESHING, "更新中", now - 30)) {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-multi-250x110-fs1.0-stale", 1f, 250f, 110f,
            "AI subscription; multi-service stale; 250x110",
            notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 4000)) {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-multi-250x110-fs1.7-stale", 1.7f, 250f, 110f,
            "AI subscription; multi-service stale; 250x110; 1.7 font",
            notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 4000)) {
            quota(quotaMulti, true, now, emptySet())
        }
        canvas("widget-card-quota-single-250x110-fs1.7-stale", 1.7f, 250f, 110f,
            "AI subscription; single-service stale; 250x110; 1.7 font",
            notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 4000)) {
            quota(listOf(singleStale), true, now, emptySet())
        }

        // 3. Node traffic: small, common, multi-node wide, failed/expired, updating/stale.
        val trafficOne =
            TrafficSummary(
                "海岸节点", "12.4 GiB", 0.41f, now + 4 * 86400, "20 GiB", now - 30, false, "gallery-t1",
            )
        val trafficMore =
            listOf(
                trafficOne,
                TrafficSummary("林间节点", "8.6 GiB", 0.53f, now + 9 * 86400, "16 GiB", now - 45, false, "gallery-t2"),
                TrafficSummary("书房节点", "3.1 GiB", 0.18f, now + 2 * 86400, "18 GiB", now - 60, false, "gallery-t3"),
            )
        val trafficFailed =
            TrafficSummary(
                "海岸节点", "3.2 GiB", 0.16f, now - 3600, "20 GiB", now - 7200, true, "gallery-t1",
            )
        canvas("widget-card-traffic-120x72-fs1.0", 1f, 120f, 72f, "node traffic; 120x72 small") {
            shelf(Part.TRAFFIC, Glimpse(at = now - 30, traffic = listOf(trafficOne)))
        }
        canvas("widget-card-traffic-250x110-fs1.0", 1f, 250f, 110f, "node traffic; 250x110 common", editVisible = true) {
            shelf(Part.TRAFFIC, Glimpse(at = now - 30, traffic = listOf(trafficOne)))
        }
        canvas("widget-card-traffic-320x220-fs1.0", 1f, 320f, 220f, "node traffic; wide/high with extra nodes", editVisible = true) {
            shelf(Part.TRAFFIC, Glimpse(at = now - 30, traffic = trafficMore))
        }
        canvas("widget-card-traffic-320x160-fs1.7-failed-expired", 1.7f, 320f, 160f,
            "node traffic; failed old reading/expired; 320x160; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 7200), editVisible = true) {
            shelf(Part.TRAFFIC, Glimpse(at = now - 7200, traffic = listOf(trafficFailed)))
        }
        canvas("widget-card-traffic-250x110-fs1.7-updating", 1.7f, 250f, 110f,
            "node traffic; updating; 250x110; 1.7 font",
            notice = RefreshNotice(RefreshPhase.REFRESHING, "更新中", now - 30), editVisible = true) {
            shelf(Part.TRAFFIC, Glimpse(at = now - 30, traffic = listOf(trafficOne)))
        }
        canvas("widget-card-traffic-250x110-fs1.0-stale", 1f, 250f, 110f,
            "node traffic; stale; 250x110", notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 4000),
            editVisible = true) {
            shelf(Part.TRAFFIC, Glimpse(at = now - 4000, traffic = listOf(trafficOne)))
        }

        // 4. Service package quota group: small overflow, multi-column, failure.
        val groupRows =
            listOf("套餐一", "套餐二", "套餐三", "套餐四", "套餐五", "套餐六").mapIndexed { index, label ->
                TrafficSummary(
                    label + " · " + listOf("海岸", "山城", "湖岸", "河湾", "旧港", "林间")[index],
                    (18 - index * 2).toString() + ".4 GiB",
                    (0.82f - index * .12f).coerceAtLeast(.08f),
                    now + (index + 2) * 86400,
                    "30 GiB",
                    now - 30 - index,
                    false,
                    "gallery-g${index + 1}",
                )
            }
        val groupFailed =
            groupRows.mapIndexed { index, row ->
                if (index == 1) row.copy(failed = true, expires = now - 3600, at = now - 7200) else row
            }
        canvas("widget-card-traffic-group-160x105-fs1.0", 1f, 160f, 105f,
            "package quota group; 160x105 small; overflow +N") {
            shelf(Part.TRAFFIC, Glimpse(d = 1, title = "套餐余量", at = now - 30, traffic = groupRows, a = groupRows.size))
        }
        canvas("widget-card-traffic-group-160x105-fs1.7", 1.7f, 160f, 105f,
            "package quota group; 160x105; 1.7 font; overflow") {
            shelf(Part.TRAFFIC, Glimpse(d = 1, title = "套餐余量", at = now - 30, traffic = groupRows, a = groupRows.size))
        }
        canvas("widget-card-traffic-group-320x180-fs1.0", 1f, 320f, 180f,
            "package quota group; 320x180 multi-column") {
            shelf(Part.TRAFFIC, Glimpse(d = 1, title = "套餐余量", at = now - 30, traffic = groupRows, a = groupRows.size))
        }
        canvas("widget-card-traffic-group-320x180-fs1.7-failed", 1.7f, 320f, 180f,
            "package quota group; failed item; 320x180; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 7200)) {
            shelf(Part.TRAFFIC, Glimpse(d = 1, title = "套餐余量", at = now - 7200, traffic = groupFailed, a = groupFailed.size))
        }
        canvas("widget-card-traffic-group-320x180-fs1.0-updating", 1f, 320f, 180f,
            "package quota group; updating; 320x180",
            notice = RefreshNotice(RefreshPhase.REFRESHING, "更新中", now - 30)) {
            shelf(Part.TRAFFIC, Glimpse(d = 1, title = "套餐余量", at = now - 30, traffic = groupRows, a = groupRows.size))
        }

        // 5. RSS subscriptions card.
        val rss =
            Glimpse(
                title = "FreshRSS", note = "4 个视频源", at = now - 30, a = 7, b = 1, c = 12, d = 3,
                values = listOf(12, 8, 5, 3), labels = listOf("科技", "随笔", "影像", "书摘"),
                videoCount = 4, ready = 3, services = 4,
            )
        val rssUnavailable =
            rss.copy(note = "订阅源不可用", ready = 1, services = 4)
        canvas("widget-card-rss-120x72-fs1.0", 1f, 120f, 72f, "subscription status; 120x72 small") {
            shelf(Part.RSS, rss)
        }
        canvas("widget-card-rss-250x110-fs1.0", 1f, 250f, 110f, "subscription status; 250x110 common") {
            shelf(Part.RSS, rss)
        }
        canvas("widget-card-rss-320x220-fs1.0-detail", 1f, 320f, 220f, "subscription status; 320x220 detail") {
            shelf(Part.RSS, rss)
        }
        canvas("widget-card-rss-320x220-fs1.7", 1.7f, 320f, 220f, "subscription status; 320x220; 1.7 font") {
            shelf(Part.RSS, rss)
        }
        canvas("widget-card-rss-250x110-fs1.0-unavailable-failed", 1f, 250f, 110f,
            "subscription status; unavailable/failed old data", notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 30)) {
            shelf(Part.RSS, rssUnavailable)
        }
        canvas("widget-card-rss-120x72-fs1.7-unavailable", 1.7f, 120f, 72f,
            "subscription status; unavailable; 120x72; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 30)) {
            shelf(Part.RSS, rssUnavailable)
        }
        canvas("widget-card-rss-250x110-fs1.7-updating", 1.7f, 250f, 110f,
            "subscription status; updating; 1.7 font", notice = RefreshNotice(RefreshPhase.REFRESHING, "更新中", now - 30)) {
            shelf(Part.RSS, rss)
        }

        // 6. Music library queue card: normal, hide-song, failed, disabled, updating/stale.
        val music =
            Glimpse(
                title = "合成歌曲", note = "飞牛已连接", at = now - 30,
                a = 2, b = 3, c = 41, d = 0,
            )
        fun musicCard(
            name: String,
            scale: Float,
            w: Float,
            h: Float,
            note: String,
            notice: RefreshNotice? = null,
            g: Glimpse? = null,
            hidden: Boolean = false,
        ) {
            val data = g ?: music
            canvas(name, scale, w, h, note, notice = notice) {
                musicHidden = hidden
                if (hidden) {
                    shelf(Part.MUSIC, redactMusicGlimpse(data, true))
                } else shelf(Part.MUSIC, data)
            }
        }
        musicCard("widget-card-music-120x72-fs1.0", 1f, 120f, 72f, "music queue; 120x72 small")
        musicCard("widget-card-music-320x140-fs1.0", 1f, 320f, 140f, "music queue; 320x140 common")
        musicCard("widget-card-music-320x140-fs1.7", 1.7f, 320f, 140f, "music queue; 320x140; 1.7 font")
        musicCard("widget-card-music-320x140-fs1.0-hide-song", 1f, 320f, 140f, "music queue; hide-song privacy", hidden = true)
        musicCard("widget-card-music-120x72-fs1.7", 1.7f, 120f, 72f, "music queue; 120x72 small; 1.7 font")
        musicCard("widget-card-music-120x72-fs1.7-failed", 1.7f, 120f, 72f, "music queue; failed count",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 30), g = music.copy(a = 1, b = 4, d = 2))
        musicCard("widget-card-music-250x140-fs1.0-updating", 1f, 250f, 140f, "music queue; updating",
            notice = RefreshNotice(RefreshPhase.REFRESHING, "更新中", now - 30))
        musicCard("widget-card-music-250x140-fs1.0-stale", 1f, 250f, 140f, "music queue; stale",
            notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 4000))
        canvas("widget-card-music-120x72-fs1.0-disabled", 1f, 120f, 72f, "music queue; module disabled") {
            dormant(Part.MUSIC, "已关闭")
        }
        canvas("widget-card-music-320x140-fs1.7-disabled", 1.7f, 320f, 140f, "music queue; module disabled; 1.7 font") {
            dormant(Part.MUSIC, "已关闭")
        }

        // 7. Reading card: three original faces, compact/common/large, 1.7 and optional detail.
        val readingG =
            listOf(
                Glimpse(
                    title = "合成续读书名", note = "第二章 海岸与灯塔", at = now - 90, a = 62,
                    values = listOf(14, 22, 12, 43, 56, 17, 46),
                    labels = listOf("一", "二", "三", "四", "五", "六", "七"),
                ),
                Glimpse(
                    title = "合成摘录集",
                    note = "愿你在清晨的潮声里，仍记得纸页折起的海浪，记得旧码头木椅上的风，记得从芦苇荡走来的小路，也记得灯塔亮起时窗边的光。",
                    at = now - 120, a = 38,
                    values = listOf(14, 22, 12, 43, 56, 17, 46),
                    labels = listOf("一", "二", "三", "四", "五", "六", "七"),
                ),
                Glimpse(
                    title = "合成七日阅读", note = "", at = now - 60, a = 46,
                    values = listOf(14, 22, 12, 43, 56, 17, 46),
                    labels = listOf("一", "二", "三", "四", "五", "六", "七"),
                ),
            )
        val readingKinds = listOf("continue", "excerpt", "footprint")
        for (kind in 0..2) {
            val faceName = readingKinds[kind]
            val g = readingG[kind]
            for ((w, h, scale, detail) in listOf(
                ReadingShot(132f, 72f, 1f, false),
                ReadingShot(132f, 72f, 1.7f, false),
                ReadingShot(320f, 138f, 1f, false),
                ReadingShot(320f, 138f, 1.7f, false),
                ReadingShot(350f, 216f, 1f, true),
                ReadingShot(350f, 216f, 1.7f, true),
            )) {
                val ctx = scaled(scale)
                val face = ReadingFace(kind, "synthetic-reading", "", detail)
                canvas(
                    "widget-card-reading-$faceName-${dim(w, h)}-${fs(scale)}${if (detail) "-detail" else ""}",
                    scale, w, h, "reading card; face=$faceName; detail=$detail",
                ) {
                    reading(ctx, face, g)
                }
            }
        }

        // 8. Latest article card: RemoteViews with synthetic account/prefs.
        val articleTitles =
            listOf(
                "合成标题一：海边小镇修复百年灯塔，重新照亮归航的船只",
                "合成标题二：海岸线清晨",
                "合成标题三：旧码头散步",
                "合成标题四：山脊上等风",
                "合成标题五：返程慢车穿过很长的海岸线并停在旧码头尽头",
            )
        val articleExcerpt = "合成正文，清晨的第一班船离开港口，沿岸的观测员正在记录潮水与风向的变化。"
        val articleSources = listOf("河岸观察", "湿地画报", "山野笔记", "城市来信", "海岸周刊")
        val articleSourcesAll = List(15) { i -> articleSources[i % articleSources.size] }
        val articleTitlesAll = List(15) { i ->
            if (i < articleTitles.size) articleTitles[i] else "合成滚动文章 $i：潮汐与社区花园的来信"
        }
        val who = "a".repeat(64)
        val sections = base.getSharedPreferences("sections_v3", 0)
        val clock = base.getSharedPreferences("rss-reader-clock", 0)
        val glance = base.getSharedPreferences("rss-reader-glance", 0)
        val readYouHad = sections.contains(Part.READ_YOU.name)
        val readYouValue = sections.getBoolean(Part.READ_YOU.name, true)
        val selectedHad = clock.contains("selected")
        val selectedValue = clock.getString("selected", null)
        val glanceSnapshot = glance.all.toMap()
        try {
            sections.edit().putBoolean(Part.READ_YOU.name, true).apply()
            clock.edit().putString("selected", who).apply()
            fun writeArticlePrefs(titles: Boolean, variant: String = "normal") {
                val display = JSONArray()
                val details = JSONArray()
                val targets = JSONObject()
                val shown = if (variant == "normal15") articleTitlesAll else articleTitles
                val count = if (variant == "zero") 0 else shown.size
                val nowSeconds = System.currentTimeMillis() / 1000
                if (titles && variant != "zero" && variant != "legacy") shown.indices.forEach { i ->
                    val token = "0123456789abcdef012345" + "%02x".format(i)
                    display.put(shown[i])
                    targets.put(token, JSONObject().put("account", who).put("id", "gallery-article-$i"))
                    details.put(
                        JSONObject()
                            .put("title", shown[i])
                            .apply { if (variant != "titlesOnly") put("excerpt", articleExcerpt) }
                            .put("source", if (variant == "normal15") articleSourcesAll[i] else articleSources[i % articleSources.size])
                            .put("published", nowSeconds - 3600L * (i + 1))
                            .put("unread", i != 2)
                            .put("token", token),
                    )
                } else if (titles && variant == "legacy") articleTitles.forEach { display.put(it) }
                val editor = glance.edit().clear()
                    .putBoolean("enabled.$who", true)
                    .putString("mode.$who", "Unread")
                    .putLong("feed.$who", 0L)
                    .putLong("folder.$who", -1L)
                    .putBoolean("titles.$who", titles)
                    .putBoolean("excerpts.$who", variant != "titlesOnly")
                    .putInt("limit.$who", if (variant == "normal15") 15 else 5)
                    .putString("account", who)
                    .putInt("count", count)
                    .putString("title", "未读 " + count)
                    .putString("scope", if (titles) "所有订阅" else "")
                    .putLong("syncedAt", if (variant == "legacy") 0L else nowSeconds - 120)
                    .putString("display", display.toString())
                    .putString("targets", targets.toString())
                if (variant != "legacy") editor.putString("display_v2", details.toString())
                editor.apply()
            }
            val articleShots =
                listOf(
                    ArticleShot(132f, 72f, 1f, true, "132x72-fs1.0-titles"),
                    ArticleShot(132f, 72f, 1.7f, true, "132x72-fs1.7-titles"),
                    ArticleShot(250f, 110f, 1f, true, "250x110-fs1.0-titles"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-titles"),
                    ArticleShot(320f, 140f, 1.7f, true, "320x140-fs1.7-titles"),
                    ArticleShot(365f, 180f, 1f, true, "365x180-fs1.0-titles"),
                    ArticleShot(365f, 180f, 1.7f, true, "365x180-fs1.7-long-title"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-scroll15", "normal15"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-empty-zero", "zero"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-legacy-old", "legacy"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-title-only", "titlesOnly"),
                    ArticleShot(320f, 280f, 1f, true, "320x280-fs1.0-two-articles"),
                    ArticleShot(110f, 60f, 1f, true, "110x60-fs1.0-minimum"),
                    ArticleShot(320f, 140f, 1f, false, "320x140-fs1.0-privacy-off"),
                    ArticleShot(320f, 140f, 1.7f, false, "320x140-fs1.7-privacy-off"),
                )
            fun checkArticleRows(root: View, shot: ArticleShot) {
                if (!shot.titles || shot.variant == "zero") return
                val bottom = root.height - root.paddingBottom
                fun checkText(text: TextView, y: Int) {
                    check(text.visibility == View.VISIBLE && text.width > 0 && text.height > 0) {
                        "article text has no visible area at ${shot.suffix}"
                    }
                    check(text.text.isNotBlank() && !text.text.contains('\uFFFD')) {
                        "article text is blank or garbled at ${shot.suffix}"
                    }
                    check(text.lineCount in 1..text.maxLines && y + text.bottom <= bottom + 2) {
                        "article text clips at ${shot.suffix}"
                    }
                }
                if (shot.w < 190f || shot.h < 86f) {
                    val title = root.findViewById<TextView>(R.id.inbox_title)
                    val body = root.findViewById<TextView>(R.id.inbox_lines)
                    checkText(title, 0)
                    check(title.text.toString() == articleTitles.first())
                    if (shot.scale == 1f) {
                        checkText(body, 0)
                        check(body.text.toString() == articleExcerpt && title.bottom <= body.top)
                    } else check(body.visibility == View.GONE)
                    return
                }
                val rowList = root.findViewById<android.view.ViewGroup>(R.id.inbox_rows)
                check(rowList.visibility == View.VISIBLE) {
                    "standard article preview must use visible rows at ${shot.suffix}"
                }
                val rows = (0 until rowList.childCount).map { rowList.getChildAt(it) }
                    .filter { it.visibility == View.VISIBLE }
                val expectedRows = if (shot.h >= 280f) 2 else 1
                check(rows.size == expectedRows) {
                    "article preview ${shot.suffix} has ${rows.size} rows, needs $expectedRows complete articles"
                }
                val refresh = root.findViewById<View>(R.id.inbox_refresh)
                check(refresh.visibility == View.VISIBLE && refresh.width > 0 && refresh.height > 0)
                for ((index, row) in rows.withIndex()) {
                    val title = row.findViewById<TextView>(R.id.inbox_row_title)
                    val body = row.findViewById<TextView>(R.id.inbox_row_excerpt)
                    val meta = row.findViewById<TextView>(R.id.inbox_row_meta)
                    val y = rowList.top + row.top
                    check(rowList.top + row.bottom <= bottom + 2) {
                        "article row outer bounds clip at ${shot.suffix}"
                    }
                    checkText(title, y)
                    check(title.text.toString() == articleTitles[index] && title.width == row.width)
                    val wrapped = shot.scale == 1f && shot.w >= 320f
                    if (index == 0 && wrapped) check(title.lineCount >= 2) {
                        "long article title must wrap at ${shot.suffix}"
                    }
                    val excerpts = shot.variant != "legacy" && shot.variant != "titlesOnly"
                    if (excerpts) {
                        checkText(body, y)
                        check(body.text.toString() == articleExcerpt && body.width == title.width)
                        check(title.bottom <= body.top && body.bottom <= meta.top)
                        if (wrapped) check(body.lineCount >= 2) {
                            "article body lost its second line at ${shot.suffix}"
                        }
                    } else check(body.visibility == View.GONE && body.text.isEmpty())
                    if (shot.variant != "legacy") {
                        checkText(meta, y)
                        check(meta.text.startsWith(articleSources[index]) && title.bottom <= meta.top)
                        check(meta.width == title.width && title.textSize > meta.textSize)
                    } else check(meta.visibility == View.GONE)
                }
            }
            for (shot in articleShots) {
                writeArticlePrefs(shot.titles, shot.variant)
                remote(
                    "widget-card-article-${shot.suffix}", shot.scale, shot.w, shot.h,
                    "latest article; titles=${shot.titles}; variant=${shot.variant}; privacy=${shot.titles}",
                    validate = { root ->
                        if (!shot.titles) {
                            val message = root.findViewById<TextView>(R.id.inbox_message)
                            check(message.text.toString() == "打开最新文章") { "privacy leak in article gallery" }
                            fun texts(v: View): List<String> = buildList {
                                if (v is TextView) add(v.text.toString())
                                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) addAll(texts(v.getChildAt(i)))
                            }
                            check(texts(root).none {
                                it.contains("合成标题") || it.contains("河岸观察") || it.contains("合成正文")
                            }) {
                                "privacy leak in article gallery"
                            }
                        } else if (shot.variant != "zero" && shot.variant != "legacy") {
                            fun texts(v: View): List<String> = buildList {
                                if (v is TextView) add(v.text.toString())
                                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) addAll(texts(v.getChildAt(i)))
                            }
                            val allTexts = texts(root)
                            check(allTexts.any { it.contains("合成") }) { "article gallery missing row title" }
                            check(allTexts.none { it.contains('\uFFFD') }) {
                                "garbled article text in gallery"
                            }
                            check(allTexts.none { it.contains("未读 1 / 1") || it.contains("来源 河岸观察、") }) {
                                "shared source/unread denominator returned"
                            }
                        }
                        checkArticleRows(root, shot)
                    },
                ) { ctx -> ReaderCards.preview(ctx, shot.w.roundToInt(), shot.h.roundToInt()) }
            }
        } finally {
            val e = sections.edit()
            if (readYouHad) e.putBoolean(Part.READ_YOU.name, readYouValue) else e.remove(Part.READ_YOU.name)
            e.apply()
            val cedit = clock.edit()
            if (selectedHad) cedit.putString("selected", selectedValue) else cedit.remove("selected")
            cedit.apply()
            restorePrefs(glance, glanceSnapshot)
        }

        // 9./10. Album and lyric cards: actual RemoteViews, cover/placeholders/LP/three keys/detail/privacy.
        val track =
            Track(
                "gallery-track-1", "潮汐信笺", "十二月的回声", "海岸三重奏", "本机", 245,
                "song", "", "", 0, "",
            )
        val nextTrack = track.copy(key = "gallery-track-2", name = "小城夜航", album = "夜航电台")
        val deck = Deck(listOf(track, nextTrack, track.copy(key = "gallery-track-3", name = "林间慢车")))
        val words =
            LyricTimeline.parse(
                "[00:01]潮水写下一行字\n[00:05]搁浅在灯塔的影子里\n[00:12]有一只小小的白船\n[00:18]绕过长满青草的岛屿",
            )
        val art = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        try {
            val canvasArt = Canvas(art)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvasArt.drawColor(0xff25445c.toInt())
            paint.color = 0xfff7b879.toInt()
            canvasArt.drawCircle(116f, 48f, 34f, paint)
            paint.color = 0xffefdfbf.toInt()
            for (i in 0..5) canvasArt.drawCircle(24f + i * 23f, 122f + (i % 2) * 12f, 18f + i * 2f, paint)
            paint.color = 0xff418d8c.toInt()
            canvasArt.drawRect(0f, 144f, 160f, 160f, paint)

            val recordId = 881001
            val playbackId = 881002
            val musicPrefs = MusicRoutes.prefs(base)
            val sectionPrefs = base.getSharedPreferences("sections_v3", 0)
            val musicModuleHad = sectionPrefs.contains(Part.MUSIC.name)
            val musicModuleValue = sectionPrefs.getBoolean(Part.MUSIC.name, true)
            val musicKeys = listOf(
                "hide-song", "detail-record-$recordId", "hide-record-$recordId", "detail-playback-$playbackId",
            )
            val musicPrior = musicKeys.associateWith { musicPrefs.contains(it) to musicPrefs.getBoolean(it, false) }
            try {
                sectionPrefs.edit().putBoolean(Part.MUSIC.name, true).apply()
                musicKeys.forEach { musicPrefs.edit().remove(it).apply() }
                fun record(
                    name: String,
                    style: RecordStyle,
                    scale: Float,
                    w: Int,
                    h: Int,
                    cover: Bitmap?,
                    note: String,
                ) {
                    remote(
                        name, scale, w.toFloat(), h.toFloat(), note,
                    ) { ctx -> RecordCards.content(ctx, style, recordId, w, deck, words, 0, cover, h) }
                }
                record("widget-card-album-208x102-fs1.0-cover", RecordStyle.ALBUM, 1f, 208, 102, art, "album; cover; 208x102 minimum")
                record("widget-card-album-208x102-fs1.7-cover", RecordStyle.ALBUM, 1.7f, 208, 102, art, "album; cover; 208x102 minimum; 1.7 font")
                record("widget-card-album-248x110-fs1.0-cover", RecordStyle.ALBUM, 1f, 248, 110, art, "album; cover; 248x110")
                record("widget-card-album-250x110-fs1.0-noart", RecordStyle.ALBUM, 1f, 250, 110, null, "album; no-art disc placeholder; 250x110")
                record("widget-card-album-340x150-fs1.0-cover", RecordStyle.ALBUM, 1f, 340, 150, art, "album; cover; 340x150 original horizontal")
                record("widget-card-album-340x150-fs1.7-cover", RecordStyle.ALBUM, 1.7f, 340, 150, art, "album; cover; 340x150; 1.7 font")
                musicPrefs.edit().putBoolean("detail-record-$recordId", true).apply()
                record("widget-card-album-340x150-fs1.0-detail", RecordStyle.ALBUM, 1f, 340, 150, art, "album; detail next-track")
                record("widget-card-album-400x180-fs1.0-detail", RecordStyle.ALBUM, 1f, 400, 180, art, "album; detail next-track; large/wide")
                musicPrefs.edit().putBoolean("detail-record-$recordId", false).putBoolean("hide-record-$recordId", true).apply()
                record("widget-card-album-340x150-fs1.0-privacy", RecordStyle.ALBUM, 1f, 340, 150, art, "album; hide-record privacy")
                musicPrefs.edit().putBoolean("hide-record-$recordId", false).apply()

                record("widget-card-lyric-208x102-fs1.0", RecordStyle.LYRICS, 1f, 208, 102, null, "lyric; 208x102 minimum")
                record("widget-card-lyric-208x102-fs1.7", RecordStyle.LYRICS, 1.7f, 208, 102, null, "lyric; 208x102 minimum; 1.7 font")
                record("widget-card-lyric-248x110-fs1.0", RecordStyle.LYRICS, 1f, 248, 110, null, "lyric; 248x110")
                record("widget-card-lyric-340x150-fs1.0", RecordStyle.LYRICS, 1f, 340, 150, null, "lyric; 340x150 common")
                record("widget-card-lyric-340x150-fs1.7", RecordStyle.LYRICS, 1.7f, 340, 150, null, "lyric; 340x150; 1.7 font")
                musicPrefs.edit().putBoolean("detail-record-$recordId", true).apply()
                record("widget-card-lyric-340x150-fs1.0-detail", RecordStyle.LYRICS, 1f, 340, 150, null, "lyric; detail artist/album")
                record("widget-card-lyric-400x180-fs1.0-detail", RecordStyle.LYRICS, 1f, 400, 180, null, "lyric; detail artist/album; large/wide")
                musicPrefs.edit().putBoolean("detail-record-$recordId", false).putBoolean("hide-song", true).apply()
                record("widget-card-lyric-340x150-fs1.0-privacy", RecordStyle.LYRICS, 1f, 340, 150, null, "lyric; hide-song privacy")
                musicPrefs.edit().putBoolean("hide-song", false).apply()

                // 11. Playback card: 4x1 compact/common/large font/detail/privacy.
                musicPrefs.edit().putBoolean("hide-song", false).apply()
                remote("widget-card-playback-185x48-fs1.0-compact", 1f, 185f, 48f,
                    "playback; 185x48 compact; two-line title + three 48dp keys") { ctx ->
                    PlaybackCard.view(ctx, deck, 185, 48, playbackId)
                }
                remote("widget-card-playback-185x48-fs1.7-compact", 1.7f, 185f, 48f,
                    "playback; 185x48 compact; 1.7 font; two-line title + three 48dp keys") { ctx ->
                    PlaybackCard.view(ctx, deck, 185, 48, playbackId)
                }
                remote("widget-card-playback-250x52-fs1.0", 1f, 250f, 52f,
                    "playback; 250x52 common") { ctx -> PlaybackCard.view(ctx, deck, 250, 52, playbackId) }
                remote("widget-card-playback-340x60-fs1.0", 1f, 340f, 60f,
                    "playback; 340x60 common with disc") { ctx -> PlaybackCard.view(ctx, deck, 340, 60, playbackId) }
                remote("widget-card-playback-340x60-fs1.7", 1.7f, 340f, 60f,
                    "playback; 340x60; 1.7 font") { ctx -> PlaybackCard.view(ctx, deck, 340, 60, playbackId) }
                musicPrefs.edit().putBoolean("detail-playback-$playbackId", true).apply()
                remote("widget-card-playback-340x60-fs1.0-detail", 1f, 340f, 60f,
                    "playback; detail album/queue") { ctx -> PlaybackCard.view(ctx, deck, 340, 60, playbackId) }
                musicPrefs.edit().putBoolean("detail-playback-$playbackId", false).putBoolean("hide-song", true).apply()
                remote("widget-card-playback-340x60-fs1.0-privacy", 1f, 340f, 60f,
                    "playback; hide-song privacy") { ctx -> PlaybackCard.view(ctx, deck, 340, 60, playbackId) }
                musicPrefs.edit().putBoolean("hide-song", false).apply()
                remote("widget-card-playback-411x80-fs1.7", 1.7f, 411f, 80f,
                    "playback; 411x80 wide/large; 1.7 font") { ctx -> PlaybackCard.view(ctx, deck, 411, 80, playbackId) }
            } finally {
                restoreBool(musicPrefs, musicKeys, musicPrior)
                val editor = sectionPrefs.edit()
                if (musicModuleHad) editor.putBoolean(Part.MUSIC.name, musicModuleValue)
                else editor.remove(Part.MUSIC.name)
                editor.apply()
            }
        } finally {
            art.recycle()
        }

        // 12. Owned node traffic: common/compact/stale/failed/wide.
        val ownedDay = { at: Long ->
            Instant.ofEpochSecond(at).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString()
        }
        val ownedFresh =
            listOf(
                OwnedNode("coast", "海岸一号", now, ownedDay(now), 3_758_096_384L, 16_643_504_128L),
                OwnedNode("grove", "林间二号", now, ownedDay(now), 752_877_568L, 7_247_757_312L),
            )
        val ownedStale =
            listOf(
                OwnedNode("coast", "海岸一号", now - 100_000, ownedDay(now - 100_000), 3_758_096_384L, 16_643_504_128L),
                OwnedNode("grove", "林间二号", now - 100_000, ownedDay(now - 100_000), 752_877_568L, 7_247_757_312L),
            )
        val ownedNormal = OwnedFace(ownedFresh, now)
        val ownedFailed = OwnedFace(ownedStale, now, failed = true)
        canvas("widget-card-owned-242x110-fs1.0", 1f, 242f, 110f, "owned traffic; 242x110 common") {
            owned(ownedNormal)
        }
        canvas("widget-card-owned-176x88-fs1.0", 1f, 176f, 88f, "owned traffic; 176x88 compact") {
            owned(ownedNormal)
        }
        canvas("widget-card-owned-320x160-fs1.0", 1f, 320f, 160f, "owned traffic; 320x160 wide/large") {
            owned(ownedNormal)
        }
        canvas("widget-card-owned-242x110-fs1.7-failed-stale", 1.7f, 242f, 110f,
            "owned traffic; failed stale old value; 1.7 font",
            notice = RefreshNotice(RefreshPhase.FAILED, "刷新失败", now - 100_000)) {
            owned(ownedFailed)
        }
        canvas("widget-card-owned-176x88-fs1.7-stale", 1.7f, 176f, 88f,
            "owned traffic; stale old value; compact; 1.7 font",
            notice = RefreshNotice(RefreshPhase.STALE, "待更新", now - 100_000)) {
            owned(ownedFailed)
        }

        // 13. Ops/backup: actual RemoteViews compact/standard/large, failure/updating/stale.
        val opsNormal =
            "巡检正常  ·  服务器 4 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
                "活动事件 0  ·  备份失败 0 · 待传 0 ·  空书库 0 项"
        val opsBackupIssue =
            "巡检提醒  ·  原因 磁盘空间  ·  服务器 3 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
                "活动事件 1  ·  备份失败 2 · 待传 1 ·  空书库 1 项无归档"
        fun opsShot(
            name: String,
            scale: Float,
            w: Float,
            h: Float,
            phase: RefreshPhase,
            refreshing: Boolean,
            previous: String,
            useCapacity: Boolean,
            note: String,
        ) {
            val ts = WidgetSizing.textScale(scale)
            val kind = opsWidgetLayoutKind(w, h, ts)
            val kindName =
                when (kind) {
                    OPS_WIDGET_COMPACT -> "compact"
                    OPS_WIDGET_LARGE -> "large"
                    else -> "standard"
                }
            remote(
                name, scale, w, h, "ops/backup RemoteViews; kind=$kindName; $note",
                validate = { root ->
                    if (kind == OPS_WIDGET_COMPACT) {
                        val refresh = root.findViewById<View>(R.id.ops_widget_refresh)
                        val need = (48f * root.resources.displayMetrics.density).roundToInt()
                        check(refresh.visibility == View.VISIBLE && refresh.width >= need - 1 && refresh.height >= need - 1) {
                            "ops compact refresh target below 48dp"
                        }
                    }
                },
            ) { ctx ->
                val layout = when (kind) {
                    OPS_WIDGET_COMPACT -> R.layout.ops_widget_compact
                    OPS_WIDGET_LARGE -> R.layout.ops_widget_large
                    else -> R.layout.ops_widget
                }
                val compactState = opsWidgetCompactState(true, refreshing, phase, previous)
                val state =
                    when (kind) {
                        OPS_WIDGET_COMPACT -> compactState
                        else -> previous
                    }
                val detail =
                    if (!useCapacity) "保留上次巡检结果：$previous"
                    else opsWidgetDetailText(
                        if (note.contains("backup-issue")) opsBackupIssue else opsNormal, kind,
                    )
                RemoteViews(ctx.packageName, layout).apply {
                    setTextViewText(R.id.ops_widget_title, "巡检与备份")
                    setTextViewText(R.id.ops_widget_state, state)
                    setTextViewText(R.id.ops_widget_detail, detail)
                    if (kind == OPS_WIDGET_COMPACT) {
                        setViewVisibility(R.id.ops_widget_title, View.GONE)
                        setViewVisibility(R.id.ops_widget_detail, View.GONE)
                    } else {
                        setViewVisibility(R.id.ops_widget_title, View.VISIBLE)
                        setViewVisibility(R.id.ops_widget_detail, View.VISIBLE)
                    }
                    setViewVisibility(R.id.ops_widget_refresh, View.VISIBLE)
                    setContentDescription(R.id.ops_widget_refresh, "刷新巡检")
                    setContentDescription(R.id.ops_widget_root, "巡检与备份，$state，$detail")
                    val stateColor =
                        when {
                            refreshing -> 0xFF617086.toInt()
                            phase == RefreshPhase.FAILED -> 0xFFB45309.toInt()
                            phase == RefreshPhase.STALE -> 0xFF8A6A2F.toInt()
                            else -> 0xFF087865.toInt()
                        }
                    setTextColor(R.id.ops_widget_state, stateColor)
                    setTextColor(
                        R.id.ops_widget_detail,
                        when (phase) {
                            RefreshPhase.FAILED -> 0xFFB45309.toInt()
                            RefreshPhase.STALE -> 0xFF8A6A2F.toInt()
                            else -> 0xFF617086.toInt()
                        },
                    )
                }
            }
        }
        opsShot("widget-card-ops-140x70-fs1.0-failed-old", 1f, 140f, 70f,
            RefreshPhase.FAILED, false, "巡检正常 · 上次旧值", false, "compact refresh failed, old value kept")
        opsShot("widget-card-ops-140x70-fs1.7-failed-old", 1.7f, 140f, 70f,
            RefreshPhase.FAILED, false, "巡检正常 · 上次旧值", false, "compact refresh failed, old value kept; 1.7 font")
        opsShot("widget-card-ops-140x70-fs1.0-updating", 1f, 140f, 70f,
            RefreshPhase.REFRESHING, true, "巡检正常 · 上次旧值", false, "compact updating, old value kept")
        opsShot("widget-card-ops-140x70-fs1.0-stale", 1f, 140f, 70f,
            RefreshPhase.STALE, false, "巡检正常 · 上次旧值", false, "compact stale, old value kept")
        opsShot("widget-card-ops-180x90-fs1.0-capacity-backup", 1f, 180f, 90f,
            RefreshPhase.IDLE, false, "巡检正常", true, "normal patrol/capacity sample; backup failures 0")
        opsShot("widget-card-ops-320x140-fs1.0-capacity-backup", 1f, 320f, 140f,
            RefreshPhase.IDLE, false, "巡检正常", true, "normal patrol/capacity sample; backup failures 0")
        opsShot("widget-card-ops-320x180-fs1.7-capacity-backup", 1.7f, 320f, 180f,
            RefreshPhase.IDLE, false, "巡检正常", true, "normal patrol/capacity sample; 1.7 font")
        opsShot("widget-card-ops-320x140-fs1.0-backup-issue", 1f, 320f, 140f,
            RefreshPhase.IDLE, false, "巡检提醒", true,
            "backup-issue synthetic anomaly sample; not a real fault")
        opsShot("widget-card-ops-180x90-fs1.7-compact-failed", 1.7f, 180f, 90f,
            RefreshPhase.FAILED, false, "巡检正常 · 上次旧值", false, "1.7 font compact failed")

        validateTargetFrames(output)

        val manifest = File(output, "widget-gallery-manifest.txt")
        manifest.writeText(
            buildString {
                appendLine("Synthetic Android widget gallery for the combined candidate.")
                appendLine("Engines: Canvas = Board/WidgetPlate Canvas renderer; RemoteViews = actual RemoteViews inflated, measured and drawn in the instrumentation process.")
                appendLine("Not generated by AppWidgetHost, a launcher, ColorOS or a real device/profile; no network or private data was used.")
                shots.forEach { appendLine("${it.file}\t${it.engine}\t${it.note}") }
            },
            Charsets.UTF_8,
        )
    }

    /**
     * Client-side post-render checks for the target large-font gallery frames.
     * Mirrors the merged service geometry/Paint assertions for owned/RSS/music/
     * traffic/quota slots, then decodes the actual Canvas PNGs to require real
     * rendered pixels and requested aspect ratios. This is intentionally stricter
     * than checking for file names or manifest fields.
     */
    private fun validateTargetFrames(output: File) {
        val scale = WidgetSizing.textScale(1.7f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun textHeight(text: String, baseSize: Float, bold: Boolean): Float {
            paint.typeface =
                Typeface.create(
                    if (bold) "sans-serif" else "sans-serif-medium",
                    if (bold) Typeface.BOLD else Typeface.NORMAL,
                )
            paint.textSize = baseSize.coerceAtLeast(6f) * scale
            val fm = paint.fontMetrics
            return fm.descent - fm.ascent
        }

        fun textWidth(text: String, baseSize: Float, bold: Boolean): Float {
            paint.typeface =
                Typeface.create(
                    if (bold) "sans-serif" else "sans-serif-medium",
                    if (bold) Typeface.BOLD else Typeface.NORMAL,
                )
            paint.textSize = baseSize.coerceAtLeast(6f) * scale
            return paint.measureText(text)
        }

        fun fits(scope: String, text: String, baseSize: Float, band: Float, bold: Boolean = true): Float {
            val height = textHeight(text, baseSize, bold)
            check(height <= band + .75f) { "$scope text='$text' height=$height band=$band" }
            return height
        }

        fun inside(scope: String, value: Float, low: Float, high: Float) {
            check(value >= low - .01f && value <= high + .01f) {
                "$scope=$value outside [$low, $high]"
            }
        }

        fun decodedCanvas(name: String, width: Float, height: Float) {
            val file = File(output, "$name.png")
            check(file.isFile && file.length() > 0) { "missing rendered target $name" }
            val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: error("cannot decode $name")
            try {
                check(bitmap.width > 0 && bitmap.height > 0) { "empty canvas $name" }
                val ratio = bitmap.width.toFloat() / bitmap.height.toFloat()
                check(abs(ratio - width / height) <= .06f) {
                    "$name canvas ratio=$ratio expected=${width / height}"
                }
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val step = max(1, pixels.size / 4096)
                val colors = mutableSetOf<Int>()
                var index = 0
                while (index < pixels.size) {
                    colors += pixels[index]
                    if (colors.size >= 3) break
                    index += step
                }
                check(colors.size >= 2) { "$name Canvas must contain a rendered panel and text" }
            } finally {
                bitmap.recycle()
            }
        }

        val targets =
            listOf(
                Triple("widget-card-owned-176x88-fs1.7-stale", 176f, 88f),
                Triple("widget-card-owned-242x110-fs1.7-failed-stale", 242f, 110f),
                Triple("widget-card-rss-250x110-fs1.7-updating", 250f, 110f),
                Triple("widget-card-rss-320x220-fs1.7", 320f, 220f),
                Triple("widget-card-music-120x72-fs1.7", 120f, 72f),
                Triple("widget-card-music-120x72-fs1.7-failed", 120f, 72f),
                Triple("widget-card-traffic-320x160-fs1.7-failed-expired", 320f, 160f),
                Triple("widget-card-traffic-250x110-fs1.7-updating", 250f, 110f),
                Triple("widget-card-traffic-group-320x180-fs1.7-failed", 320f, 180f),
                Triple("widget-card-traffic-group-160x105-fs1.7", 160f, 105f),
                Triple("widget-card-quota-multi-250x110-fs1.7-failed", 250f, 110f),
                Triple("widget-card-quota-multi-250x110-fs1.7-stale", 250f, 110f),
                Triple("widget-card-quota-single-250x110-fs1.7-stale", 250f, 110f),
                Triple("widget-card-quota-single-250x110-fs1.7-expired-failed", 250f, 110f),
            )
        for ((name, width, height) in targets) decodedCanvas(name, width, height)

        // Owned 176x88 and 242x110: two compact rows in real slot bands.
        for ((width, height) in listOf(176f to 88f, 242f to 110f)) {
            check(WidgetCards.ownedCompact(width, height, scale)) {
                "owned target must be compact at width=$width height=$height"
            }
            for (index in 0..1) {
                val slot = ownedSlotGeometry(height, index, scale, compact = true)
                val titleH = fits("owned title", "海岸一号", slot.titleSize, slot.band)
                val totalH = fits("owned total", "19.0 GiB", slot.totalSize, slot.band)
                val subH = fits("owned sub", "刷新失败", slot.subSize, slot.band)
                check(slot.titleY + maxOf(titleH, totalH) / 2f <= slot.subY - subH / 2f + .1f) {
                    "owned row $index title/total overlaps sub"
                }
                check(slot.titleY - slot.band / 2f >= slot.slotTop - .01f) {
                    "owned title band escapes slot top"
                }
                check(slot.subY + slot.band / 2f <= slot.slotBottom + .01f) {
                    "owned sub band escapes slot bottom"
                }
                inside("owned slotTop", slot.slotTop, 0f, height)
                inside("owned slotBottom", slot.slotBottom, 0f, height)
                inside("owned title center", slot.titleY, slot.slotTop, slot.slotBottom)
                inside("owned sub center", slot.subY, slot.slotTop, slot.slotBottom)
            }
        }

        // RSS 250x110 and 320x220.
        for ((width, height) in listOf(250f to 110f, 320f to 220f)) {
            val bands = shelfBands(height, scale, 13f, minOf(38f, height * .264f), 11.6f)
            val headerH = fits("rss header", "FreshRSS", bands.headerSize, bands.headerBand)
            val mainH = fits("rss main", "7", bands.mainSize, bands.mainBand)
            val statsH =
                fits(
                    "rss stats",
                    "3 组  ·  12 源  ·  1 异常",
                    bands.statsSize,
                    bands.statsBand,
                    false,
                )
            check(bands.headerY + headerH / 2f <= bands.mainY - mainH / 2f - .5f) {
                "rss width=$width header overlaps main"
            }
            check(bands.mainY + mainH / 2f <= bands.statsY - statsH / 2f - .5f) {
                "rss width=$width main overlaps stats"
            }
            check(bands.headerY - bands.headerBand / 2f >= bands.padY - .01f) {
                "rss header band escapes top"
            }
            check(bands.mainY - bands.mainBand / 2f >= bands.mainTop - .01f) {
                "rss main band escapes top"
            }
            check(bands.mainY + bands.mainBand / 2f <= bands.mainBottom + .01f) {
                "rss main band escapes bottom"
            }
            check(bands.statsY + bands.statsBand / 2f <= height - bands.padY + .01f) {
                "rss stats band escapes bottom"
            }
            inside("rss header top", bands.headerY - headerH / 2f, 0f, height)
            inside("rss main top", bands.mainY - mainH / 2f, bands.mainTop, bands.mainBottom)
            inside("rss main bottom", bands.mainY + mainH / 2f, bands.mainTop, bands.mainBottom)
            inside("rss stats bottom", bands.statsY + statsH / 2f, 0f, height)
            val side = shelfSidePlan(3, bands.mainBand, scale)
            if (height >= 200f) check(side.rows == 3) { "rss 320x220 side rows=${side.rows}" }
            else check(side.rows in 1..2) { "rss 250x110 side rows=${side.rows}" }
            if (side.rows > 0) {
                val sideH = fits("rss side", "科技", side.fontSize, side.band, false)
                check(sideH <= side.band + .75f)
                val totalH = side.band * side.rows + side.gap * (side.rows - 1)
                check(totalH <= bands.mainBand + .1f) {
                    "rss side plan total=$totalH exceeds mainBand=${bands.mainBand}"
                }
                val firstY = bands.mainTop + (bands.mainBand - totalH) * .5f + side.band * .5f
                val lastY = firstY + (side.rows - 1) * (side.band + side.gap)
                check(firstY - side.band * .5f >= bands.mainTop - .01f) {
                    "rss side first row escapes top"
                }
                check(lastY + side.band * .5f <= bands.mainBottom + .01f) {
                    "rss side last row escapes bottom"
                }
            }
        }

        // Music library 120x72 at 1.7.
        val musicBands = shelfBands(72f, scale, 12.5f, minOf(22f, 72f * .18f), 11.5f)
        val musicHeaderH = fits("music header", "音乐", musicBands.headerSize, musicBands.headerBand)
        fits("music header long", "音乐库", musicBands.headerSize, musicBands.headerBand)
        val musicMainH = fits("music main", "5 首", musicBands.mainSize, musicBands.mainBand)
        val musicStatsH = fits("music stats", "失败 2", musicBands.statsSize, musicBands.statsBand, false)
        fits("music stats normal", "已入库 41", musicBands.statsSize, musicBands.statsBand, false)
        check(musicBands.headerY + musicHeaderH / 2f <= musicBands.mainY - musicMainH / 2f - .5f) {
            "music header overlaps main"
        }
        check(musicBands.mainY + musicMainH / 2f <= musicBands.statsY - musicStatsH / 2f - .5f) {
            "music main overlaps stats"
        }
        check(musicBands.headerY - musicBands.headerBand / 2f >= musicBands.padY - .01f) {
            "music header band escapes top"
        }
        check(musicBands.mainY - musicBands.mainBand / 2f >= musicBands.mainTop - .01f) {
            "music main band escapes top"
        }
        check(musicBands.mainY + musicBands.mainBand / 2f <= musicBands.mainBottom + .01f) {
            "music main band escapes bottom"
        }
        check(musicBands.statsY + musicBands.statsBand / 2f <= 72f - musicBands.padY + .01f) {
            "music stats band escapes bottom"
        }
        inside("music header top", musicBands.headerY - musicHeaderH / 2f, 0f, 72f)
        inside("music main bottom", musicBands.mainY + musicMainH / 2f, musicBands.mainTop, musicBands.mainBottom)
        inside("music stats bottom", musicBands.statsY + musicStatsH / 2f, 0f, 72f)

        // Traffic 320x160 and 250x110 at 1.7.
        for ((width, height) in listOf(320f to 160f, 250f to 110f)) {
            val bands = trafficBands(height, scale)
            val headerH = fits("traffic header", "海岸节点", bands.headerSize, bands.headerBand)
            val mainH = fits("traffic main", "12.4 GiB", bands.mainSize, bands.mainBand)
            val dueH = fits("traffic due", "剩余 2 天", bands.dueSize, bands.dueBand)
            val padY = minOf(10f, height * .08f)
            check(bands.headerY - bands.headerBand / 2f >= padY - .01f) {
                "traffic header band escapes top"
            }
            check(bands.dueY + bands.dueBand / 2f <= height - padY + .01f) {
                "traffic due band escapes bottom"
            }
            check(bands.mainY - bands.mainBand / 2f >= bands.mainTop - .01f) {
                "traffic main band escapes top"
            }
            check(bands.mainY + bands.mainBand / 2f <= bands.mainBottom + .01f) {
                "traffic main band escapes bottom"
            }
            if (bands.showMeta) {
                val metaH = fits("traffic meta", "上次记录", bands.metaSize, bands.metaBand, false)
                fits("traffic meta long", "套餐流量  20 GiB", bands.metaSize, bands.metaBand, false)
                check(bands.headerY + headerH / 2f <= bands.metaY - metaH / 2f - .25f) {
                    "traffic header overlaps meta at width=$width"
                }
                check(bands.metaY + metaH / 2f <= bands.mainY - mainH / 2f - .5f) {
                    "traffic meta overlaps main at width=$width"
                }
                check(bands.metaY - bands.metaBand / 2f >= bands.headerY + bands.headerBand / 2f - .01f) {
                    "traffic meta band overlaps header band at width=$width"
                }
                inside("traffic meta top", bands.metaY - metaH / 2f, 0f, height)
            } else {
                check(bands.headerY + headerH / 2f <= bands.mainY - mainH / 2f - .5f) {
                    "traffic header overlaps main at width=$width"
                }
            }
            check(bands.mainY + mainH / 2f <= bands.dueY - dueH / 2f - .5f) {
                "traffic main overlaps due at width=$width"
            }
            inside("traffic header top", bands.headerY - headerH / 2f, 0f, height)
            inside("traffic main top", bands.mainY - mainH / 2f, bands.mainTop, bands.mainBottom)
            inside("traffic main bottom", bands.mainY + mainH / 2f, bands.mainTop, bands.mainBottom)
            inside("traffic due bottom", bands.dueY + dueH / 2f, 0f, height)
        }

        // Package group traffic 320x180 failed and 160x105 at 1.7: dynamic row bands,
        // name/main/date/percentage text bands, and the progress bar band.
        for (group in listOf(
            GroupTarget(320f, 180f, "套餐余量  +3", true, 3),
            GroupTarget(160f, 105f, "套餐  +4", false, 2),
        )) {
            val plan =
                groupTrafficPlan(
                    group.width, group.height, scale, 6,
                    noticeActive = group.noticeActive, editVisible = false,
                )
            check(plan.columns == 1) {
                "group ${group.width}x${group.height} columns=${plan.columns} expected 1 at 1.7"
            }
            check(plan.rows == group.rows && plan.shown == group.rows) {
                "group ${group.width}x${group.height} rows=${plan.rows} shown=${plan.shown} expected=${group.rows}"
            }
            val headerH = fits("group header", group.title, plan.headerSize, plan.headerBand)
            check(textWidth(group.title, plan.headerSize, true) <= plan.headerMax + .75f) {
                "group ${group.width}x${group.height} header exceeds headerMax=${plan.headerMax}"
            }
            val nameH = fits("group name", "套餐二 · 山城", plan.nameSize, plan.nameBand)
            val metaH = fits("group meta", "上次记录", plan.metaSize, plan.nameBand, false)
            fits("group meta date", "剩余 2 天", plan.metaSize, plan.nameBand, false)
            val mainH = fits("group main", "16.4 GiB", plan.mainSize, plan.mainBand)
            val auxH = fits("group aux", "44%", plan.auxSize, plan.mainBand)
            check(plan.headerY + headerH / 2f <= plan.contentTop + .01f) {
                "group ${group.width}x${group.height} header overlaps content top"
            }
            check(plan.headerY - headerH / 2f >= -.01f) {
                "group ${group.width}x${group.height} header escapes top"
            }
            check(plan.barH >= 2f) {
                "group ${group.width}x${group.height} bar height=${plan.barH} below 2"
            }
            check(
                plan.nameBand + plan.innerGap + plan.mainBand + plan.innerGap + plan.barH <=
                    plan.rowBand + .05f,
            ) {
                "group ${group.width}x${group.height} text/bar bands exceed rowBand=${plan.rowBand}"
            }
            for (row in 0 until plan.rows) {
                val rowTop = plan.contentTop + row * (plan.rowBand + plan.rowGap)
                val nameCenter = rowTop + plan.nameBand * .5f
                val mainCenter =
                    rowTop + plan.nameBand + plan.innerGap + plan.mainBand * .5f
                val barTop = rowTop + plan.rowBand - plan.barH
                check(nameCenter + maxOf(nameH, metaH) / 2f <= mainCenter - mainH / 2f - .1f) {
                    "group ${group.width}x${group.height} row $row name/date overlaps main"
                }
                check(mainCenter + maxOf(mainH, auxH) / 2f <= barTop + .05f) {
                    "group ${group.width}x${group.height} row $row main/aux overlaps progress bar"
                }
                check(nameCenter - plan.nameBand * .5f >= rowTop - .01f) {
                    "group ${group.width}x${group.height} row $row name band escapes row top"
                }
                check(nameCenter + plan.nameBand * .5f <= rowTop + plan.nameBand + .01f) {
                    "group ${group.width}x${group.height} row $row name band exceeds name band"
                }
                check(
                    mainCenter - plan.mainBand * .5f >=
                        rowTop + plan.nameBand + plan.innerGap - .01f,
                ) {
                    "group ${group.width}x${group.height} row $row main band escapes top"
                }
                check(
                    mainCenter + plan.mainBand * .5f <=
                        rowTop + plan.rowBand - plan.barH - plan.innerGap + .01f,
                ) {
                    "group ${group.width}x${group.height} row $row main band overlaps bar gap"
                }
                check(barTop >= rowTop - .01f && barTop + plan.barH <= rowTop + plan.rowBand + .01f) {
                    "group ${group.width}x${group.height} row $row progress bar escapes row"
                }
                inside("group row $row name", nameCenter, 0f, group.height)
                inside("group row $row main", mainCenter, 0f, group.height)
                inside("group row $row bar top", barTop, 0f, group.height)
                inside("group row $row bar bottom", barTop + plan.barH, 0f, group.height)
            }
            val lastBottom =
                plan.contentTop + plan.rows * plan.rowBand + (plan.rows - 1) * plan.rowGap
            check(lastBottom <= group.height + .01f) {
                "group ${group.width}x${group.height} rows exceed height: bottom=$lastBottom"
            }
            inside("group last bottom", lastBottom, 0f, group.height)
        }

        // Quota 250x110 multi-service and single-service stale targets at 1.7.
        val top = minOf(20f, 110f * .172f)
        val start = top * 1.75f
        val available = 110f - start - minOf(110f * .085f, 13f)
        val pad = minOf(18f, maxOf(10f, 250f * .05f))
        val room = 250f - 2f * pad
        val headerBand = 110f * .22f
        val headerH = fits("quota header", "AI 订阅", WidgetCards.quotaHeaderSize(110f, scale), headerBand)
        fits("quota header single", "Codex", WidgetCards.quotaHeaderSize(110f, scale), headerBand)
        check(top - headerBand / 2f >= -.01f) { "quota header band escapes top" }
        check(top + headerBand / 2f <= start - .5f) { "quota header band overlaps body" }

        val plan = WidgetCards.quotaCompactPlan(3, available, room, scale)
        val nameH = fits("quota name", "Codex", plan.fontSize, plan.rowBand)
        val nameLongH = fits("quota name long", "通义千问", plan.fontSize, plan.rowBand)
        val valueH = fits("quota value", "同步失败", plan.fontSize, plan.rowBand)
        check(plan.totalHeight <= available + .1f) {
            "quota multi plan total=${plan.totalHeight} exceeds available=$available"
        }
        check(plan.rows == 3 && plan.shown == 3) {
            "quota multi plan rows=${plan.rows} shown=${plan.shown} at 1.7"
        }
        val offset = start + ((available - plan.totalHeight) * .5f).coerceAtLeast(0f)
        for (i in 0 until plan.shown) {
            val y =
                offset + plan.rowBand * .5f +
                    (i / plan.columns) * (plan.rowBand + plan.rowGap)
            inside("quota row $i top", y - plan.rowBand * .5f, start, start + available)
            inside("quota row $i bottom", y + plan.rowBand * .5f, start, start + available)
            check(maxOf(nameH, nameLongH, valueH) <= plan.rowBand + .75f) {
                "quota row $i text height exceeds band"
            }
        }

        val info =
            WidgetCards.quotaDetailBands(
                available,
                scale,
                minOf(26f, available * .258f),
                minOf(15f, available * .162f),
            )
        val singleMainH = fits("quota single main", "已用 68%", info.mainSize, info.mainBand)
        val singleHintH = fits("quota single hint", "剩余 1 天", info.hintSize, info.hintBand)
        check(info.mainY - info.mainBand / 2f >= -.01f) { "quota single main band escapes top" }
        check(info.mainY + info.mainBand / 2f <= info.hintY - info.hintBand / 2f + .1f) {
            "quota single main band overlaps hint band"
        }
        check(info.mainY + singleMainH / 2f <= info.hintY - singleHintH / 2f - .5f) {
            "quota single main text overlaps hint text"
        }
        check(info.hintY + info.hintBand / 2f <= available + .01f) {
            "quota single hint band escapes available height"
        }
        inside("quota single main text", start + info.mainY - singleMainH / 2f, 0f, 110f)
        inside("quota single hint bottom", start + info.hintY + singleHintH / 2f, 0f, 110f)

        val expiredPlan = WidgetCards.quotaCompactPlan(1, available, room, scale)
        fits("quota expired name", "已过期服务", expiredPlan.fontSize, expiredPlan.rowBand)
        fits("quota expired value", "同步失败", expiredPlan.fontSize, expiredPlan.rowBand)
        check(expiredPlan.totalHeight <= available + .1f) {
            "quota expired plan escapes available height"
        }
        check(expiredPlan.rows == 1 && expiredPlan.shown == 1)
    }

    private data class PlateShot(val count: Int, val scale: Float, val notice: RefreshNotice?, val suffix: String)
    private data class ReadingShot(val w: Float, val h: Float, val scale: Float, val detail: Boolean)
private data class ArticleShot(
    val w: Float, val h: Float, val scale: Float, val titles: Boolean, val suffix: String,
    val variant: String = "normal",
)
    private data class GroupTarget(
        val width: Float,
        val height: Float,
        val title: String,
        val noticeActive: Boolean,
        val rows: Int,
    )
}
