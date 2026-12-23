package site.litzs.pulse.data

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import site.litzs.pulse.widget.ShelfCards

internal data class Glimpse(
    val title: String = "",
    val note: String = "",
    val at: Long = 0L,
    val a: Int = 0,
    val b: Int = 0,
    val c: Int = 0,
    val d: Int = 0,
    val values: List<Int> = emptyList(),
    val labels: List<String> = emptyList(),
    val videoCount: Int = 0,
    val ready: Int = 0,
    val services: Int = 0,
    val traffic: List<TrafficSummary> = emptyList(),
) {
    fun json() =
        JSONObject()
            .put("title", title)
            .put("note", note)
            .put("at", at)
            .put("a", a)
            .put("b", b)
            .put("c", c)
            .put("d", d)
            .put("values", org.json.JSONArray(values))
            .put("labels", org.json.JSONArray(labels))
            .put("videos", videoCount)
            .put("ready", ready)
            .put("services", services)
            .put("traffic", org.json.JSONArray(traffic.map { it.json() }))
            .toString()

    companion object {
        fun parse(raw: String?): Glimpse =
            runCatching {
                    val j = JSONObject(raw ?: "{}")
                    val values = j.optJSONArray("values")
                    val labels = j.optJSONArray("labels")
                    Glimpse(
                        j.optString("title"),
                        j.optString("note"),
                        j.optLong("at"),
                        j.optInt("a"),
                        j.optInt("b"),
                        j.optInt("c"),
                        j.optInt("d"),
                        List(values?.length() ?: 0) { values!!.getInt(it) },
                        List(labels?.length() ?: 0) { labels!!.getString(it) },
                        j.optInt("videos"),
                        j.optInt("ready"),
                        j.optInt("services"),
                        TrafficSummary.parse(j.optJSONArray("traffic")),
                    )
                }
                .getOrDefault(Glimpse())
    }
}

internal object Highlights {
    val changes = MutableStateFlow(0)

    fun get(c: Context, part: Part): Glimpse {
        val g =
            if(part==Part.READER && site.litzs.pulse.reader.ShelfFolders.hidden(c,ReaderStore.last(c))) Glimpse()
            else Glimpse.parse(c.getSharedPreferences("highlights", 0).getString(part.name, null))
        return if (part == Part.MUSIC && MusicRoutes.prefs(c).getBoolean("hide-song", false))
            g.copy(title = "")
        else g
    }

    fun put(c: Context, part: Part, g: Glimpse) {
        if (!part.enabled(c)) return
        c.getSharedPreferences("highlights", 0).edit().putString(part.name, g.json()).apply()
        changes.update { it + 1 }
        ShelfCards.redraw(c, part)
    }

    fun rss(c: Context, index: FeedIndex) {
        if (!index.belongsTo(c)) return
        // A background read can finish aggregating after the old account's card was cleared.
        fun publish(snapshot: Glimpse) {
            synchronized(RssRequests) {
                if (!index.belongsTo(c)) return
                site.litzs.pulse.widget.SourceSchedule.observe(c, index)
                put(c, Part.RSS, snapshot)
            }
        }
        if (index.feedUnavailable) {
            val previous = get(c, Part.RSS)
            publish(
                previous.copy(
                    ready = index.layers.count { it.running },
                    services = index.layers.size,
                    note = "订阅源不可用",
                ),
            )
            return
        }
        val active = index.feeds.filterNot { it.disabled }
        val top = active.maxByOrNull { it.unread ?: 0 }?.takeIf { (it.unread ?: 0) > 0 }
        val unread =
            active
                .groupBy { it.categoryId }
                .mapValues { (_, rows) -> rows.sumOf { it.unread ?: 0 } }
        val groups = index.categories.sortedByDescending { unread[it.id] ?: 0 }
        publish(
            Glimpse(
                top?.title ?: "",
                index.pipeline?.let { "译文 " + it.translated + " / " + it.entries } ?: "",
                System.currentTimeMillis() / 1000,
                active.sumOf { it.unread ?: 0 },
                active.count { it.errors > 0 },
                index.feeds.size,
                index.categories.size,
                groups.map { unread[it.id] ?: 0 },
                groups.map { it.title },
                index.feeds.count { it.kind == "bili" || it.kind == "youtube" },
                index.layers.count { it.running },
                index.layers.size,
            ),
        )
    }

    fun music(c: Context, data: JSONObject) {
        if (!Part.MUSIC.enabled(c)) return
        c.getSharedPreferences("highlights", 0)
            .edit()
            .putString("music_state", data.toString())
            .apply()
        val n = data.optJSONObject("counts") ?: return
        val t = data.optJSONArray("items")?.optJSONObject(0)
        val now = data.optLong("at")
        val nas = data.optJSONObject("nas")
        put(
            c,
            Part.MUSIC,
            Glimpse(
                t?.optString("name").orEmpty(),
                when {
                    data.optBoolean("paused") -> "队列已暂停"
                    nas == null -> "飞牛未配对"
                    now - nas.optLong("seen") > 120 && n.optInt("working") == 0 -> "等待飞牛连接"
                    else -> "飞牛已连接"
                },
                now,
                n.optInt("waiting"),
                n.optInt("working"),
                n.optInt("done"),
                n.optInt("failed"),
            ),
        )
    }
}

@Composable
internal fun rememberHighlight(p: Part): Glimpse {
    if (p !in LocalParts.current) return Glimpse()
    val context = LocalContext.current
    val rev by Highlights.changes.collectAsState()
    return remember(p, rev) { Highlights.get(context, p) }
}
