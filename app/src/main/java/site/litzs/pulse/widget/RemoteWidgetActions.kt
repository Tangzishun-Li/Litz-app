package site.litzs.pulse.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import site.litzs.pulse.data.AppDefaults
import site.litzs.pulse.data.applied
import site.litzs.pulse.data.nearestSubscription
import site.litzs.pulse.data.RemoteClient
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.data.SystemStatus
import site.litzs.pulse.data.WidgetState

/** 小组件按钮动作： 读 DataStore 配置 -> 短连接（8s 内）request -> 写回快照 -> 触发 Widget update。 */
class RemoteWidgetActions : ActionCallback {

    companion object {
        val ACTION_KEY = ActionParameters.Key<String>("action")

        // ActionCallback 的 goAsync 预算约 10s：连接 3s + 请求 6.5s，留出写快照/刷新的余量
        private const val CONNECT_TIMEOUT_MS = 3_000L
        private const val REQUEST_TIMEOUT_MS = 6_500L
    }

    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val action = parameters[ACTION_KEY] ?: return
        val part =
            when (action) {
                "fleet",
                "sample" -> site.litzs.pulse.data.Part.DEVICES
                "rss" -> site.litzs.pulse.data.Part.RSS
                else -> site.litzs.pulse.data.Part.TOOLS
            }
        if (!part.enabled(context)) return
        val startedRevision = site.litzs.pulse.data.Part.revision.value
        val repository = SettingsRepository(context)
        val settings =
            try {
                repository.settings.first()
            } catch (e: Exception) {
                SettingsState()
            }
        if (action == "sample") {
            val now = System.currentTimeMillis() / 1000
            if (
                !site.litzs.pulse.data.Part.DEVICES.enabled(context) ||
                    site.litzs.pulse.data.Part.revision.value != startedRevision
            ) {
                runCatching { RemoteWidget().update(context, glanceId) }
                return
            }
            val profile = settings.pairing
            if (profile == null || !site.litzs.pulse.data.Part.TOOLS.enabled(context)) {
                if (
                    WidgetRefresh.begin(
                        context,
                        "DEVICES",
                        now,
                        pendingSeconds = 120L,
                        dataToken = deviceDataToken(settings),
                    )
                ) {
                    val failedAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
                    WidgetRefresh.complete(
                        context,
                        "DEVICES",
                        sampleRefreshOk(false, false),
                        now,
                        failedAttempt,
                    )
                }
                runCatching { RemoteWidget().update(context, glanceId) }
                return
            }
            val began = WidgetRefresh.begin(
                context,
                "DEVICES",
                now,
                pendingSeconds = 120L,
                dataToken = deviceDataToken(settings),
            )
            if (!began) return
            val sampleAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            runCatching { RemoteWidget().update(context, glanceId) }
            val queued =
                runCatching { PcSampleWorker.enqueue(context, profile, sampleAttempt) }.isSuccess
            if (!queued) {
                WidgetRefresh.complete(
                    context,
                    "DEVICES",
                    sampleRefreshOk(true, false),
                    now,
                    sampleAttempt,
                )
            }
            runCatching { RemoteWidget().update(context, glanceId) }
            return
        }
        var fleetAttempt: Long? = null
        if (action == "fleet") {
            val began = WidgetRefresh.begin(
                context,
                "DEVICES",
                System.currentTimeMillis() / 1000,
                dataToken = deviceDataToken(settings),
            )
            if (!began) return
            fleetAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            runCatching { RemoteWidget().update(context, glanceId) }
        }
        val previous =
            try {
                repository.widgetSnapshot.first()
            } catch (e: Exception) {
                WidgetState()
            }

        var snapshot = previous.copy(updatedAt = System.currentTimeMillis(), stationMessage = false)
        if (action == "fleet" || action == "rss") {
            val fleetScope =
                if (action == "fleet") repository.quotaScope() else null
            val profile = repository.networkPairing() ?: run {
                if (action == "fleet") {
                    WidgetRefresh.complete(
                        context,
                        "DEVICES",
                        fleetRefreshOk(false, false),
                        System.currentTimeMillis() / 1000,
                        fleetAttempt,
                    )
                    runCatching { RemoteWidget().update(context, glanceId) }
                }
                return
            }
            val ticket = site.litzs.pulse.data.RssRequests.generation.value
            suspend fun fleetStillCurrent(): Boolean =
                fleetRefreshCommitAllowed(
                    moduleEnabled = site.litzs.pulse.data.Part.DEVICES.enabled(context),
                    identityMatches = repository.fleetCommitAllowed(profile, fleetScope),
                    revisionMatches =
                        site.litzs.pulse.data.Part.revision.value == startedRevision,
                    attemptActive =
                        fleetAttempt != null &&
                            WidgetRefresh.active(context, "DEVICES", fleetAttempt),
                )
            var ok = false
            var canceled = false
            val message =
                try {
                    if (action == "fleet") {
                        val raw = site.litzs.pulse.data.PulseService.nodes(profile)
                        site.litzs.pulse.data.Fleet.parse(raw)
                        if (!fleetStillCurrent()) {
                            WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
                            canceled = true
                            ""
                        } else {
                            val saved = repository.saveFleet(profile, raw, fleetScope)
                            when {
                                !saved.applied -> {
                                    if (!fleetStillCurrent()) {
                                        WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
                                        canceled = true
                                        ""
                                    } else {
                                        "请求失败 · 数据较旧"
                                    }
                                }
                                !fleetStillCurrent() -> {
                                    WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
                                    canceled = true
                                    ""
                                }
                                else -> {
                                    ok = true
                                    "VPS 已刷新  " + clock()
                                }
                            }
                        }
                    } else {
                        val service = site.litzs.pulse.data.PulseService
                        val index = service.feeds(profile, context, ticket)
                        site.litzs.pulse.data.Highlights.rss(context, index)
                        if (index.feedUnavailable) "FreshRSS 暂时不可用"
                        else if (index.busy) "FreshRSS 正在更新"
                        else "订阅状态已刷新  " + clock()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "请求失败 · " + if (action == "rss") site.litzs.pulse.data.rssMessage(e)
                        else "网络或服务不可用"
                }
            if (action == "fleet") {
                if (canceled || !fleetStillCurrent()) {
                    WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
                    runCatching { RemoteWidget().update(context, glanceId) }
                    return
                }
                val stored =
                    repository.saveFleetWidgetSnapshot(
                        profile,
                        fleetScope,
                        snapshot.copy(message = message, stationMessage = true),
                    )
                if (!stored) {
                    WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
                    runCatching { RemoteWidget().update(context, glanceId) }
                    return
                }
                WidgetRefresh.complete(
                    context,
                    "DEVICES",
                    fleetRefreshOk(true, ok),
                    System.currentTimeMillis() / 1000,
                    fleetAttempt,
                )
                runCatching { RemoteWidget().update(context, glanceId) }
                return
            }
            if (action == "rss" && !site.litzs.pulse.data.RssRequests.active(context, ticket)) return
            repository.saveWidgetSnapshot(snapshot.copy(message = message, stationMessage = true))
            RemoteWidget().update(context, glanceId)
            return
        }
        // An old launcher PendingIntent may survive the package upgrade.
        if (!settings.legacyEnabled) {
            RemoteWidget().update(context, glanceId)
            return
        }
        val client = RemoteClient(settings.serverUrl, settings.token, settings.deviceId)
        try {
            val ready = client.awaitReady(CONNECT_TIMEOUT_MS)
            if (!ready) {
                snapshot = snapshot.copy(online = false, message = "连接超时，检查设置里的服务器地址")
            } else {
                when (action) {
                    "screenshot" -> {
                        val data =
                            client.request(
                                "screenshot",
                                JSONObject().put("quality", 70),
                                REQUEST_TIMEOUT_MS,
                            )
                        snapshot =
                            snapshot.copy(
                                online = true,
                                message =
                                    "截图完成（" +
                                        data.optInt("width") +
                                        "x" +
                                        data.optInt("height") +
                                        "）",
                            )
                    }
                    "lock_screen" -> {
                        client.request("lock_screen", JSONObject(), REQUEST_TIMEOUT_MS)
                        snapshot = snapshot.copy(online = true, message = "已请求锁屏")
                    }
                    "refresh" -> {
                        val data = client.request("system_info", JSONObject(), REQUEST_TIMEOUT_MS)
                        val status = SystemStatus.fromJson(data)
                        snapshot =
                            snapshot.copy(
                                online = true,
                                hostname = status.hostname,
                                cpuPercent = status.cpuPercent,
                                memoryPercent = status.memoryPercent,
                                diskPercent = status.diskPercent,
                                message = "已刷新 " + clock(),
                            )
                    }
                    "preset" -> {
                        val commandName =
                            settings.defaultCommand.ifBlank { AppDefaults.DEFAULT_COMMAND }
                        client.request(
                            "command",
                            JSONObject().put("name", commandName),
                            REQUEST_TIMEOUT_MS,
                        )
                        snapshot = snapshot.copy(online = true, message = "已执行 " + commandName)
                    }
                    else -> {
                        snapshot = snapshot.copy(message = "未知动作：" + action)
                    }
                }
            }
        } catch (e: Exception) {
            snapshot = snapshot.copy(online = false, message = "请求失败，请检查连接")
        } finally {
            client.close()
        }

        val nearest = nearestSubscription(settings.subscriptions)
        val firstReminder = settings.reminders.sortedBy { it.time }.firstOrNull()
        snapshot =
            snapshot.copy(
                subscriptionName = nearest?.first?.name ?: "",
                subscriptionDaysLeft = nearest?.second ?: WidgetState.NO_SUBSCRIPTION,
                reminderText = firstReminder?.let { it.title + "（" + it.time + "）" } ?: "",
            )

        try {
            repository.saveWidgetSnapshot(snapshot)
        } catch (e: Exception) {
            // 写快照失败不影响动作本身
        }
        try {
            RemoteWidget().update(context, glanceId)
        } catch (e: Exception) {
            // 更新失败时系统仍保留上一帧
        }
    }

    private fun clock(): String =
        try {
            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        } catch (e: Exception) {
            "now"
        }
}
