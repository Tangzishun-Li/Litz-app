package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.work.*
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

class TrafficCard : ShelfProvider(Part.TRAFFIC)
class TrafficGroupCard : ShelfProvider(Part.TRAFFIC)

class RssCard : ShelfProvider(Part.RSS)

class MusicCard : ShelfProvider(Part.MUSIC)

class ReadingCard : ShelfProvider(Part.READER)

abstract class ShelfProvider(private val part: Part) : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        ShelfCards.redraw(c, part)
        RefreshPlan.entries.find { it.part == part }?.schedule(c)
        WidgetListChanges.invalidate()
    }

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, b: Bundle) {
        ShelfCards.redraw(c, part)
    }

    override fun onDisabled(c: Context) {
        RefreshPlan.entries.find { it.part == part }?.schedule(c)
        WidgetListChanges.invalidate()
    }

    override fun onDeleted(c: Context, ids: IntArray) {
        if (part == Part.READER) ids.forEach { BookWidgets.forget(c, it) }
        if (part == Part.TRAFFIC) ids.forEach { ShelfCards.choose(c, it, null) }
        WidgetListChanges.invalidate()
    }
}

class ShelfTouch : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val part = Part.entries.find { it.name == intent.action } ?: return
        if (!part.enabled(c) || !ShelfCards.installed(c, part)) return
        val request =
            OneTimeWorkRequestBuilder<ShelfWorker>()
                .addTag("part-" + part.name)
                .setInputData(workDataOf("part" to part.name, "manual" to true))
                .build()
        WorkManager.getInstance(c)
            .enqueueUniqueWork("shelf-" + part.name, ExistingWorkPolicy.KEEP, request)
    }
}

internal object ShelfCards {
    val parts = listOf(Part.RSS, Part.TRAFFIC, Part.MUSIC, Part.READER)

    fun provider(c: Context, p: Part) =
        ComponentName(
            c,
            when (p) {
                Part.TRAFFIC -> TrafficCard::class.java
                Part.RSS -> RssCard::class.java
                Part.MUSIC -> MusicCard::class.java
                Part.READER -> ReadingCard::class.java
                else -> error("Unsupported card")
            },
        )

    fun ids(c:Context,p:Part):IntArray {
        if(p !in parts)return intArrayOf()
        val m=AppWidgetManager.getInstance(c)
        val ids=m.getAppWidgetIds(provider(c,p))
        return if(p==Part.TRAFFIC)ids+m.getAppWidgetIds(ComponentName(c,TrafficGroupCard::class.java)) else ids
    }
    fun isGroup(c:Context,id:Int)=AppWidgetManager.getInstance(c).getAppWidgetInfo(id)?.provider==ComponentName(c,TrafficGroupCard::class.java)
    fun count(c: Context, p: Part)=ids(c,p).size

    fun installed(c: Context, p: Part) = count(c, p) > 0

    private fun selections(c: Context) = c.getSharedPreferences("traffic-desktop", 0)

    fun selection(c: Context, id: Int) = selections(c).getString(id.toString(), null)

    fun choose(c: Context, id: Int, account: String?) {
        selections(c).edit().putString(id.toString(), account).apply()
        if (account != null || hasTrafficCard(c, id)) redraw(c, Part.TRAFFIC)
        WidgetListChanges.invalidate()
    }

    fun hasTrafficCard(c: Context, id: Int) =
        AppWidgetManager.getInstance(c).getAppWidgetInfo(id)?.provider == provider(c, Part.TRAFFIC) || isGroup(c,id)

    fun forgetAccount(c: Context, account: String) {
        val prefs = selections(c)
        prefs.all.forEach{(key,value)->
            val ids=(value as? String)?.split(',')?:return@forEach
            if(account in ids) {
                val next=ids.filterNot{it==account}.joinToString(",")
                val editor=prefs.edit()
                if(next.isEmpty())editor.remove(key) else editor.putString(key,next)
                editor.apply()
            }
        }
        WidgetListChanges.invalidate()
    }

    fun current(c: Context, id: Int, g: Glimpse): Glimpse {
        if(isGroup(c,id)){
            val wanted=selection(c,id)?.split(',').orEmpty()
            val items=if(wanted.isEmpty())g.traffic else wanted.mapNotNull { key->g.traffic.firstOrNull{it.id==key} }
            return g.copy(d=1,traffic=items,a=items.size,title="套餐余量",at=items.maxOfOrNull{it.at}?:0L)
        }
        val selected = selection(c, id) ?: return g
        val row = g.traffic.firstOrNull { it.id == selected } ?: return g
        return g.copy(
            title = row.label,
            at = row.at,
            traffic = listOf(row) + g.traffic.filterNot { it.id == selected },
        )
    }

    fun pin(c: Context, p: Part, choice: ReadingFace = ReadingFace(), group:Boolean=false): Boolean {
        val m = AppWidgetManager.getInstance(c)
        if (!m.isRequestPinAppWidgetSupported || !p.enabled(c)) return false
        val views =
            RemoteViews(c.packageName, R.layout.widget_pin_preview).apply {
                setImageViewBitmap(
                    R.id.pin_art,
                    Board.render(c, 308f, 140f, 300000) {
                        if (p == Part.READER)
                            reading(c, choice, BookWidgets.current(c, choice, Highlights.get(c, p)))
                        else shelf(p, Highlights.get(c, p).let { if(p==Part.TRAFFIC && group)it.copy(d=1) else it })
                    },
                )
            }
        return m.requestPinAppWidget(
            if(group && p==Part.TRAFFIC)ComponentName(c,TrafficGroupCard::class.java) else provider(c, p),
            Bundle().apply { putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, views) },
            if (p == Part.READER) ReadingPin.intent(c, choice) else null,
        )
    }

    private fun layout(
        c: Context,
        p: Part,
        g: Glimpse,
        size: SizeF,
        budget: Int,
        widget: Int,
    ): RemoteViews {
        val on = p.enabled(c)
        val face = if (p == Part.READER) BookWidgets.face(c, widget) else ReadingFace()
        val dest =
            if (!on) Destination.SETTINGS
            else
                when (p) {
                    Part.TRAFFIC -> Destination.TRAFFIC
                    Part.MUSIC -> Destination.MUSIC
                    Part.READER ->
                        if (g.at > 0 && face.kind != 2) Destination.READING else Destination.BOOKS
                    else -> Destination.RSS
                }
        val bitmap =
            Board.render(c, size.width, size.height, budget) {
                if (!on) dormant(p) else if (p == Part.READER) reading(c, face, g) else shelf(p, g)
            }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return RemoteViews(c.packageName, R.layout.shelf_widget).apply {
            setImageViewBitmap(R.id.shelf_art, bitmap)
            setContentDescription(
                R.id.shelf_art,
                if (!on) p.title + "已关闭"
                else
                    when (p) {
                        Part.TRAFFIC ->
                            "节点流量，" +
                                (g.traffic.take(if(g.d==1)6 else 1).joinToString("。") {
                                    it.label +
                                        " 剩余 " +
                                        it.left +
                                        "，" +
                                        expiryLabel(it.expires, System.currentTimeMillis() / 1000)
                                }.ifBlank{"未添加订阅"})
                        Part.RSS -> "订阅维护，" + g.a + " 条未读，" + g.b + " 个异常源"
                        Part.MUSIC -> "音乐库，" + g.c + " 首已入库，" + g.a + " 首排队"
                        else ->
                            when (face.kind) {
                                2 -> "最近七天阅读 " + g.title
                                1 -> "摘录 " + g.title + " " + g.note
                                else -> "继续阅读 " + g.title + "，已读 " + g.a + "%"
                            }
                    },
            )
            setOnClickPendingIntent(
                R.id.shelf_art,
                PendingIntent.getActivity(
                    c,
                    200 + p.ordinal,
                    Intent(c, MainActivity::class.java).setAction(dest.action).apply {
                        if (p == Part.READER) {
                            data = android.net.Uri.parse("pulse-widget://reading/" + widget)
                            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
                        }
                    },
                    flags,
                ),
            )
            val edit = on && p == Part.TRAFFIC && size.width >= 166
            setViewVisibility(R.id.shelf_edit, if (edit) View.VISIBLE else View.GONE)
            if (edit) {
                val config =
                    Intent(c, MainActivity::class.java)
                        .setAction(Destination.WIDGETS.action)
                        .setData(android.net.Uri.parse("pulse-widget://traffic/" + widget))
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
                setOnClickPendingIntent(
                    R.id.shelf_edit,
                    PendingIntent.getActivity(c, 740 + widget, config, flags),
                )
            }
            val refresh = on && p != Part.READER
            setViewVisibility(R.id.shelf_touch, if (refresh) View.VISIBLE else View.GONE)
            if (refresh)
                setOnClickPendingIntent(
                    R.id.shelf_touch,
                    PendingIntent.getBroadcast(
                        c,
                        430 + p.ordinal,
                        Intent(c, ShelfTouch::class.java).setAction(p.name),
                        flags,
                    ),
                )
        }
    }

    @Suppress("DEPRECATION")
    fun redraw(c: Context, p: Part) {
        if (p !in parts) return
        val manager = AppWidgetManager.getInstance(c)
        val ids = ids(c,p)
        if (ids.isEmpty()) return
        val g = Highlights.get(c, p)
        ids.forEach { id ->
            val content =
                when (p) {
                    Part.TRAFFIC -> current(c, id, g)
                    Part.READER -> BookWidgets.current(c, BookWidgets.face(c, id), g)
                    else -> g
                }
            val result =
                sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, budget ->
                    layout(c, p, content, size, budget, id)
                }
            try {
                manager.updateAppWidget(id, result)
            } catch (_: IllegalArgumentException) {}
        }
    }
}

// Each orientation receives its own density-aware bitmap. The memory budget applies to the bundle.
@Suppress("DEPRECATION")
internal fun sizedLayouts(c: Context, b: Bundle, render: (SizeF, Int) -> RemoteViews): RemoteViews {
    val sizes =
        if (android.os.Build.VERSION.SDK_INT >= 31)
            b.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                ?.filter { it.width > 0 && it.height > 0 }
                ?.distinct()
                ?.take(8)
                .orEmpty()
        else emptyList()
    if (android.os.Build.VERSION.SDK_INT >= 31 && sizes.isNotEmpty())
        return RemoteViews(sizes.associateWith { render(it, widgetPixels(c, sizes.size)) })
    val portrait =
        SizeF(
            b.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 285).toFloat(),
            b.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 136).toFloat(),
        )
    val landscape =
        SizeF(
            b.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, portrait.width.toInt()).toFloat(),
            b.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, portrait.height.toInt())
                .toFloat(),
        )
    return if (landscape == portrait) render(portrait, widgetPixels(c, 1))
    else RemoteViews(render(landscape, widgetPixels(c, 2)), render(portrait, widgetPixels(c, 2)))
}
