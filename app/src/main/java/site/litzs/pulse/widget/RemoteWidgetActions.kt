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
import site.litzs.pulse.data.Fleet
import site.litzs.pulse.data.FleetSaveResult
import site.litzs.pulse.data.nearestSubscription
import site.litzs.pulse.data.Pairing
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
            val requestedAtMs = System.currentTimeMillis()
            val now = requestedAtMs / 1000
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
                        dataToken = deviceDataToken(settings, listOf(Device.PC)),
                        explicitCompletion = true,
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
                dataToken = deviceDataToken(settings, listOf(Device.PC)),
                explicitCompletion = true,
            )
            if (!began) return
            val sampleAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
            runCatching { RemoteWidget().update(context, glanceId) }
            val result =
                try {
                    PcSampleWorker.enqueueOrAttach(
                        context = context,
                        profile = profile,
                        waiterAttempt = sampleAttempt,
                        requestedAtMs = requestedAtMs,
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    PcSampleEnqueueResult(PcSampleEnqueueOutcome.FAILED)
                }
            when (result.outcome) {
                PcSampleEnqueueOutcome.STARTED,
                PcSampleEnqueueOutcome.ATTACHED -> Unit
                PcSampleEnqueueOutcome.COMPLETED -> {
                    WidgetRefresh.complete(
                        context,
                        "DEVICES",
                        sampleRefreshOk(true, result.resultOk == true),
                        System.currentTimeMillis() / 1000,
                        sampleAttempt,
                    )
                }
                PcSampleEnqueueOutcome.FAILED,
                PcSampleEnqueueOutcome.REJECTED,
                PcSampleEnqueueOutcome.ALREADY_RUNNING -> {
                    WidgetRefresh.complete(
                        context,
                        "DEVICES",
                        sampleRefreshOk(true, false),
                        System.currentTimeMillis() / 1000,
                        sampleAttempt,
                    )
                }
            }
            runCatching { RemoteWidget().update(context, glanceId) }
            return
        }
        if (action == "fleet") {
            runFleetWidgetRefresh(
                context = context,
                repository = repository,
                settings = settings,
                startedRevision = startedRevision,
                glanceId = glanceId,
            )
            return
        }
        val previous =
            try {
                repository.widgetSnapshot.first()
            } catch (e: Exception) {
                WidgetState()
            }

        var snapshot = previous.copy(updatedAt = System.currentTimeMillis(), stationMessage = false)
        if (action == "rss") {
            val rssScope = repository.quotaScope()
            val profile = repository.networkPairing() ?: return
            val ticket = site.litzs.pulse.data.RssRequests.generation.value
            suspend fun rssStillCurrent(): Boolean =
                fleetRefreshCommitAllowed(
                    moduleEnabled = site.litzs.pulse.data.Part.RSS.enabled(context),
                    identityMatches = repository.bindingCommitAllowed(profile, rssScope),
                    revisionMatches =
                        site.litzs.pulse.data.Part.revision.value == startedRevision,
                    attemptActive = site.litzs.pulse.data.RssRequests.active(context, ticket),
                )
            if (!rssStillCurrent()) return
            val message =
                try {
                    val service = site.litzs.pulse.data.PulseService
                    val index = service.feeds(profile, context, ticket)
                    if (!rssStillCurrent()) return
                    site.litzs.pulse.data.Highlights.rss(context, index)
                    if (index.feedUnavailable) "FreshRSS 暂时不可用"
                    else if (index.busy) "FreshRSS 正在更新"
                    else "订阅状态已刷新  " + clock()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "请求失败 · " + site.litzs.pulse.data.rssMessage(e)
                }
            if (!rssStillCurrent()) return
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

        val current = repository.current()
        if (
            !site.litzs.pulse.data.Part.TOOLS.enabled(context) ||
                site.litzs.pulse.data.Part.revision.value != startedRevision ||
                !current.legacyEnabled ||
                current.serverUrl != settings.serverUrl ||
                current.token != settings.token ||
                current.deviceId != settings.deviceId
        ) {
            runCatching { RemoteWidget().update(context, glanceId) }
            return
        }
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

    private fun clock(): String = widgetClock()
}

private fun widgetClock(): String =
    try {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
    } catch (e: Exception) {
        "now"
    }

internal enum class FleetWidgetOutcome {
    SUCCEEDED,
    UNCHANGED,
    REJECTED,
    FAILED,
    CANCELED,
}

/**
 * Runs the device-widget fleet refresh with an injectable fetch for action-level
 * regression tests. Commit checks are repeated inside the repository transaction.
 */
internal suspend fun runFleetWidgetRefresh(
    context: Context,
    repository: SettingsRepository,
    settings: SettingsState,
    startedRevision: Int,
    glanceId: GlanceId? = null,
    fetch: suspend (Pairing) -> String = { site.litzs.pulse.data.PulseService.nodes(it) },
): FleetWidgetOutcome {
    val refreshBefore = WidgetRefresh.snapshot(context, "DEVICES")
    val began =
        WidgetRefresh.begin(
            context,
            "DEVICES",
            System.currentTimeMillis() / 1000,
            dataToken = deviceDataToken(settings),
            explicitCompletion = true,
        )
    if (!began) return FleetWidgetOutcome.CANCELED
    val fleetAttempt = WidgetRefresh.currentAttempt(context, "DEVICES")
    suspend fun refreshWidget() {
        glanceId?.let { id -> runCatching { RemoteWidget().update(context, id) } }
    }
    refreshWidget()
    val fleetScope = repository.quotaScope()
    val profile = repository.networkPairing()
    if (profile == null) {
        WidgetRefresh.complete(
            context,
            "DEVICES",
            fleetRefreshOk(false, false),
            System.currentTimeMillis() / 1000,
            fleetAttempt,
        )
        refreshWidget()
        return FleetWidgetOutcome.FAILED
    }
    suspend fun stillCurrent(): Boolean =
        fleetRefreshCommitAllowed(
            moduleEnabled = site.litzs.pulse.data.Part.DEVICES.enabled(context),
            identityMatches =
                repository.fleetCommitAllowed(profile, fleetScope, startedRevision, fleetAttempt),
            revisionMatches = site.litzs.pulse.data.Part.revision.value == startedRevision,
            attemptActive = WidgetRefresh.active(context, "DEVICES", fleetAttempt),
        )
    suspend fun canceled(): FleetWidgetOutcome {
        WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
        refreshWidget()
        return FleetWidgetOutcome.CANCELED
    }
    suspend fun failed(): FleetWidgetOutcome {
        WidgetRefresh.complete(
            context,
            "DEVICES",
            fleetRefreshOk(true, false),
            System.currentTimeMillis() / 1000,
            fleetAttempt,
        )
        refreshWidget()
        return FleetWidgetOutcome.FAILED
    }
    if (!stillCurrent()) return canceled()
    val raw =
        try {
            repository.readFleet(profile, fleetScope, fetch, startedRevision = startedRevision, attempt = fleetAttempt)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!stillCurrent()) return canceled()
            return failed()
        }
    try {
        Fleet.parse(raw)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!stillCurrent()) return canceled()
        return failed()
    }
    if (!stillCurrent()) return canceled()
    return when (
        repository.saveFleetWithWidgetSnapshot(
            profile,
            raw,
            fleetScope,
            "VPS 已刷新  " + widgetClock(),
            startedRevision,
            fleetAttempt,
        )
    ) {
        FleetSaveResult.Rejected -> {
            if (!stillCurrent()) return canceled()
            WidgetRefresh.restore(context, "DEVICES", refreshBefore)
            refreshWidget()
            FleetWidgetOutcome.REJECTED
        }
        FleetSaveResult.Accepted -> {
            if (!stillCurrent()) return canceled()
            WidgetRefresh.restore(context, "DEVICES", refreshBefore)
            refreshWidget()
            FleetWidgetOutcome.UNCHANGED
        }
        FleetSaveResult.Advanced -> {
            if (!stillCurrent()) return canceled()
            WidgetRefresh.complete(
                context,
                "DEVICES",
                fleetRefreshOk(true, true),
                System.currentTimeMillis() / 1000,
                fleetAttempt,
            )
            refreshWidget()
            FleetWidgetOutcome.SUCCEEDED
        }
    }
}
