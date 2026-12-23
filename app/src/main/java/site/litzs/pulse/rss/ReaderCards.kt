package site.litzs.pulse.rss

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.widget.sizedLayouts
import site.litzs.pulse.widget.WidgetListChanges

internal data class ReaderFace(
    val enabled: Boolean = false, val mode: ViewMode = ViewMode.Unread,
    val source: Long? = null, val kind: Kind? = null, val titles: Boolean = false, val folder: Long? = null,
) {
    fun visible(shelf: ReaderShelf): List<Story> =
        if (enabled) InboxFilter(kind, mode, source, folder).select(shelf.rows) else emptyList()
}

internal data class ReaderCardPlan(
    val compact: Boolean,
    val titleSizeSp: Float,
    val bodySizeSp: Float,
    val titleMaxLines: Int,
    val bodyMaxLines: Int,
    val showMeta: Boolean,
) {
    val showBody: Boolean get() = bodyMaxLines > 0
}

/** Keep the count/label visible first; only spend remaining compact height on lines. */
internal fun readerCardPlan(
    widthDp: Int,
    heightDp: Int,
    fontScale: Float,
    hasMeta: Boolean = false,
): ReaderCardPlan {
    val scale = fontScale.coerceIn(1f, 2f)
    val compact = widthDp < 190 || heightDp < 86
    val titleSize = if (compact) 13f else 15f
    val bodySize = if (compact) 12f else 14f
    val rawLines =
        if (compact) {
            val available = heightDp - 16f - 17f * scale - 4f
            if (available < 18f * scale) 0
            else (available / (18f * scale)).toInt().coerceIn(1, 5)
        } else {
            ((heightDp - 45f) / (22f * scale)).toInt().coerceIn(0, 5)
        }
    val showMeta = hasMeta && rawLines >= 2 && widthDp >= 254 && heightDp >= 104
    val bodyLines = if (showMeta) (rawLines - 1).coerceAtLeast(1) else rawLines
    return ReaderCardPlan(compact, titleSize, bodySize, 1, bodyLines, showMeta)
}

internal data class ReaderCardLine(
    val title: String,
    val source: String = "",
    val unread: Boolean? = null,
)

private data class ReaderCardText(val title: String, val lines: List<ReaderCardLine>)

internal fun readerMetaText(lines: List<ReaderCardLine>): String {
    val known = lines.filter { it.unread != null }
    if (known.isEmpty()) return ""
    val sources = known.map { it.source.trim() }.filter { it.isNotBlank() }.distinct().take(3)
    val unread = known.count { it.unread == true }
    return buildList {
        if (sources.isNotEmpty()) add("来源 " + sources.joinToString("、") { it.take(12) })
        add("未读 $unread / ${known.size}")
    }.joinToString(" · ")
}

internal object ReaderCards {
    private const val READING = "site.litzs.pulse.RSS_INBOX"
    private fun prefs(c: Context) = c.getSharedPreferences("rss-reader-glance", 0)
    private fun component(c: Context) = ComponentName(c, ReaderCardProvider::class.java)
    fun count(c: Context): Int = AppWidgetManager.getInstance(c).getAppWidgetIds(component(c)).size

    fun open(c: Context): PendingIntent = PendingIntent.getActivity(c, 7801,
        Intent(c, MainActivity::class.java).setAction(
            if (Part.READ_YOU.enabled(c)) Destination.READ_YOU.action else Destination.SETTINGS.action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Opaque one-shot daily-brief claim; the Intent carries only a random local token. */
    fun briefOpen(c: Context, token: String, priority: ReaderPriority): PendingIntent = PendingIntent.getActivity(c, 7802 + priority.ordinal,
        BriefNotices.noticeIntent(c, token),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    // PendingIntents created before the split used the maintenance action with a private extra.
    fun consume(intent: Intent?): Boolean {
        if (intent == null || intent.action != Destination.RSS.action || !intent.getBooleanExtra(READING, false)) return false
        intent.removeExtra(READING)
        return true
    }

    fun face(c: Context, account: String): ReaderFace {
        val p = prefs(c)
        return ReaderFace(p.getBoolean("enabled." + account, false),
            ViewMode.entries.find { it.name == p.getString("mode." + account, null) } ?: ViewMode.Unread,
            p.getLong("feed." + account, 0).takeIf { it > 0 }, Kind.parse(p.getString("kind." + account, null)),
            p.getBoolean("titles." + account, false), p.getLong("folder." + account, -1).takeIf { it >= 0 })
    }

    fun save(c: Context, session: ReaderSession, face: ReaderFace) = synchronized(RssRequests) {
        val who = session.account
        check(Part.READ_YOU.enabled(c) && who == ReaderSchedule.owner(c))
        prefs(c).edit().remove("account").putBoolean("enabled." + who, face.enabled)
            .putString("mode." + who, face.mode.name).putLong("feed." + who, face.source ?: 0)
            .putLong("folder." + who, face.folder ?: -1)
            .putString("kind." + who, face.kind?.code).putBoolean("titles." + who, face.titles).apply()
        if (face.enabled) publish(c, who, session.shelf.value) else clear(c)
    }

    fun clear(c: Context) {
        prefs(c).edit().remove("account").remove("count").remove("display").remove("display_v2").apply()
        redraw(c)
        WidgetListChanges.invalidate()
    }

    fun publish(c: Context, who: String, shelf: ReaderShelf) {
        val p = prefs(c)
        if (!p.getBoolean("enabled." + who, false) || !Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return
        val choice = face(c, who)
        val items = choice.visible(shelf)
        val lines = JSONArray()
        val details = JSONArray()
        if (choice.titles) for (row in items.take(5)) {
            val title = row.entry.title.replace(Regex("\\s+"), " ").take(80)
            lines.put(title)
            details.put(
                JSONObject()
                    .put("title", title)
                    .put("source", row.source.replace(Regex("\\s+"), " ").trim().take(32))
                    .put("unread", row.entry.unread),
            )
        }
        if (who == p.getString("account", null) && items.size == p.getInt("count", -1) &&
            lines.toString() == p.getString("display", null) &&
            details.toString() == p.getString("display_v2", null)) return
        p.edit().putString("account", who).putInt("count", items.size)
            .putString("display", lines.toString())
            .putString("display_v2", details.toString()).apply()
        redraw(c)
        WidgetListChanges.invalidate()
    }

    private fun text(c: Context): ReaderCardText {
        if (!Part.READ_YOU.enabled(c))
            return ReaderCardText("RSS 已停用", listOf(ReaderCardLine("资料已保留")))
        val p = prefs(c)
        val who = ReaderSchedule.owner(c)
        if (who == null || who != p.getString("account", null) || !face(c, who).enabled)
            return ReaderCardText("最新文章", listOf(ReaderCardLine("在「设置 → 桌面小组件」选择展示内容")))
        val choice = face(c, who)
        val count = p.getInt("count", 0)
        val title = listOfNotNull(choice.kind?.label, if (choice.source != null) "单源" else null,
            if (choice.folder != null) "分类" else null, choice.mode.label)
            .joinToString(" · ") + "   " + count
        val legacy = runCatching { JSONArray(p.getString("display", "[]") ?: "[]") }.getOrNull() ?: JSONArray()
        val detailed = p.getString("display_v2", null)?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()
        }
        val body = when {
            count == 0 -> listOf(ReaderCardLine("暂时没有匹配的文章"))
            !choice.titles -> listOf(ReaderCardLine("打开最新文章"))
            detailed != null && detailed.length() > 0 -> {
                val rows = detailed
                List(minOf(rows.length(), 5)) { i ->
                    val row = rows.optJSONObject(i)
                    if (row == null) ReaderCardLine(rows.optString(i))
                    else ReaderCardLine(
                        row.optString("title"),
                        row.optString("source"),
                        if (row.has("unread")) row.optBoolean("unread") else null,
                    )
                }
            }
            legacy.length() > 0 -> List(minOf(legacy.length(), 5)) { ReaderCardLine(legacy.getString(it)) }
            else -> listOf(ReaderCardLine("打开最新文章"))
        }
        return ReaderCardText(title, body)
    }

    fun content(c: Context, height: Int): Pair<String, String> {
        val status = text(c)
        val max = ((height - 45) / 22).coerceIn(1, 5)
        return status.title to status.lines.take(max).joinToString("\n") { it.title }
    }

    private fun views(c: Context, width: Int, height: Int): RemoteViews {
        val scale = c.resources.configuration.fontScale
        val status = text(c)
        val hasMeta = status.lines.any { it.unread != null }
        val plan = readerCardPlan(width, height, scale, hasMeta)
        val shown = status.lines.take(plan.bodyMaxLines)
        val body = shown.joinToString("\n") { it.title }
        val meta = if (plan.showMeta) readerMetaText(shown) else ""
        val showBody = plan.showBody && body.isNotEmpty()
        val layout = if (plan.compact) R.layout.widget_rss_articles_compact else R.layout.widget_rss_articles
        return RemoteViews(c.packageName, layout).apply {
            setTextViewText(R.id.inbox_title, status.title.take(if (plan.compact) 42 else 80))
            setTextViewTextSize(R.id.inbox_title, TypedValue.COMPLEX_UNIT_SP, plan.titleSizeSp)
            setInt(R.id.inbox_title, "setMaxLines", plan.titleMaxLines)
            setTextViewTextSize(R.id.inbox_lines, TypedValue.COMPLEX_UNIT_SP, plan.bodySizeSp)
            setTextViewText(R.id.inbox_lines, if (showBody) body else "")
            setInt(R.id.inbox_lines, "setMaxLines", if (showBody) minOf(plan.bodyMaxLines, status.lines.size) else 1)
            setViewVisibility(R.id.inbox_lines, if (showBody) View.VISIBLE else View.GONE)
            setTextViewTextSize(R.id.inbox_meta, TypedValue.COMPLEX_UNIT_SP, (plan.bodySizeSp - 2f).coerceAtLeast(9f))
            setTextViewText(R.id.inbox_meta, meta)
            setViewVisibility(R.id.inbox_meta, if (meta.isNotEmpty()) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.inbox_card, open(c))
            setContentDescription(
                R.id.inbox_card,
                if (showBody) status.title + "，" + body.replace('\n', '，') +
                    if (meta.isNotEmpty()) "，" + meta else ""
                else status.title + "，点按打开",
            )
        }
    }

    internal fun preview(c: Context, width: Int, height: Int): RemoteViews = views(c, width, height)

    fun pin(c: Context): Boolean {
        val manager = AppWidgetManager.getInstance(c)
        if (!Part.READ_YOU.enabled(c) || !manager.isRequestPinAppWidgetSupported) return false
        return manager.requestPinAppWidget(component(c),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview(c, 132, 72)) }, null)
    }

    fun redraw(c: Context) {
        val manager = AppWidgetManager.getInstance(c)
        for (id in manager.getAppWidgetIds(component(c))) {
            val view =
                runCatching {
                    sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, _ ->
                        views(c, size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1))
                    }
                }.getOrNull() ?: views(c, 132, 72)
            runCatching { manager.updateAppWidget(id, view) }
        }
    }
}

class ReaderCardProvider : AppWidgetProvider() {
    override fun onUpdate(c: Context, manager: AppWidgetManager, ids: IntArray) {
        ReaderCards.redraw(c)
        WidgetListChanges.invalidate()
    }
    override fun onDeleted(c: Context, ids: IntArray) = WidgetListChanges.invalidate()
    override fun onAppWidgetOptionsChanged(c: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        ReaderCards.redraw(c)
}
