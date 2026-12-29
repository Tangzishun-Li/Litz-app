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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
    val folder: Long? = null, val limit: Int = 5, val excerpts: Boolean = false,
) {
    val rowLimit: Int get() = if (limit >= 15) 15 else 5
    fun visible(shelf: ReaderShelf): List<Story> =
        if (enabled) InboxFilter(kind, mode, source, folder).select(shelf.rows) else emptyList()
}

internal data class ReaderCardPlan(
    val compact: Boolean,
    val titleSizeSp: Float,
    val bodySizeSp: Float,
    val metaSizeSp: Float,
    val titleMaxLines: Int,
    val bodyMaxLines: Int,
    val showMeta: Boolean,
    val visibleRows: Int,
    val showCount: Boolean,
    val shortTitleLength: Int,
    private val widthDp: Int,
    private val heightDp: Int,
    private val fontScale: Float,
) {
    /** Keep the same number of full rows but spend each row's space on its own content. */
    fun forLine(line: ReaderCardLine): ReaderCardPlan =
        readerCardPlan(widthDp, heightDp, fontScale,
            hasMeta = line.source.isNotBlank() || line.published > 0L,
            hasExcerpt = line.excerpt.isNotBlank(), fixedRows = visibleRows)

    // A short title can give all its unused lines to the excerpt. Reserve extra width for bold faces.
    fun excerptLines(title: String): Int =
        if (bodyMaxLines > 0 && title.length <= shortTitleLength)
            (bodyMaxLines + titleMaxLines - 1).coerceAtMost(8)
        else bodyMaxLines
}

/** Budget whole lines for each static article. The live list uses the same typography. */
internal fun readerCardPlan(
    widthDp: Int,
    heightDp: Int,
    fontScale: Float,
    hasMeta: Boolean = true,
    hasExcerpt: Boolean = true,
    fixedRows: Int? = null,
): ReaderCardPlan {
    val scale = fontScale.coerceIn(1f, 2f)
    val compact = widthDp < 190 || heightDp < 86
    val large = !compact && widthDp >= 350 && heightDp >= 160
    val title = when {
        compact -> 16f
        large -> 19f
        widthDp < 260 -> 17f
        else -> 18f
    }
    val body = when {
        compact -> 14f
        large -> 16f
        else -> 15f
    }
    val meta = if (compact) 12f else 13f
    // Leave room for CJK glyphs, outer insets, row padding and the two inter-line gaps.
    fun line(sp: Float) = kotlin.math.ceil(sp * scale * 1.4f).toInt()
    val minRow = if (hasExcerpt) 132 else 94
    val rows = if (compact) 1 else (fixedRows ?: ((heightDp - 8) / (minRow * scale)).toInt()).coerceIn(1, 5)
    val height = if (compact) heightDp - 14 else (heightDp - 8) / rows - 14
    val contentWidth = (widthDp - if (compact) 18 else 69).coerceAtLeast(0)
    var left = height - line(title)
    var titleLines = 1
    var bodyLines = if (hasExcerpt && left >= line(body)) 1 else 0
    left -= bodyLines * line(body)
    val showMeta = hasMeta && left >= line(meta) && (!compact || heightDp >= 96)
    if (showMeta) left -= line(meta)
    if (left >= line(title)) {
        titleLines++
        left -= line(title)
    }
    if (bodyLines == 1 && left >= line(body)) {
        bodyLines++
        left -= line(body)
    }
    if (left >= line(title)) {
        titleLines++
        left -= line(title)
    }
    if (hasExcerpt) bodyLines = (bodyLines + left.coerceAtLeast(0) / line(body)).coerceAtMost(8)
    else titleLines = (titleLines + left.coerceAtLeast(0) / line(title)).coerceAtMost(5)
    return ReaderCardPlan(
        compact, title, body, meta, titleLines, bodyLines, showMeta, rows,
        showCount = !compact && heightDp >= 104 && scale < 1.45f,
        shortTitleLength = (contentWidth / (title * scale * 1.15f)).toInt(),
        widthDp = widthDp, heightDp = heightDp, fontScale = scale,
    )
}

internal data class ReaderCardLine(
    val title: String,
    val source: String = "",
    val unread: Boolean? = null,
    val published: Long = 0L,
    val token: String = "",
    val id: String = "",
    val excerpt: String = "",
) {
    override fun toString() = "ReaderCardLine(private)"
}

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
    val source = line.source.replace(Regex("\\s+"), " ").trim()
    val time = if (line.published > 0L) minuteTime(line.published) else ""
    return listOf(source, time).filter { it.isNotBlank() }.joinToString(" · ")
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
            p.getInt("limit." + account, 5).takeIf { it == 15 } ?: 5,
            p.getBoolean("excerpts." + account, false))
    }

    fun save(c: Context, session: ReaderSession, face: ReaderFace) = synchronized(RssRequests) {
        val who = session.account
        check(Part.READ_YOU.enabled(c) && who == ReaderSchedule.owner(c))
        prefs(c).edit().remove("account").putBoolean("enabled." + who, face.enabled)
            .putString("mode." + who, face.mode.name).putLong("feed." + who, face.source ?: 0)
            .putLong("folder." + who, face.folder ?: -1)
            .putString("kind." + who, face.kind?.code).putBoolean("titles." + who, face.titles)
            .putBoolean("excerpts." + who, face.titles && face.excerpts)
            .putInt("limit." + who, face.rowLimit).apply()
        if (face.enabled) publish(c, who, session.shelf.value) else clear(c)
    }

    private val cardIo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pendingExcerpts: Job? = null

    private fun clearStored(c: Context) {
        pendingExcerpts?.cancel()
        pendingExcerpts = null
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

    /** Called under RssRequests. Never wait for the account DB while holding that lock. */
    private fun fillMissing(c: Context, who: String, signature: String, missing: List<Story>) {
        pendingExcerpts?.cancel()
        pendingExcerpts = null
        if (missing.isEmpty()) return
        val app = c.applicationContext
        val epoch = ReaderSchedule.epoch
        val ticket = RssRequests.reading.generation.value
        val p = prefs(app)
        fun current() = epoch == ReaderSchedule.epoch && RssRequests.reading.active(app, ticket) &&
            ReaderSchedule.owner(app) == who && p.getString("account", null) == who &&
            p.getString("signature", null) == signature &&
            face(app, who).let { it.enabled && it.titles && it.excerpts }
        pendingExcerpts = cardIo.launch {
            if (!synchronized(RssRequests) { current() }) return@launch
            val snippets = cachedReaderCardExcerpts(app, who, missing)
            synchronized(RssRequests) {
                ensureActive()
                if (!current()) return@synchronized
                val rows = runCatching { JSONArray(p.getString("display_v2", "[]")) }.getOrNull()
                    ?: return@synchronized
                var changed = false
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val id = row.optString("id")
                    if (missing.none { it.entry.id == id }) continue
                    val body = snippets[id].orEmpty()
                    if (row.optString("excerpt") == body) continue
                    if (body.isEmpty()) row.remove("excerpt") else row.put("excerpt", body)
                    changed = true
                }
                if (changed) {
                    // An excerpt-only update keeps every opaque click token and stable article ID.
                    p.edit().putString("display_v2", rows.toString()).apply()
                    redraw(app)
                    WidgetListChanges.invalidate()
                }
            }
        }
    }

    fun publish(c: Context, who: String, shelf: ReaderShelf, authoritativeSync: Boolean = false) {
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
                !choice.titles -> ""
                choice.source != null -> shelf.directory.feeds.find { it.id == choice.source }?.title?.take(28) ?: "单源"
                choice.folder != null -> shelf.directory.categories.find { it.id == choice.folder }?.title?.take(28) ?: "分类"
                choice.kind != null -> choice.kind.label
                else -> "所有订阅"
            }
            val modeTitle = when (choice.mode) {
                ViewMode.Unread -> "未读"; ViewMode.All -> "全部"; ViewMode.Stars -> "星标"; ViewMode.Marked -> "标记"
            }
            val title = modeTitle + " " + items.size
            val syncedAt = if (authoritativeSync) shelf.directory.fetchedAt.coerceAtLeast(0L)
                else shelf.directory.fetchedAt.takeIf { it > 0L } ?: p.getLong("syncedAt", 0L)
            val lines = shown.map { it.readerCardLine(choice.excerpts) }
            val missing = if (choice.excerpts) shown.filterIndexed { i, _ -> lines[i].excerpt.isBlank() }
                else emptyList()
            val sigRows = shown.zip(lines).joinToString("\u001f") { (story, line) ->
                listOf(
                    story.entry.id, story.entry.title, story.source, story.entry.published,
                    story.entry.unread, story.entry.starred, story.section?.code, story.marker?.name, line.excerpt,
                    if (choice.excerpts) story.entry.link else "",
                ).joinToString("\u001e")
            }
            // Freshness time is intentionally outside the content signature. A successful
            // sync with identical rows must keep its targets and list scroll position.
            val signature = digest(
                listOf(who, title, scope, choice.enabled, choice.titles, choice.mode,
                    choice.source, choice.folder, choice.kind, choice.rowLimit, choice.excerpts, sigRows).joinToString("\u001d"),
            )
            if (who == p.getString("account", null) && signature == p.getString("signature", null) &&
                p.contains("display_v2") && p.contains("targets")) {
                if (syncedAt != p.getLong("syncedAt", 0L)) {
                    p.edit().putLong("syncedAt", syncedAt).apply()
                    updateSync(c)
                }
                fillMissing(c, who, signature, missing)
                return@synchronized
            }
            val display = JSONArray()
            val details = JSONArray()
            val targets = JSONObject()
            for (line in lines) {
                val token = UUID.randomUUID().toString().replace("-", "").take(24)
                display.put(line.title)
                details.put(
                    JSONObject().put("title", line.title)
                        .put("source", line.source)
                        .put("published", line.published)
                        .put("unread", line.unread)
                        .put("id", line.id)
                        .put("token", token)
                        .apply { if (line.excerpt.isNotBlank()) put("excerpt", line.excerpt) },
                )
                targets.put(token, JSONObject().put("account", who).put("id", line.id))
            }
            p.edit().putString("account", who).putInt("count", items.size)
                .putString("display", display.toString())
                .putString("display_v2", details.toString())
                .putString("targets", targets.toString())
                .putString("title", title).putString("scope", scope)
                .putLong("syncedAt", syncedAt).putString("signature", signature).apply()
            fillMissing(c, who, signature, missing)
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

    private fun linesFrom(p: SharedPreferences, choice: ReaderFace): List<ReaderCardLine> {
        if (!choice.titles) return emptyList()
        val limit = choice.rowLimit
        val detailed = p.getString("display_v2", "").orEmpty().let { raw ->
            raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        }
        if (detailed != null && detailed.length() > 0) {
            return List(minOf(detailed.length(), limit)) { i ->
                val row = detailed.optJSONObject(i)
                if (row == null) ReaderCardLine(detailed.optString(i))
                else ReaderCardLine(
                    BriefSource.articleLabel(row.optString("source"), row.optString("title")),
                    BriefSource.displayTitle(row.optString("source")),
                    if (row.has("unread")) row.optBoolean("unread") else null,
                    row.optLong("published", 0L),
                    row.optString("token"),
                    row.optString("id"),
                    if (choice.excerpts) row.optString("excerpt") else "",
                )
            }
        }
        val legacy = p.getString("display", "").orEmpty().let { raw ->
            raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        } ?: return emptyList()
        return List(minOf(legacy.length(), limit)) { ReaderCardLine(legacy.optString(it)) }
    }

    internal fun sample(c: Context): ReaderSample = synchronized(RssRequests) { snapshot(c) }

    private fun snapshot(c: Context): ReaderSample {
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
        val rawScope = if (choice.titles) p.getString("scope", "").orEmpty() else ""
        val scope = if (choice.source == null) rawScope else BriefSource.displayTitle(rawScope)
        val syncedAt = p.getLong("syncedAt", 0L)
        val plan = ReaderSchedule.plan(c, who)
        val syncMode = when {
            plan.automatic -> "自动"
            plan.onStart -> "打开时同步"
            else -> "仅手动"
        }
        val syncLabel = syncMode + " · " +
            (if (syncedAt > 0L) "上次同步 " + minuteTime(syncedAt) else "尚未同步")
        val lines = linesFrom(p, choice)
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

    private fun ReaderSample.plan(c: Context, width: Int, height: Int) =
        readerCardPlan(width, height, c.resources.configuration.fontScale,
            hasMeta = lines.any { it.source.isNotBlank() || it.published > 0L },
            hasExcerpt = lines.any { it.excerpt.isNotBlank() })

    internal fun scrollable(c: Context, width: Int, height: Int): Boolean {
        val status = sample(c)
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && status.lines.isNotEmpty() &&
            !status.plan(c, width, height).compact
    }

    /** Test hook for scrolling the same independent rows used by the API 31 collection. */
    internal fun scrollRowsForTest(c: Context, width: Int, height: Int): List<ReaderScrollRow>? {
        val status = sample(c)
        val plan = status.plan(c, width, height)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || plan.compact || status.lines.isEmpty()) return null
        return status.lines.mapIndexed { i, line ->
            ReaderScrollRow(line.stableId(i), line, rowView(c, line, plan, collection = true))
        }
    }

    private fun ReaderCardLine.stableId(index: Int): Long =
        ((id.ifBlank { title }).hashCode().toLong() * 31L + index) and 0x7fffffffL

    private fun RemoteViews.textBlock(id: Int, text: String, sizeSp: Float, lines: Int) {
        setTextViewText(id, text)
        setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setInt(id, "setMaxLines", lines.coerceAtLeast(1))
        setViewVisibility(id, if (text.isNotBlank() && lines > 0) View.VISIBLE else View.GONE)
    }

    private fun RemoteViews.article(line: ReaderCardLine, card: ReaderCardPlan) {
        val plan = card.forLine(line)
        val meta = readerRowMeta(line)
        val titleId = if (plan.compact) R.id.inbox_title else R.id.inbox_row_title
        val bodyId = if (plan.compact) R.id.inbox_lines else R.id.inbox_row_excerpt
        val sourceId = if (plan.compact) R.id.inbox_meta else R.id.inbox_row_meta
        textBlock(titleId, line.title, plan.titleSizeSp, plan.titleMaxLines)
        textBlock(bodyId, line.excerpt, plan.bodySizeSp, plan.excerptLines(line.title))
        textBlock(sourceId, meta, plan.metaSizeSp, if (plan.showMeta) 1 else 0)
        val label = listOf(line.title, line.excerpt, meta, "打开文章").filter { it.isNotBlank() }.joinToString("，")
        setContentDescription(if (plan.compact) R.id.inbox_card else R.id.inbox_row, label)
    }

    private fun ReaderCardLine.openArticle(c: Context) =
        if (tokenPattern.matches(token)) articleOpen(c, token) else open(c)

    private fun rowView(
        c: Context,
        line: ReaderCardLine,
        plan: ReaderCardPlan,
        collection: Boolean,
    ): RemoteViews =
        RemoteViews(c.packageName, R.layout.widget_rss_articles_row).apply {
            article(line, plan)
            if (collection) setOnClickFillInIntent(R.id.inbox_row, articleFillInIntent(line.token))
            else setOnClickPendingIntent(R.id.inbox_row, line.openArticle(c))
        }

    private fun layout(plan: ReaderCardPlan, status: ReaderSample): Int = when {
        plan.compact -> R.layout.widget_rss_articles_compact
        status.lines.isEmpty() -> R.layout.widget_rss_articles
        else -> R.layout.widget_rss_articles_list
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
        val plan = status.plan(c, width, height)
        val first = status.lines.firstOrNull()
        return RemoteViews(c.packageName, layout(plan, status)).apply {
            setOnClickPendingIntent(R.id.inbox_card, if (plan.compact && first != null) first.openArticle(c) else open(c))
            if (!plan.compact) {
                val refresh = status.enabled && status.configured
                setViewVisibility(R.id.inbox_refresh, if (refresh) View.VISIBLE else View.GONE)
                if (refresh) {
                    setContentDescription(R.id.inbox_refresh, "刷新文章，" + status.sync)
                    setOnClickPendingIntent(R.id.inbox_refresh, refreshIntent(c))
                }
            }
            if (first == null) {
                // A separate empty layout drops old list children, including cached private text.
                textBlock(R.id.inbox_title, status.title, plan.titleSizeSp, 1)
                val message = status.message.orEmpty()
                if (plan.compact) {
                    textBlock(R.id.inbox_lines, message, plan.bodySizeSp, if (plan.titleMaxLines > 1) 1 else 0)
                    textBlock(R.id.inbox_meta, "", plan.metaSizeSp, 0)
                } else {
                    textBlock(R.id.inbox_message, message, plan.bodySizeSp, plan.titleMaxLines - 1)
                }
                setContentDescription(R.id.inbox_card, status.title + "，" + message)
                return@apply
            }
            if (plan.compact) {
                article(first, plan)
                return@apply
            }
            // The small control column leaves the full height for each article.
            val count = status.title.substringAfterLast(' ')
            val label = status.title.substringBeforeLast(' ') + "\n" + if (count.length > 3) "999+" else count
            textBlock(R.id.inbox_title, label, 13f, if (plan.showCount) 2 else 0)
            setOnClickPendingIntent(R.id.inbox_title, open(c))
            setContentDescription(R.id.inbox_title, status.title + "，打开最新文章")
            val liveCollection = !preview && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            setViewVisibility(R.id.inbox_rows, if (liveCollection) View.GONE else View.VISIBLE)
            setViewVisibility(R.id.inbox_list, if (liveCollection) View.VISIBLE else View.GONE)
            removeAllViews(R.id.inbox_rows)
            if (liveCollection) {
                val rows = status.lines.mapIndexed { index, line ->
                    line.stableId(index) to rowView(c, line, plan, collection = true)
                }
                ScrollApi.attach(this, rows, collectionOpen(c))
            } else {
                status.lines.take(plan.visibleRows).forEach { line ->
                    addView(R.id.inbox_rows, rowView(c, line, plan, collection = false))
                }
            }
        }
    }

    internal fun preview(c: Context, width: Int, height: Int): RemoteViews = build(c, width, height, preview = true)

    private fun views(c: Context, width: Int, height: Int): RemoteViews = build(c, width, height, preview = false)

    fun pin(c: Context): Boolean {
        val manager = AppWidgetManager.getInstance(c)
        if (!Part.READ_YOU.enabled(c) || !manager.isRequestPinAppWidgetSupported) return false
        return manager.requestPinAppWidget(component(c),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, preview(c, 320, 140)) }, null)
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
     * Refresh the accessible sync time without rebuilding the list.
     * The row collection, targets and scroll position are left untouched.
     */
    internal fun updateSync(c: Context) {
        synchronized(RssRequests) {
            if (!Part.READ_YOU.enabled(c)) return@synchronized
            val manager = AppWidgetManager.getInstance(c)
            val ids = manager.getAppWidgetIds(component(c))
            if (ids.isEmpty()) return@synchronized
            val status = sample(c)
            if (!status.configured) return@synchronized
            val updates = ids.toList().mapNotNull { id ->
                runCatching {
                    id to sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, _ ->
                        val width = size.width.roundToInt().coerceAtLeast(1)
                        val height = size.height.roundToInt().coerceAtLeast(1)
                        val plan = status.plan(c, width, height)
                        RemoteViews(c.packageName, layout(plan, status)).apply {
                            if (!plan.compact) setContentDescription(R.id.inbox_refresh, "刷新文章，" + status.sync)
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
