package site.litzs.pulse

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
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
                "合成标题一：潮水与灯塔",
                "合成标题二：海岸线清晨",
                "合成标题三：旧码头散步",
                "合成标题四：山脊上等风",
                "合成标题五：返程的慢车",
            )
        val articleSources = listOf("河岸观察", "湿地画报", "河岸观察", "山野笔记", "城市来信")
        val articleUnread = listOf(true, true, false, true, false)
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
            fun writeArticlePrefs(titles: Boolean) {
                val display = JSONArray()
                val details = JSONArray()
                if (titles) articleTitles.indices.forEach { i ->
                    display.put(articleTitles[i])
                    details.put(
                        JSONObject()
                            .put("title", articleTitles[i])
                            .put("source", articleSources[i])
                            .put("unread", articleUnread[i]),
                    )
                }
                glance.edit().clear()
                    .putBoolean("enabled.$who", true)
                    .putString("mode.$who", "Unread")
                    .putLong("feed.$who", 0L)
                    .putLong("folder.$who", -1L)
                    .putBoolean("titles.$who", titles)
                    .putString("account", who)
                    .putInt("count", articleTitles.size)
                    .putString("display", display.toString())
                    .putString("display_v2", details.toString())
                    .apply()
            }
            val articleShots =
                listOf(
                    ArticleShot(132f, 72f, 1f, true, "132x72-fs1.0-titles"),
                    ArticleShot(132f, 72f, 1.7f, true, "132x72-fs1.7-titles"),
                    ArticleShot(250f, 110f, 1f, true, "250x110-fs1.0-titles"),
                    ArticleShot(320f, 140f, 1f, true, "320x140-fs1.0-titles"),
                    ArticleShot(320f, 140f, 1.7f, true, "320x140-fs1.7-titles"),
                    ArticleShot(365f, 180f, 1f, true, "365x180-fs1.0-titles"),
                    ArticleShot(320f, 140f, 1f, false, "320x140-fs1.0-privacy-off"),
                    ArticleShot(320f, 140f, 1.7f, false, "320x140-fs1.7-privacy-off"),
                )
            for (shot in articleShots) {
                writeArticlePrefs(shot.titles)
                remote(
                    "widget-card-article-${shot.suffix}", shot.scale, shot.w, shot.h,
                    "latest article; titles=${shot.titles}; privacy=${shot.titles}",
                    validate = { root ->
                        if (!shot.titles) {
                            val lines = root.findViewById<TextView>(R.id.inbox_lines)
                            check(lines.text.toString() == "打开最新文章") { "privacy leak in article gallery" }
                            check(root.findViewById<View>(R.id.inbox_meta).visibility == View.GONE)
                        }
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
        val opsFull =
            "巡检正常  ·  原因 磁盘空间  ·  服务器 4 / 4 正常  ·  NAS 容量 剩余 42%  ·  " +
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
                    else opsWidgetDetailText(opsFull, kind)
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
            RefreshPhase.IDLE, false, "巡检正常", true, "standard capacity/backup detail")
        opsShot("widget-card-ops-320x140-fs1.0-capacity-backup", 1f, 320f, 140f,
            RefreshPhase.IDLE, false, "巡检正常", true, "large capacity/backup detail")
        opsShot("widget-card-ops-320x180-fs1.7-capacity-backup", 1.7f, 320f, 180f,
            RefreshPhase.IDLE, false, "巡检正常", true, "capacity/backup; 1.7 font")
        opsShot("widget-card-ops-180x90-fs1.7-compact-failed", 1.7f, 180f, 90f,
            RefreshPhase.FAILED, false, "巡检正常 · 上次旧值", false, "1.7 font compact failed")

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

    private data class PlateShot(val count: Int, val scale: Float, val notice: RefreshNotice?, val suffix: String)
    private data class ReadingShot(val w: Float, val h: Float, val scale: Float, val detail: Boolean)
    private data class ArticleShot(val w: Float, val h: Float, val scale: Float, val titles: Boolean, val suffix: String)
}
