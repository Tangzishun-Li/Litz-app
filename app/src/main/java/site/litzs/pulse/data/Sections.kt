package site.litzs.pulse.data

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.glance.appwidget.updateAll
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import site.litzs.pulse.widget.*

enum class Part(val title: String, val explanation: String) {
    DEVICES("设备监控", "主机状态、历史趋势和负载提醒"),
    AI("AI 订阅", "服务用量、余额和刷新计划"),
    RSS("订阅维护", "订阅源、服务健康与视频订阅"),
    MUSIC("音乐库", "歌曲播放、歌单和飞牛曲库"),
    READER("阅读", "书库、书源、漫画与读书笔记"),
    TOOLS("电脑工具", "电脑采样、远程桌面与可选中转"),
    TRAFFIC("节点管理", "订阅流量、快速复制与到期提醒"),
    BLOG("博客工作室", "文章、草稿与发布记录"),
    INTERESTS("兴趣馆", "跨平台收藏、项目动态与兴趣时间线"),
    READ_YOU("RSS 阅读", "最新文章、离线阅读、星标与发现"),
    BEECOUNT("蜜蜂记账", "本机和云端账本、资产、预算、周期账单与桌面速记");

    fun enabled(ctx: Context): Boolean {
        val parts = ctx.getSharedPreferences("sections_v3", 0)
        return parts.getBoolean(name, when (this) {
            BEECOUNT -> false
            READ_YOU -> parts.getBoolean(RSS.name, true)
            else -> true
        })
    }

    companion object {
        val revision = MutableStateFlow(0)
        // A dock edit or a different module invalidates in-flight work but cannot
        // turn a failed device sample back into a successful one.
        internal val deviceRevision = MutableStateFlow(0)

        fun active(ctx: Context) = entries.filter { it.enabled(ctx) }.toSet()
    }

    suspend fun change(ctx: Context, enabled: Boolean) {
        val app = ctx.applicationContext
        if (this == BEECOUNT) {
            site.litzs.pulse.beecount.BeeSessions.change(app, enabled)
            revision.update { it + 1 }
            site.litzs.pulse.beecount.BeeLocalSchedule.change(app, enabled)
            BeeWidget.changed(app, enabled)
            return
        }
        val repo = SettingsRepository(app)
        val wm = WorkManager.getInstance(app)
        val parts = app.getSharedPreferences("sections_v3", 0)
        if (this == DEVICES) {
            // Do not nest the RSS monitor and the device commit gate.
            FleetWrites.serialized {
                parts.edit().putBoolean(name, enabled).apply()
                revision.update { it + 1 }
                deviceRevision.update { it + 1 }
                FleetWrites.failedReceipt.value = null
                WidgetRefresh.invalidateDevices(app)
            }
        } else synchronized(RssRequests) {
            // Preserve a legacy opt-out even if the first action after upgrade is enabling maintenance.
            val edit = parts.edit()
            if (this == RSS && !parts.contains(READ_YOU.name)) edit.putBoolean(READ_YOU.name, RSS.enabled(app))
            edit.putBoolean(name, enabled).apply()
            if (!enabled && this == RSS) RssRequests.stop()
            if (!enabled && this == READ_YOU) RssIntegration.stopReading()
            if (!enabled && (this == READ_YOU || this == INTERESTS))
                site.litzs.pulse.rss.BriefNotices.clear(app)
        }
        if (this != DEVICES) revision.update { it + 1 }
        if (!enabled) {
            if (this == TRAFFIC) {
                TrafficStore.cancelAll()
                OwnedTraffic.stop(app)
                dismissChannel(app, TrafficAlerts.CHANNEL)
            }
            if (this == BLOG) BlogStudio.forget()
            if (this == INTERESTS) site.litzs.pulse.interests.InterestSessions.stop()
            if (this == MUSIC) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                InboxMonitor.stop(app)
                SongLyrics.invalidate()
                LitzPlayer.stop(app)
            }
            if (this == RSS) {
                dismissChannel(app, SourceSchedule.CHANNEL)
            }
            if (this == READER) {
                site.litzs.pulse.reader.BookNet.cancel()
                site.litzs.pulse.reader.DavLibrary.stop()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    site.litzs.pulse.reader.ChapterCache.pauseAll(app)
                    (app as site.litzs.pulse.LitzApplication).ruleEngine.stop()
                }
            }
            if (this == DEVICES) {
                dismissChannel(app, "load")
                FleetRedrawWorker.cancel(app)
            }
            if (this == AI) {
                WidgetRefresh.clear(app, "AI")
                wm.cancelUniqueWork("quota_document_refresh")
                QuotaRefreshWorker.scheduleRedraw(app, null)
            }
            if (this == DEVICES || this == TOOLS) {
                repo.current().pairing?.let { PcSampleWorker.stop(app, it) }
                PcSampleWorker.cancelAll(app)
                repo.setSampleNoteForStop()
                if (this == TOOLS) repo.setLegacyEnabled(false)
            }
            wm.cancelAllWorkByTag("part-" + name)
        }
        if (this == READER && enabled) {
            site.litzs.pulse.reader.Serials.schedule(app)
            LibrarySync.schedule(app)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { site.litzs.pulse.reader.RuleScheduler.schedule(app) }
            }
        }
        if (this == TRAFFIC && enabled) OwnedCards.redraw(app)
        if (this == TRAFFIC && enabled && TrafficStore.installed(app)) {
            try {
                TrafficStore.load(app)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
        RefreshPlan.entries.filter { it.part == this }.forEach { it.schedule(app) }
        if(this==MUSIC)site.litzs.pulse.widget.PlaybackCard.redraw(app)
        when (this) {
            READ_YOU -> {
                site.litzs.pulse.rss.ReaderSchedule.reconcile(app)
                if (enabled) site.litzs.pulse.rss.ReaderCards.redraw(app)
                else site.litzs.pulse.rss.ReaderCards.clear(app)
            }
            AI -> QuotaWidgetProvider.update(app)
            DEVICES,
            TOOLS -> RemoteWidget().updateAll(app)
            else -> ShelfCards.redraw(app, this)
        }
        if (this == DEVICES) site.litzs.pulse.ops.OpsRuntime.onModuleChanged(app, enabled)
        if (this == AI) QuotaAlerts.onModuleChanged(app, enabled)
    }
}

internal val LocalParts = staticCompositionLocalOf { Part.entries.toSet() - Part.BEECOUNT }

data class NodeOptions(
    val label: String = "",
    val group: String = "",
    val hidden: Boolean = false,
    val pinned: Boolean = false,
    val cpuLimit: Int = 90,
    val memoryLimit: Int = 90,
    val diskLimit: Int = 90,
) {
    fun encode() =
        JSONObject()
            .put("label", label)
            .put("group", group)
            .put("hidden", hidden)
            .put("pinned", pinned)
            .put("cpu", cpuLimit)
            .put("memory", memoryLimit)
            .put("disk", diskLimit)

    companion object {
        fun parse(o: JSONObject) =
            NodeOptions(
                o.optString("label"),
                o.optString("group"),
                o.optBoolean("hidden"),
                o.optBoolean("pinned"),
                o.optInt("cpu", 90),
                o.optInt("memory", 90),
                o.optInt("disk", 90),
            )
    }
}

data class LinkedNode(val name: String, val pending: Boolean, val expires: Long)

data class ServiceLayer(
    val id: String,
    val running: Boolean,
    val health: String,
    val restarts: Int,
    val started: String,
)

data class Pipeline(
    val feeds: Int,
    val fetched: Int,
    val ready: Int,
    val entries: Int,
    val translated: Int,
    val failed: Int,
    val pending: Int,
    val fetchAt: Long,
    val translateAt: Long,
)

internal fun parseLinks(j: JSONObject?): Map<String, LinkedNode> {
    if (j == null) return emptyMap()
    return j.keys()
        .asSequence()
        .filter { it.matches(Regex("n[a-f0-9]{16}")) }
        .associateWith {
            val v = j.getJSONObject(it)
            LinkedNode(v.optString("name"), v.optBoolean("pending"), v.optLong("expires"))
        }
}

internal fun parseLayers(j: JSONObject): List<ServiceLayer> {
    val a = j.optJSONArray("services") ?: return emptyList()
    return List(a.length()) { i ->
        val r = a.getJSONObject(i)
        ServiceLayer(
            r.getString("id"),
            r.optString("status") == "running" && r.optString("health") != "unhealthy",
            r.optString("health"),
            r.optInt("restarts"),
            r.optString("started"),
        )
    }
}

internal fun parsePipeline(j: JSONObject): Pipeline? =
    j.optJSONObject("pipeline")
        ?.takeIf { it.has("entries") }
        ?.let {
            Pipeline(
                it.optInt("feeds"),
                it.optInt("fetched"),
                it.optInt("ready"),
                it.optInt("entries"),
                it.optInt("translated"),
                it.optInt("failed"),
                it.optInt("pending"),
                it.optLong("fetchAt"),
                it.optLong("translateAt"),
            )
        }

internal data class LinkCode(val id: String, val code: String, val expires: Long)

internal object Station {
    suspend fun call(p: Pairing?, path: String, body: JSONObject? = null) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            JSONObject(Seoul.read(p, path, body?.toString()))
        }

    suspend fun callWithNoReply(p: Pairing?, path: String, body: JSONObject) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            Seoul.read(p, path, body.toString())
            Unit
        }

    suspend fun pair(p: Pairing?, kind: String, name: String): LinkCode {
        val d = call(p, "/links/pair", JSONObject().put("kind", kind).put("name", name))
        return LinkCode(d.getString("id"), d.getString("code"), d.getLong("expires"))
    }

    suspend fun remove(p: Pairing?, id: String) =
        call(p, "/links/remove", JSONObject().put("id", id))
}
