package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.work.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.Destination

class TrafficCard : ShelfProvider(Part.TRAFFIC)
class TrafficGroupCard : ShelfProvider(Part.TRAFFIC)

class RssCard : ShelfProvider(Part.RSS)

class MusicCard : ShelfProvider(Part.MUSIC) {
    companion object {
        /** Client privacy/settings updates call this to refresh every music-library widget. */
        fun redraw(c: Context) = ShelfCards.redraw(c, Part.MUSIC)
    }
}

class ReadingCard : ShelfProvider(Part.READER)

abstract class ShelfProvider(private val part: Part) : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        ShelfCards.redraw(c, part, this)
        RefreshPlan.entries.find { it.part == part }?.schedule(c)
        WidgetListChanges.invalidate()
    }

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, b: Bundle) {
        ShelfCards.redraw(c, part, this)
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
        val now = System.currentTimeMillis() / 1000
        val key = "shelf:" + part.name
        val before = Highlights.get(c, part)
        val beforeToken = ShelfCards.shelfDataToken(c, part)
        val started = WidgetRefresh.begin(
            c, key, now, dataAt = before.at, dataToken = beforeToken,
        )
        if (!started) return
        val attempt = WidgetRefresh.currentAttempt(c, key)
        ShelfCards.redraw(c, part)
        val request =
            OneTimeWorkRequestBuilder<ShelfWorker>()
                .addTag("part-" + part.name)
                .setInputData(workDataOf("part" to part.name, "manual" to true))
                .build()
        val manager = WorkManager.getInstance(c)
        manager.enqueueUniqueWork("shelf-" + part.name, ExistingWorkPolicy.REPLACE, request)
        val live = manager.getWorkInfoByIdLiveData(request.id)
        var settled = false
        val observer =
            object : androidx.lifecycle.Observer<androidx.work.WorkInfo?> {
                override fun onChanged(info: androidx.work.WorkInfo?) {
                    if (settled || info == null || !info.state.isFinished) return
                    settled = true
                    live.removeObserver(this)
                    val app = c.applicationContext
                    val workSucceeded = info.state == androidx.work.WorkInfo.State.SUCCEEDED
                    CoroutineScope(Dispatchers.IO).launch {
                        var ok = false
                        try {
                            val paired =
                                try {
                                    SettingsRepository(app).networkPairing() != null
                                } catch (_: Exception) {
                                    false
                                }
                            val after = Highlights.get(app, part)
                            val afterToken = ShelfCards.shelfDataToken(app, part)
                            val hasSource =
                                if (part == Part.TRAFFIC) TrafficStore.installed(app) else true
                            val hasData =
                                if (part == Part.TRAFFIC)
                                    after.traffic.isNotEmpty() && after.at > 0
                                else after.at > 0
                            val failedState =
                                when (part) {
                                    Part.RSS -> after.note == "订阅源不可用"
                                    Part.TRAFFIC -> after.traffic.any { it.failed }
                                    else -> false
                                }
                            val outcome =
                                shelfRefreshOutcome(
                                    workSucceeded = workSucceeded && part.enabled(app) && hasSource,
                                    paired = paired,
                                    hasData = hasData,
                                    failedState = failedState,
                                    changed = afterToken != beforeToken,
                                )
                            ok = outcome != ShelfRefreshOutcome.FAILED
                        } finally {
                            WidgetRefresh.complete(
                                app, key, ok, System.currentTimeMillis() / 1000, attempt,
                            )
                            ShelfCards.redraw(app, part)
                        }
                    }
                }
            }
        live.observeForever(observer)
        Handler(Looper.getMainLooper()).postDelayed(
            {
                if (!settled) {
                    live.removeObserver(observer)
                    ShelfCards.redraw(c.applicationContext, part)
                }
            },
            60_000L,
        )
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

    fun shelfDataToken(c: Context, part: Part): String =
        widgetDataToken(c.getSharedPreferences("highlights", 0).getString(part.name, null))

    private fun cardGlimpse(c: Context, p: Part, g: Glimpse): Glimpse =
        if (p == Part.MUSIC)
            redactMusicGlimpse(g, MusicRoutes.prefs(c).getBoolean("hide-song", false))
        else g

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

    fun pin(
        c: Context, p: Part, choice: ReadingFace = ReadingFace(), group: Boolean = false,
        updates: ReadingUpdates = ReadingUpdates(),
    ): Boolean {
        val m = AppWidgetManager.getInstance(c)
        if (!m.isRequestPinAppWidgetSupported || !p.enabled(c)) return false
        val views =
            RemoteViews(c.packageName, R.layout.widget_pin_preview).apply {
                setImageViewBitmap(
                    R.id.pin_art,
                    Board.render(c, 308f, 140f, 300000) {
                        if (p == Part.READER)
                            reading(c, choice, BookWidgets.current(c, choice, Highlights.get(c, p)),
                                if (choice.kind == READING_FOLLOW && updates.visible(c)) updates else ReadingUpdates())
                        else shelf(
                            p,
                            cardGlimpse(c, p, Highlights.get(c, p))
                                .let { if(p==Part.TRAFFIC && group)it.copy(d=1) else it },
                        )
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
        notice: RefreshNotice? = null,
        card: ReadingSnapshot? = null,
    ): RemoteViews {
        val on = card?.enabled ?: p.enabled(c)
        val face = card?.face ?: ReadingFace()
        val updates = card?.updates ?: ReadingUpdates()
        val refresh = on && p != Part.READER
        val edit = on && p == Part.TRAFFIC && size.width >= 166
        val dest =
            if (!on) Destination.SETTINGS
            else
                when (p) {
                    Part.TRAFFIC -> Destination.TRAFFIC
                    Part.MUSIC -> Destination.MUSIC
                    Part.READER ->
                        if (g.at > 0 && face.kind in 0..1) Destination.READING else Destination.BOOKS
                    else -> Destination.RSS
                }
        val bitmap =
            Board.render(
                c, size.width, size.height, budget,
                notice = notice, editVisible = edit, refreshEnabled = refresh,
            ) {
                if (!on) dormant(p)
                else if (card != null) reading(c, face, g, updates, card.book)
                else shelf(p, g)
            }
        val baseDescription =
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
                            READING_FOLLOW -> updates.description(face.detail)
                            2 -> "最近七天阅读 " + g.title
                            1 -> "摘录 " + g.title + " " + g.note
                            else -> "继续阅读 " + g.title + "，已读 " + g.a + "%"
                        }
                }
        val description = notice?.takeIf { it.visible }?.short?.takeIf { it.isNotBlank() }
            ?.let { baseDescription + "，" + it } ?: baseDescription
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return RemoteViews(c.packageName, R.layout.shelf_widget).apply {
            setImageViewBitmap(R.id.shelf_art, bitmap)
            setContentDescription(R.id.shelf_art, description)
            setOnClickPendingIntent(
                R.id.shelf_art,
                PendingIntent.getActivity(
                    c,
                    200 + p.ordinal,
                    Intent(c, MainActivity::class.java).setAction(dest.action).apply {
                        if (p == Part.READER) {
                            val route = if (face.kind == READING_FOLLOW) "follow" else "reading"
                            data = android.net.Uri.parse("pulse-widget://$route/$widget")
                            if (on && (dest == Destination.READING || face.kind == READING_FOLLOW))
                                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widget)
                        }
                    },
                    flags,
                ),
            )
            setViewVisibility(R.id.shelf_edit, if (edit) View.VISIBLE else View.GONE)
            if (edit) {
                setContentDescription(R.id.shelf_edit, "编辑流量卡")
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
            setViewVisibility(R.id.shelf_touch, if (refresh) View.VISIBLE else View.GONE)
            if (refresh) {
                val status = notice?.takeIf { it.visible }?.short.orEmpty()
                setContentDescription(R.id.shelf_touch, if (status.isBlank()) "刷新" else "刷新，$status")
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
    }

    private data class ReadingSnapshot(
        val revision: Long,
        val face: ReadingFace,
        val enabled: Boolean,
        val book: String = "",
        val updates: ReadingUpdates? = null,
    )

    // A chapter-only redraw must not invalidate a pending privacy mask on a different face.
    private val readingGate = Any()
    private var readingRevision = 0L
    @Volatile private var followRevision = 0L

    private fun publishReading(
        c: Context, manager: AppWidgetManager, id: Int, card: ReadingSnapshot, result: RemoteViews,
    ) {
        // Serialize the final check and the host write with every new reading redraw, including
        // disabled and empty faces. Catalogue reads and bitmap work stay outside this gate.
        synchronized(readingGate) {
            val latest = if (card.updates != null) followRevision else readingRevision
            if (card.revision != latest || card.enabled != Part.READER.enabled(c)) return
            if (!BookWidgets.owns(c, id) || BookWidgets.face(c, id) != card.face) return
            if (card.updates != null) {
                if (!card.updates.visible(c)) return
            } else if (card.enabled && card.book != BookWidgets.visibleBook(c, card.face)) return
            try {
                manager.updateAppWidget(id, result)
            } catch (_: IllegalArgumentException) {
                // The host may remove an instance independently of our publication gate.
            }
        }
    }

    fun redrawReadingUpdates(c: Context) = redraw(c, Part.READER, onlyUpdates = true)

    @Suppress("DEPRECATION")
    fun redraw(c: Context, p: Part, receiver: BroadcastReceiver? = null, onlyUpdates: Boolean = false) {
        if (p !in parts) return
        val revision = if (p == Part.READER) synchronized(readingGate) {
            followRevision++
            if (!onlyUpdates) readingRevision = followRevision
            followRevision
        } else 0L
        val manager = AppWidgetManager.getInstance(c)
        val ids = ids(c,p)
        if (ids.isEmpty()) return
        val readingEnabled = p == Part.READER && p.enabled(c)
        val last = if (readingEnabled && !onlyUpdates) ReaderStore.last(c) else ""
        val g = if (onlyUpdates || (p == Part.READER && !readingEnabled)) Glimpse() else Highlights.get(c, p)
        val hiddenMusic = p == Part.MUSIC && MusicRoutes.prefs(c).getBoolean("hide-song", false)
        val now = System.currentTimeMillis() / 1000
        val follow = mutableMapOf<Int, ReadingFace>()
        ids.forEach { id ->
            val face = if (p == Part.READER) BookWidgets.face(c, id) else ReadingFace()
            if (face.kind == READING_FOLLOW && readingEnabled) {
                follow[id] = face
                return@forEach
            }
            if (onlyUpdates) return@forEach
            val book = if (readingEnabled) BookWidgets.visibleBook(c, face, last) else ""
            val card = if (p == Part.READER) ReadingSnapshot(revision, face, readingEnabled, book) else null
            val rawContent =
                when (p) {
                    Part.TRAFFIC -> current(c, id, g)
                    Part.READER -> if (!readingEnabled || (face.kind in 0..1 && book.isEmpty())) Glimpse()
                        else BookWidgets.current(c, face, g)
                    else -> g
                }
            val content = if (p == Part.MUSIC) redactMusicGlimpse(rawContent, hiddenMusic) else rawContent
            val failed = when (p) {
                Part.RSS -> content.note == "订阅源不可用"
                else -> false
            }
            val notice =
                if (p == Part.READER || !p.enabled(c)) null
                else WidgetRefresh.notice(
                    c, "shelf:" + p.name, now, content.at, failed = failed, staleAfter = 6 * 3600L,
                    dataToken = shelfDataToken(c, p),
                )
            val result =
                sizedLayouts(c, manager.getAppWidgetOptions(id)) { size, budget ->
                    layout(c, p, content, size, budget, id, notice, card)
                }
            if (card != null) {
                publishReading(c, manager, id, card, result)
                return@forEach
            }
            try {
                manager.updateAppWidget(id, result)
            } catch (_: IllegalArgumentException) {}
        }
        if (follow.isEmpty()) return
        // All sizes and instances share one local lookup. A later redraw supersedes this snapshot.
        val app = c.applicationContext
        fun drawUpdates() {
            if (followRevision != revision || !Part.READER.enabled(app)) return
            val updates = ReadingUpdates.load(app)
            for ((id, face) in follow) {
                if (followRevision != revision) return
                val card = ReadingSnapshot(revision, face, enabled = true, updates = updates)
                val result = sizedLayouts(app, manager.getAppWidgetOptions(id)) { size, budget ->
                    layout(app, Part.READER, Glimpse(), size, budget, id, card = card)
                }
                publishReading(app, manager, id, card, result)
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) drawUpdates()
        else {
            val pending = receiver?.goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try { drawUpdates() } finally { pending?.finish() }
            }
        }
    }
}

// Each orientation receives its own density-aware bitmap. The memory budget applies to the bundle.
@Suppress("DEPRECATION")
internal fun sizedLayouts(c: Context, b: Bundle, render: (SizeF, Int) -> RemoteViews): RemoteViews {
    val raw =
        if (android.os.Build.VERSION.SDK_INT >= 31)
            b.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty()
                .mapNotNull { value ->
                    if (value != null && value.width.isFinite() && value.height.isFinite())
                        WidgetVariant(value.width, value.height)
                    else null
                }
        else emptyList()
    val fallback = WidgetSizing.fallback(
        b.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 285),
        b.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 136),
        b.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0),
        b.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 136),
    )
    val variants = WidgetSizing.variants(raw, fallback)
    val budget = widgetPixels(c, variants.size)
    val rendered = variants.map { variant ->
        val size = SizeF(variant.width, variant.height)
        size to render(size, budget)
    }
    if (rendered.size == 1) return rendered.single().second
    return if (android.os.Build.VERSION.SDK_INT >= 31)
        RemoteViews(rendered.toMap())
    else RemoteViews(rendered.first().second, rendered.last().second)
}
