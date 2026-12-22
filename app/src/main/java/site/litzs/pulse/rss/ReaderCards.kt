package site.litzs.pulse.rss

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import org.json.JSONArray
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.widget.WidgetListChanges

internal data class ReaderFace(
    val enabled: Boolean = false, val mode: ViewMode = ViewMode.Unread,
    val source: Long? = null, val kind: Kind? = null, val titles: Boolean = false, val folder: Long? = null,
) {
    fun visible(shelf: ReaderShelf): List<Story> =
        if (enabled) InboxFilter(kind, mode, source, folder).select(shelf.rows) else emptyList()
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
        prefs(c).edit().remove("account").remove("count").remove("display").apply()
        redraw(c)
        WidgetListChanges.invalidate()
    }

    fun publish(c: Context, who: String, shelf: ReaderShelf) {
        val p = prefs(c)
        if (!p.getBoolean("enabled." + who, false) || !Part.READ_YOU.enabled(c) || who != ReaderSchedule.owner(c)) return
        val choice = face(c, who)
        val items = choice.visible(shelf)
        val lines = JSONArray()
        if (choice.titles) for (row in items.take(5)) {
            lines.put(row.entry.title.replace(Regex("\\s+"), " ").take(80))
        }
        if (who == p.getString("account", null) && items.size == p.getInt("count", -1) &&
            lines.toString() == p.getString("display", null)) return
        p.edit().putString("account", who).putInt("count", items.size).putString("display", lines.toString()).apply()
        redraw(c)
        WidgetListChanges.invalidate()
    }

    fun content(c: Context, height: Int): Pair<String, String> {
        if (!Part.READ_YOU.enabled(c)) return "RSS 已停用" to "资料已保留"
        val p = prefs(c)
        val who = ReaderSchedule.owner(c)
        if (who == null || who != p.getString("account", null) || !face(c, who).enabled)
            return "最新文章" to "在「设置 → 桌面小组件」选择展示内容"
        val choice = face(c, who)
        val count = p.getInt("count", 0)
        val title = listOfNotNull(choice.kind?.label, if (choice.source != null) "单源" else null,
            if (choice.folder != null) "分类" else null, choice.mode.label)
            .joinToString(" · ") + "   " + count
        val lines = JSONArray(p.getString("display", "[]") ?: "[]")
        val text = when {
            count == 0 -> "暂时没有匹配的文章"
            !choice.titles || lines.length() == 0 -> "打开最新文章"
            else -> List(minOf(lines.length(), ((height - 45) / 22).coerceIn(1, 5))) { lines.getString(it) }.joinToString("\n")
        }
        return title to text
    }

    private fun views(c: Context, height: Int): RemoteViews {
        val (title, text) = content(c, height)
        return RemoteViews(c.packageName, R.layout.widget_rss_articles).apply {
            setTextViewText(R.id.inbox_title, title)
            setTextViewText(R.id.inbox_lines, text)
            setInt(R.id.inbox_lines, "setMaxLines", ((height - 45) / 22).coerceIn(1, 5))
            setOnClickPendingIntent(R.id.inbox_card, open(c))
        }
    }

    fun pin(c: Context): Boolean {
        val manager = AppWidgetManager.getInstance(c)
        if (!Part.READ_YOU.enabled(c) || !manager.isRequestPinAppWidgetSupported) return false
        return manager.requestPinAppWidget(component(c),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, views(c, 130)) }, null)
    }

    fun redraw(c: Context) {
        val manager = AppWidgetManager.getInstance(c)
        for (id in manager.getAppWidgetIds(component(c))) {
            val height = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 100)
            manager.updateAppWidget(id, views(c, height))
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
