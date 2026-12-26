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
import site.litzs.pulse.data.FleetSaveResult
import site.litzs.pulse.data.FleetWrites
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.QuotaScope
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.data.ServiceRoutes
import site.litzs.pulse.data.monitorClock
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
        val startedRevision = site.litzs.pulse.data.Part.revision.value
        val deviceStart = if (part == Part.DEVICES) DeviceWidgetStart.capture(context, startedRevision) else null
        if (!part.enabled(context)) return
        val repository = SettingsRepository(context)
        val settings =
            try {
                repository.settings.first()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SettingsState()
            }
        if (action == "sample") {
            val requestedAtMs = System.currentTimeMillis()
            val now = requestedAtMs / 1000
            val start = requireNotNull(deviceStart)
            val (scope, attempt) = start.begin(context, repository, settings, 120L) ?: return
            val sampleAttempt = attempt.id
            val profile = scope.pairing
            if (profile == null || !Part.TOOLS.enabled(context)) {
                WidgetRefresh.complete(context, "DEVICES", sampleRefreshOk(false, false), now, sampleAttempt)
                runCatching { RemoteWidget().update(context, glanceId) }
                return
            }
            runCatching { RemoteWidget().update(context, glanceId) }
            if (!pcSampleCommitAllowed(context, repository, profile, scope, startedRevision, sampleAttempt) ||
                !start.current(context)) {
                WidgetRefresh.abandon(context, "DEVICES", sampleAttempt)
                return
            }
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
                start = requireNotNull(deviceStart),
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

/** Captured synchronously, before even the first settings read. The attempt
 * counter also changes on same-address reauthorization and monitor denial. */
internal class DeviceWidgetStart private constructor(
    val revision: Int,
    private val enabled: Boolean,
    private val generation: Long,
    val routes: ServiceRoutes,
) {
    companion object {
        fun capture(context: Context, revision: Int) = DeviceWidgetStart(
            revision, Part.DEVICES.enabled(context), WidgetRefresh.currentAttempt(context, "DEVICES"),
            ServiceProfile.routes,
        )
    }

    fun current(context: Context) = enabled && Part.DEVICES.enabled(context) &&
        Part.revision.value == revision && routes == ServiceProfile.routes

    suspend fun begin(context: Context, repository: SettingsRepository, settings: SettingsState,
                      window: Long): Pair<QuotaScope, WidgetRefresh.DeviceAttempt>? = FleetWrites.serialized {
        val scope = repository.quotaScope()
        if (!current(context) || scope.moduleRevision != revision || scope.pairing != settings.pairing ||
            scope.authEpoch != settings.fleetAuthEpoch || scope.fleetRevision != settings.fleetRevision ||
            scope.fleetRevision % 2L != 0L) return@serialized null
        val ticket = WidgetRefresh.beginDevices(context, generation, deviceDataToken(settings), window)
            ?: return@serialized null
        scope to ticket
    }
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
    start: DeviceWidgetStart = DeviceWidgetStart.capture(context, startedRevision),
    afterFeedback: suspend () -> Unit = {},
    fetch: suspend (Pairing) -> String = { site.litzs.pulse.data.PulseService.nodes(it, routes = start.routes) },
): FleetWidgetOutcome {
    if (start.revision != startedRevision) return FleetWidgetOutcome.CANCELED
    val (fleetScope, ticket) = start.begin(context, repository, settings, WidgetRefresh.PENDING_SECONDS)
        ?: return FleetWidgetOutcome.CANCELED
    val fleetAttempt = ticket.id
    suspend fun refreshWidget() {
        if (WidgetRefresh.currentAttempt(context, "DEVICES") != fleetAttempt) return
        glanceId?.let { id -> runCatching { RemoteWidget().update(context, id) } }
    }
    val profile = fleetScope.pairing
    refreshWidget()
    afterFeedback()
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
            revisionMatches = start.current(context),
            attemptActive = WidgetRefresh.active(context, "DEVICES", fleetAttempt),
        )
    suspend fun canceled(): FleetWidgetOutcome {
        WidgetRefresh.abandon(context, "DEVICES", fleetAttempt)
        refreshWidget()
        return FleetWidgetOutcome.CANCELED
    }
    suspend fun failed(): FleetWidgetOutcome {
        // A newer page/worker success may have superseded this failed read
        // without starting another widget action.
        val recorded = FleetWrites.serialized {
            if (!stillCurrent()) return@serialized false
            val clock = repository.current().monitorClock(
                android.os.SystemClock.elapsedRealtime(), FleetWrites.failedReceipt.value,
            )
            if (clock.failure == null) return@serialized false
            WidgetRefresh.complete(
                context, "DEVICES", fleetRefreshOk(true, false),
                System.currentTimeMillis() / 1000, fleetAttempt, monitorFailure = true,
            )
            true
        }
        if (!recorded) return canceled()
        refreshWidget()
        return FleetWidgetOutcome.FAILED
    }
    if (!stillCurrent()) return canceled()
    val raw =
        try {
            repository.readFleet(profile, fleetScope, fetch, startedRevision = startedRevision,
                attempt = fleetAttempt, routes = start.routes)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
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
            routes = start.routes,
        )
    ) {
        FleetSaveResult.Rejected -> {
            if (!stillCurrent()) return canceled()
            WidgetRefresh.restore(context, "DEVICES", ticket.previous, fleetAttempt)
            refreshWidget()
            FleetWidgetOutcome.REJECTED
        }
        FleetSaveResult.Accepted -> {
            if (!stillCurrent()) return canceled()
            WidgetRefresh.restore(context, "DEVICES", ticket.previous, fleetAttempt)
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
