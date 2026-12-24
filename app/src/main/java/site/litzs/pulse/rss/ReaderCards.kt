package site.litzs.pulse.rss

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.ui.minuteTime
import site.litzs.pulse.widget.sizedLayouts
import site.litzs.pulse.widget.WidgetListChanges

internal data class ReaderFace(
    val enabled: Boolean = false, val mode: ViewMode = ViewMode.Unread,
    val source: Long? = null, val kind: Kind? = null, val titles: Boolean = false,
    val folder: Long? = null, val limit: Int = 5,
) {
    val rowLimit: Int get() = if (limit >= 15) 15 else 5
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
    val rowTitleSizeSp: Float = bodySizeSp,
    val rowMetaSizeSp: Float = (bodySizeSp - 2.5f).coerceAtLeast(9f),
    val syncSizeSp: Float = 10f,
) {
    val showBody: Boolean get() = bodyMaxLines > 0
}

/** Count stays legible first; standard/large cards scroll rows, compact keeps count + title. */
internal fun readerCardPlan(
    widthDp: Int,
    heightDp: Int,
    fontScale: Float,
    hasMeta: Boolean = false,
): ReaderCardPlan {
    val scale = fontScale.coerceIn(1f, 2f)
    val compact = widthDp < 190 || heightDp < 86
    if (compact) {
        val count = if (scale >= 1.6f) 12.5f else 14f
        val title = if (scale >= 1.6f) 10.5f else 12.5f
        val titleLines = if (scale >= 1.6f) 1 else if (heightDp >= 96) 2 else 1
        return ReaderCardPlan(
            compact = true,
            titleSizeSp = count,
            bodySizeSp = title,
            titleMaxLines = 1,
            bodyMaxLines = titleLines,
            showMeta = heightDp >= 92 && scale < 1.5f,
            rowTitleSizeSp = title,
            rowMetaSizeSp = (title - 2f).coerceAtLeast(8.5f),
            syncSizeSp = (title - 1.5f).coerceAtLeast(8.5f),
        )
    }
    val count = if (widthDp >= 280 && heightDp >= 150) 19f else 17f
    val row = if (scale >= 1.45f) 15f else 14f
    val sync = if (scale >= 1.45f) 10.5f else 10f
    // Each row is one compact horizontal line: title keeps the primary width and
    // source/time shares the right side. Size from measured CJK line boxes plus
    // the 1dp top/bottom row padding, keeping a 2dp safety gap so static previews
    // never leave a half-clipped last row.
    val headerDp = 23f + (count + sync) * 1.46f * scale
    val firstRowDp = (row + 1f) * 1.46f * scale + 2f
    val otherRowDp = row * 1.46f * scale + 2f
    val usableDp = heightDp - headerDp - 2f
    var fitted = 0
    var used = 0f
    while (fitted < 5) {
        val next = if (fitted == 0) firstRowDp else otherRowDp
        if (used + next > usableDp) break
        used += next
        fitted++
    }
    val previewRows = fitted.coerceAtLeast(1)
    return ReaderCardPlan(
        compact = false,
        titleSizeSp = count,
        bodySizeSp = row,
        titleMaxLines = 1,
        bodyMaxLines = previewRows,
        showMeta = scale < 1.45f && widthDp >= 240,
        rowTitleSizeSp = row,
        rowMetaSizeSp = (row - 2.5f).coerceAtLeast(9f),
        syncSizeSp = sync,
    )
}

internal data class ReaderCardLine(
    val title: String,
    val source: String = "",
    val unread: Boolean? = null,
    val published: Long = 0L,
    val token: String = "",
    val id: String = "",
)

internal data class ReaderSample(
    val title: String,
    val scope: String,
    val sync: String,
    val message: String?,
    val lines: List<ReaderCardLine>,
    val syncedAt: Long,
    val enabled: Boolean,
    val configured: Boolean,
    val titles: Boolean,
)

internal data class ReaderScrollRow(
    val stableId: Long,
    val line: ReaderCardLine,
    val view: RemoteViews,
)

internal fun readerRowMeta(line: ReaderCardLine): String {
    val source = line.source.replace(Regex("\\s+"), " ").trim().take(24)
    val time = if (line.published > 0L) minuteTime(line.published) else "时间未知"
    return if (source.isBlank()) time else source + " · " + time
}

internal object ReaderCards {
    private const val READING = "site.litzs.pulse.RSS_INBOX"
    const val ARTICLE_TOKEN = "site.litzs.pulse.rss.ARTICLE_TOKEN"
    const val REFRESH_ACTION = "site.litzs.pulse.rss.REFRESH_ARTICLES"
    private val tokenPattern = Regex("[a-f0-9]{24}")
    private fun prefs(c: Context) = c.getSharedPreferences("rss-reader-glance", 0)
    private fun component(c: Context) = ComponentName(c, ReaderCardProvider::class.java)
    fun count(c: Context): Int = AppWidgetManager.getInstance(c).getAppWidgetIds(component(c)).size

    fun open(c: Context): PendingIntent = PendingIntent.getActivity(c, 7801,
        Intent(c, MainActivity::class.java).setAction(
            if (Part.READ_YOU.enabled(c)) Destination.READ_YOU.action else Destination.SETTINGS.action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun articleOpen(c: Context, token: String): PendingIntent = PendingIntent.getActivity(
        c,
        7900 + (token.hashCode() and 0x3fff),
        Intent(c, MainActivity::class.java)
            .setAction(if (Part.READ_YOU.enabled(c)) Destination.READ_YOU.action else Destination.SETTINGS.action)
            .setData(Uri.parse("litz://rss-widget/" + token))
            .putExtra(ARTICLE_TOKEN, token),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Collection rows cannot carry individual direct PendingIntents safely. The
     * ListView owns one mutable template, while each row fills only its local
     * opaque token/data; the activity still validates ownership and current state.
     */
    internal fun collectionOpenIntent(c: Context): Intent = Intent(c, MainActivity::class.java).setAction(
        if (Part.READ_YOU.enabled(c)) Destination.READ_YOU.action else Destination.SETTINGS.action,
    )

    private fun collectionOpen(c: Context): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getActivity(c, 7803, collectionOpenIntent(c), flags)
    }

    internal fun articleFillInIntent(token: String): Intent =
        if (tokenPattern.matches(token)) {
            Intent()
                .setData(Uri.parse("litz://rss-widget/" + token))
                .putExtra(ARTICLE_TOKEN, token)
        } else {
            Intent()
        }

    private fun refreshIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(
        c, 7810,
        Intent(c, ReaderCardProvider::class.java).setAction(REFRESH_ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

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

    fun consumeArticle(intent: Intent?): String? {
        if (intent == null || intent.action != Destination.READ_YOU.action) return null
        val token = intent.getStringExtra(ARTICLE_TOKEN) ?: return null
        intent.removeExtra(ARTICLE_TOKEN)
        return token.takeIf(tokenPattern::matches)
    }

    fun face(c: Context, account: String): ReaderFace {
        val p = prefs(c)
        return ReaderFace(p.getBoolean("enabled." + account, false),
            ViewMode.entries.find { it.name == p.getString("mode." + account, null) } ?: ViewMode.Unread,
            p.getLong("feed." + account, 0).takeIf { it > 0 }, Kind.parse(p.getString("kind." + account, null)),
            p.getBoolean("titles." + account, false), p.getLong("folder." + account, -1).takeIf { it >= 0 },
            p.getInt("limit." + account, 5).takeIf { it == 15 } ?: 5)
    }

    fun save(c: Context, session: ReaderSession, face: ReaderFace) = synchronized(RssRequests) {
        val who = session.account
        check(Part.READ_YOU.enabled(c) && who == ReaderSchedule.owner(c))
        prefs(c).edit().remove("account").putBoolean("enabled." + who, face.enabled)
            .putString("mode." + who, face.mode.name).putLong("feed." + who, face.source ?: 0)
            .putLong("folder." + who, face.folder ?: -1)
            .putString("kind." + who, face.kind?.code).putBoolean("titles." + who, face.titles)
            .putInt("limit." + who, face.rowLimit).apply()
        if (face.enabled) publish(c, who, session.shelf.value) else clear(c)
    }

    private fun clearStored(c: Context) {
        prefs(c).edit().remove("account").remove("count").remove("display").remove("display_v2")
            .remove("targets").remove("signature").remove("syncedAt").remove("scope").remove("title").apply()
    }

    fun clear(c: Context) {
        synchronized(RssRequests) {
            clearStored(c)
            redraw(c)
            WidgetListChanges.invalidate()
        }
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun publish(c: Context, who: String, shelf: ReaderShelf) {
        synchronized(RssRequests) {
            val p = prefs(c)
            if (!p.getBoolean("enabled." + who, false) || !Part.READ_YOU.enabled(c) ||
                who != ReaderSchedule.owner(c)) {
                if (!Part.READ_YOU.enabled(c) || p.getString("account", null) == who) {
                    clearStored(c)
                }
                return@synchronized
            }
            val choice = face(c, who)
            val items = choice.visible(shelf)
            val shown = if (choice.titles) items.take(choice.rowLimit) else emptyList()
            val scope = when {
                choice.source != null -> shelf.directory.feeds.find { it.id == choice.source }?.title?.take(28) ?: "单源"
                choice.folder != null -> shelf.directory.categories.find { it.id == choice.folder }?.title?.take(28) ?: "分类"
                choice.kind != null -> choice.kind.label
                else -> "所有订阅"
            }
            val modeTitle = when (choice.mode) {
                ViewMode.Unread -> "未读"; ViewMode.All -> "全部"; ViewMode.Stars -> "星标"; ViewMode.Marked -> "标记"
            }
            val title = modeTitle + " " + items.size
            val syncedAt = shelf.directory.fetchedAt.takeIf { it > 0L } ?: p.getLong("syncedAt", 0L)
            val sigRows = shown.joinToString("\u001f") {
                listOf(
                    it.entry.id, it.entry.title, it.source, it.entry.published,
                    it.entry.unread, it.entry.starred, it.section?.code, it.marker?.name,
                ).joinToString("\u001e")
            }
            // Freshness time is intentionally outside the content signature. A successful
            // sync with identical rows must keep its targets and list scroll position.
            val signature = digest(
                listOf(who, title, scope, choice.enabled, choice.titles, choice.mode,
                    choice.source, choice.folder, choice.kind, choice.rowLimit, sigRows).joinToString("\u001d"),
            )
            if (who == p.getString("account", null) && signature == p.getString("signature", null) &&
                p.contains("display_v2") && p.contains("targets")) {
                if (syncedAt != p.getLong("syncedAt", 0L)) {
                    p.edit().putLong("syncedAt", syncedAt).apply()
                    updateSync(c)
                }
                return@synchronized
            }
            val display = JSONArray()
            val details = JSONArray()
            val targets = JSONObject()
            for (row in shown) {
                val name = row.entry.title.replace(Regex("\\s+"), " ").take(80)
                val token = UUID.randomUUID().toString().replace("-", "").take(24)
                display.put(name)
                details.put(
                    JSONObject().put("title", name)
                        .put("source", row.source.replace(Regex("\\s+"), " ").trim().take(32))
                        .put("published", row.entry.published)
                        .put("unread", row.entry.unread)
                        .put("id", row.entry.id)
                        .put("token", token),
                )
                targets.put(token, JSONObject().put("account", who).put("id", row.entry.id))
            }
            p.edit().putString("account", who).putInt("count", items.size)
                .putString("display", display.toString())
                .putString("display_v2", details.toString())
                .putString("targets", targets.toString())
                .putString("title", title).putString("scope", scope)
                .putLong("syncedAt", syncedAt).putString("signature", signature).apply()
            redraw(c)
            WidgetListChanges.invalidate()
        }
    }

    /** Resolve a row's opaque local token against the current account, card and snapshot. */
    fun claimTarget(c: Context, token: String): String? = synchronized(RssRequests) {
        if (!tokenPattern.matches(token) || !Part.READ_YOU.enabled(c)) return@synchronized null
        val who = ReaderSchedule.owner(c) ?: return@synchronized null
        val p = prefs(c)
        if (p.getString("account", null) != who) return@synchronized null
        val choice = face(c, who)
        if (!choice.enabled || !choice.titles) return@synchronized null
        val details = runCatching { JSONArray(p.getString("display_v2", "[]")) }.getOrNull()
            ?: return@synchronized null
        var present = false
        for (i in 0 until details.length()) {
            if (details.optJSONObject(i)?.optString("token") == token) { present = true; break }
        }
        if (!present) return@synchronized null
        val targets = runCatching { JSONObject(p.getString("targets", "{}")) }.getOrNull()
            ?: return@synchronized null
        val target = targets.optJSONObject(token) ?: return@synchronized null
        if (target.optString("account") != who) return@synchronized null
        target.optString("id").takeIf { it.isNotBlank() }
    }

    private fun linesFrom(p: SharedPreferences, limit: Int, titles: Boolean): List<ReaderCardLine> {
        if (!titles) return emptyList()
        val detailed = p.getString("display_v2", "").orEmpty().let { raw ->
            raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        }
        if (detailed != null && detailed.length() > 0) {
            return List(minOf(detailed.length(), limit)) { i ->
                val row = detailed.optJSONObject(i)
                if (row == null) ReaderCardLine(detailed.optString(i))
                else ReaderCardLine(
                    row.optString("title"),
                    row.optString("source"),
                    if (row.has("unread")) row.optBoolean("unread") else null,
                    row.optLong("published", 0L),
                    row.optString("token"),
                    row.optString("id"),
                )
            }
        }
        val legacy = p.getString("display", "").orEmpty().let { raw ->
            raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        } ?: return emptyList()
        return List(minOf(legacy.length(), limit)) { ReaderCardLine(legacy.optString(it)) }
    }

    internal fun sample(c: Context): ReaderSample {
        if (!Part.READ_YOU.enabled(c)) {
            return ReaderSample("RSS 已停用", "", "", "资料已保留", emptyList(), 0L, false, false, false)
        }
        val p = prefs(c)
        val who = ReaderSchedule.owner(c)
        if (who == null || who != p.getString("account", null) || !face(c, who).enabled) {
            return ReaderSample(
                "最新文章", "", "", "在「设置 → 桌面小组件」选择展示内容",
                emptyList(), 0L, true, false, false,
            )
        }
        val choice = face(c, who)
        val count = p.getInt("count", 0)
        val title = p.getString("title", null) ?: (when (choice.mode) {
            ViewMode.Unread -> "未读"; ViewMode.All -> "全部"; ViewMode.Stars -> "星标"; ViewMode.Marked -> "标记"
        } + " " + count)
        val scope = p.getString("scope", "").orEmpty()
        val syncedAt = p.getLong("syncedAt", 0L)
        val plan = ReaderSchedule.plan(c, who)
        val syncMode = when {
            plan.automatic -> "自动"
            plan.onStart -> "打开时同步"
            else -> "仅手动"
        }
        val syncLabel = syncMode + " · " +
            (if (syncedAt > 0L) "上次同步 " + minuteTime(syncedAt) else "尚未同步")
        val lines = linesFrom(p, choice.rowLimit, choice.titles)
        val message = when {
            count == 0 -> "暂时没有匹配的文章"
            !choice.titles -> "打开最新文章"
            lines.isEmpty() -> "打开最新文章"
            else -> null
        }
        return ReaderSample(title, scope, syncLabel, message, lines, syncedAt, true, true, choice.titles)
    }

    fun content(c: Context, height: Int): Pair<String, String> {
        val status = sample(c)
        val max = ((height - 32) / 22).coerceIn(1, 5)
        return status.title to (status.message ?: status.lines.take(max).joinToString("\n") { it.title })
    }

    internal fun currentLines(c: Context): List<ReaderCardLine> = sample(c).lines

    internal fun scrollable(c: Context, width: Int, height: Int): Boolean {
        val status = sample(c)
        val plan = readerCardPlan(width, height, c.resources.configuration.fontScale, status.lines.any { it.unread != null })
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !plan.compact && status.lines.isNotEmpty()
    }

    /** Test hook for scrolling the same independent rows used by the API 31 collection. */
    internal fun scrollRowsForTest(c: Context, width: Int, height: Int): List<ReaderScrollRow>? {
        if (!scrollable(c, width, height)) return null
        val status = sample(c)
        val plan = readerCardPlan(width, height, c.resources.configuration.fontScale,
            status.lines.any { it.unread != null })
        return status.lines.mapIndexed { i, line ->
            val id = ((line.id.ifBlank { line.title }).hashCode().toLong() * 31L + i) and 0x7fffffffL
            ReaderScrollRow(id, line, rowView(c, line, i == 0, plan, collection = true))
        }
    }

    private fun rowView(
        c: Context,
        line: ReaderCardLine,
        first: Boolean,
        plan: ReaderCardPlan,
        collection: Boolean,
    ): RemoteViews =
        RemoteViews(c.packageName, R.layout.widget_rss_articles_row).apply {
            setTextViewText(R.id.inbox_row_title, line.title)
            setTextViewTextSize(R.id.inbox_row_title, TypedValue.COMPLEX_UNIT_SP,
                if (first) plan.rowTitleSizeSp + 1f else plan.rowTitleSizeSp)
            setTextColor(R.id.inbox_row_title, if (first) 0xFF8FE5D6.toInt() else 0xFFF2FAFD.toInt())
            val meta = readerRowMeta(line)
            setTextViewText(R.id.inbox_row_meta, meta)
            setTextViewTextSize(R.id.inbox_row_meta, TypedValue.COMPLEX_UNIT_SP, plan.rowMetaSizeSp)
            setViewVisibility(R.id.inbox_row_meta, if (plan.showMeta && meta.isNotBlank()) View.VISIBLE else View.GONE)
            if (collection) {
                setOnClickFillInIntent(R.id.inbox_row, articleFillInIntent(line.token))
            } else {
                setOnClickPendingIntent(
                    R.id.inbox_row,
                    if (tokenPattern.matches(line.token)) articleOpen(c, line.token) else open(c),
                )
            }
            setContentDescription(
                R.id.inbox_row,
                line.title + (if (meta.isNotBlank()) "，" + meta else "") + "，打开文章",
            )
        }

    private fun syncText(status: ReaderSample): String {
        val scope = if (status.titles && status.scope.isNotBlank()) status.scope + " · " else ""
        return scope + status.sync
    }

    /** Kept in a separate API-31 class so older runtimes never verify the collection API. */
    @RequiresApi(Build.VERSION_CODES.S)
    private object ScrollApi {
        fun attach(view: RemoteViews, rows: List<Pair<Long, RemoteViews>>, template: PendingIntent) {
            view.setPendingIntentTemplate(R.id.inbox_list, template)
            val builder = RemoteViews.RemoteCollectionItems.Builder()
                .setHasStableIds(true)
                .setViewTypeCount(1)
            rows.forEach { (id, item) -> builder.addItem(id, item) }
            view.setRemoteAdapter(R.id.inbox_list, builder.build())
        }
    }

    private fun build(c: Context, width: Int, height: Int, preview: Boolean): RemoteViews {
        val status = sample(c)
        val plan = readerCardPlan(width, height, c.resources.configuration.fontScale, status.lines.any { it.unread != null })
        val layout = if (plan.compact) R.layout.widget_rss_articles_compact else R.layout.widget_rss_articles
        return RemoteViews(c.packageName, layout).apply {
            setTextViewText(R.id.inbox_title, status.title.take(if (plan.compact) 42 else 80))
            setTextViewTextSize(R.id.inbox_title, TypedValue.COMPLEX_UNIT_SP, plan.titleSizeSp)
            setInt(R.id.inbox_title, "setMaxLines", 1)
            setOnClickPendingIntent(R.id.inbox_card, open(c))
            setOnClickPendingIntent(R.id.inbox_title, open(c))
            setContentDescription(R.id.inbox_title, status.title + "，打开最新文章")
            if (plan.compact) {
                val first = status.lines.firstOrNull()?.takeIf { status.message == null }
                val message = status.message
                val showTitle = first != null && plan.showBody
                val showMessage = message != null && plan.showBody &&
                    (status.enabled && status.configured || c.resources.configuration.fontScale < 1.6f)
                val body = if (showTitle) first!!.title else if (showMessage) message.orEmpty() else ""
                setTextViewTextSize(R.id.inbox_lines, TypedValue.COMPLEX_UNIT_SP, plan.bodySizeSp)
                setInt(R.id.inbox_lines, "setMaxLines", if (showTitle) plan.bodyMaxLines else 1)
                setTextViewText(R.id.inbox_lines, body)
                setViewVisibility(R.id.inbox_lines, if (body.isNotEmpty()) View.VISIBLE else View.GONE)
                if (showTitle && tokenPattern.matches(first!!.token)) {
                    setOnClickPendingIntent(R.id.inbox_lines, articleOpen(c, first.token))
                } else {
                    setOnClickPendingIntent(R.id.inbox_lines, open(c))
                }
                val meta = if (showTitle && plan.showMeta) readerRowMeta(first!!) else ""
                setTextViewTextSize(R.id.inbox_meta, TypedValue.COMPLEX_UNIT_SP, plan.rowMetaSizeSp)
                setTextViewText(R.id.inbox_meta, meta)
                setViewVisibility(R.id.inbox_meta, if (meta.isNotEmpty()) View.VISIBLE else View.GONE)
                setOnClickPendingIntent(R.id.inbox_meta, open(c))
                setContentDescription(R.id.inbox_card,
                    listOfNotNull(status.title, body.takeIf { it.isNotEmpty() }).joinToString("，") + "，点按打开")
                return@apply
            }
            setTextViewTextSize(R.id.inbox_sync, TypedValue.COMPLEX_UNIT_SP, plan.syncSizeSp)
            setTextViewText(R.id.inbox_sync, syncText(status))
            setOnClickPendingIntent(R.id.inbox_sync, open(c))
            if (status.enabled && status.configured) {
                setViewVisibility(R.id.inbox_refresh, View.VISIBLE)
                setTextViewText(R.id.inbox_refresh, "刷新")
                setContentDescription(R.id.inbox_refresh, "刷新文章")
                setOnClickPendingIntent(R.id.inbox_refresh, refreshIntent(c))
            } else {
                setViewVisibility(R.id.inbox_refresh, View.GONE)
            }
            val message = status.message
            if (message != null || status.lines.isEmpty()) {
                setViewVisibility(R.id.inbox_list, View.GONE)
                setViewVisibility(R.id.inbox_rows, View.GONE)
                setViewVisibility(R.id.inbox_message, View.VISIBLE)
                setTextViewTextSize(R.id.inbox_message, TypedValue.COMPLEX_UNIT_SP, plan.bodySizeSp)
                setTextViewText(R.id.inbox_message, message ?: "打开最新文章")
                setOnClickPendingIntent(R.id.inbox_message, open(c))
                setContentDescription(R.id.inbox_card, status.title + "，" + (message ?: "打开最新文章"))
                return@apply
            }
            setViewVisibility(R.id.inbox_message, View.GONE)
            val liveCollection = !preview && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val rows = status.lines.mapIndexed { i, line ->
                val id = ((line.id.ifBlank { line.title }).hashCode().toLong() * 31L + i) and 0x7fffffffL
                id to rowView(c, line, i == 0, plan, collection = liveCollection)
            }
            if (liveCollection) {
                setViewVisibility(R.id.inbox_rows, View.GONE)
                setViewVisibility(R.id.inbox_list, View.VISIBLE)
                ScrollApi.attach(this, rows, collectionOpen(c))
            } else {
                setViewVisibility(R.id.inbox_list, View.GONE)
                setViewVisibility(R.id.inbox_rows, View.VISIBLE)
                removeAllViews(R.id.inbox_rows)
                rows.take(if (preview) plan.bodyMaxLines else plan.bodyMaxLines).forEach { (_, row) ->
                    addView(R.id.inbox_rows, row)
                }
            }
            setContentDescription(
                R.id.inbox_card,
                status.title + "，" + status.lines.take(plan.bodyMaxLines).joinToString("，") {
                    it.title + "，" + readerRowMeta(it)
                } + "，点按打开最新文章",
            )
        }
    }

    internal fun preview(c: Context, width: Int, height: Int): RemoteViews = build(c, width, height, preview = true)

    private fun views(c: Context, width: Int, height: Int): RemoteViews = build(c, width, height, preview = false)

    fun pin(c: Context): Boolean {
        val manager = AppWidgetManager.getInstance(c)
        if (!Part.READ_YOU.enabled(c) || !manager.isRequestPinAppWidgetSupported) return false
        return manager.requestPinAppWidget(component(c),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview(c, 132, 72)) }, null)
    }

    fun redraw(c: Context) {
        synchronized(RssRequests) {
            if (!Part.READ_YOU.enabled(c)) clearStored(c)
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

    /**
     * Refresh only the visible sync/cadence header through a partial RemoteViews update.
     * The row collection, targets and scroll position are left untouched.
     */
    internal fun updateSync(c: Context) {
        synchronized(RssRequests) {
            if (!Part.READ_YOU.enabled(c)) return@synchronized
            val manager = AppWidgetManager.getInstance(c)
            val ids = manager.getAppWidgetIds(component(c))
            if (ids.isEmpty()) return@synchronized
            val status = sample(c)
            val label = syncText(status)
            val updates = ids.toList().mapNotNull { id ->
                runCatching {
                    id to sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, _ ->
                        val width = size.width.roundToInt().coerceAtLeast(1)
                        val height = size.height.roundToInt().coerceAtLeast(1)
                        val plan = readerCardPlan(width, height, c.resources.configuration.fontScale,
                            status.lines.any { it.unread != null })
                        val layout = if (plan.compact) R.layout.widget_rss_articles_compact
                        else R.layout.widget_rss_articles
                        RemoteViews(c.packageName, layout).apply {
                            if (!plan.compact) setTextViewText(R.id.inbox_sync, label)
                        }
                    }
                }.getOrNull()
            }
            for ((id, view) in updates) runCatching { manager.partiallyUpdateAppWidget(id, view) }
        }
    }

    internal fun allowWidgetRefresh(c: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(RssRequests) {
            val p = prefs(c)
            if (nowMs - p.getLong("refreshAt", 0L) < 3_000L) return@synchronized false
            p.edit().putLong("refreshAt", nowMs).apply()
            true
        }

    internal fun resetRefreshThrottle(c: Context) = synchronized(RssRequests) {
        prefs(c).edit().remove("refreshAt").apply()
    }

    internal fun syncedAt(c: Context): Long = synchronized(RssRequests) {
        prefs(c).getLong("syncedAt", 0L)
    }

    /** A failed/partial manual refresh must not rewrite the last successful sync time. */
    internal fun restoreSyncTime(c: Context, who: String, value: Long) = synchronized(RssRequests) {
        if (!Part.READ_YOU.enabled(c) || ReaderSchedule.owner(c) != who) return@synchronized
        val p = prefs(c)
        if (p.getString("account", null) != who) return@synchronized
        // Never lower a newer successful sync that landed while this refresh was running.
        if (p.getLong("syncedAt", 0L) < value) {
            p.edit().putLong("syncedAt", value).apply()
            updateSync(c)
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
    override fun onReceive(c: Context, intent: Intent) {
        if (intent.action == ReaderCards.REFRESH_ACTION) {
            val app = c.applicationContext
            if (!Part.READ_YOU.enabled(app) || !ReaderCards.allowWidgetRefresh(app)) return
            ReaderSchedule.requestWidgetRefresh(app)
            return
        }
        super.onReceive(c, intent)
    }
}
