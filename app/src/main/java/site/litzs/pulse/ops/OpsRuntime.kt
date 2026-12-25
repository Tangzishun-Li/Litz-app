package site.litzs.pulse.ops

import android.content.Context
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.AlertKind
import site.litzs.pulse.data.AlertOutcome
import site.litzs.pulse.data.AlertRecord
import site.litzs.pulse.data.AlertRecordStore
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.data.SettingsState

/**
 * Account-scoped ops runtime. Network runs only inside [refresh]/[history] and after all gates
 * (bound EDGE, localOnly, Part.DEVICES, patrol preference) are rechecked. Cached summaries and
 * histories live in the device-only [OpsVault]; the in-memory view is cleared on account switch.
 */
internal object OpsRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow(OpsView())
    private val lock = Any()

    private var watchJob: Job? = null
    private var watchApp: Context? = null
    private var tickerJob: Job? = null
    private var activeRefresh: Job? = null
    private var refreshToken = 0L
    private var planPulseJob: Job? = null

    private var baseSummary: OpsSummary? = null
    private var baseFetchedWall = 0L
    private var loadedAccount: String? = null
    private var lastAccount: String? = null
    private var lastAuthorized: Boolean? = null
    private var lastPartOn: Boolean? = null
    private var lastPrefs: OpsPrefs? = null
    private var lastWorkKey: String? = null
    private var authGeneration = 0L
    private var revokedAccount: String? = null

    private fun baseAuthorized(settings: SettingsState): Boolean =
        !settings.localOnly &&
            settings.servicesReady &&
            settings.pairing != null &&
            ServiceProfile.routes.ready

    private fun accountKeyOf(settings: SettingsState): String? {
        if (!baseAuthorized(settings)) return null
        val pairing = settings.pairing ?: return null
        return OpsPolicy.accountKey(ServiceProfile.routes.edge, pairing.url, pairing.token)
    }

    fun isAuthorized(settings: SettingsState): Boolean {
        if (!baseAuthorized(settings)) return false
        val revoked = synchronized(lock) { revokedAccount } ?: return true
        return accountKeyOf(settings) != revoked
    }

    private fun accountKey(settings: SettingsState): String? {
        if (!isAuthorized(settings)) return null
        return accountKeyOf(settings)
    }

    private fun isRevoked(settings: SettingsState): Boolean {
        val revoked = synchronized(lock) { revokedAccount } ?: return false
        return baseAuthorized(settings) && accountKeyOf(settings) == revoked
    }

    private fun wallNow(): Long = System.currentTimeMillis() / 1000L

    private fun recordAlert(
        app: Context,
        account: String,
        source: String,
        outcome: AlertOutcome,
        detail: String,
        dataTime: Long,
        attemptTime: Long = wallNow(),
    ) {
        if (account.isBlank()) return
        AlertRecordStore.append(
            app, AlertKind.OPS, account, source, outcome, detail,
            dataTime = dataTime, attemptTime = attemptTime,
            active = {
                Part.DEVICES.enabled(app) && lastAccount == account &&
                    lastAuthorized != false && lastPartOn != false &&
                    OpsPrefsStore.read(app).enabled
            },
        )
    }

    private fun minuteLabel(minute: Int): String =
        if (minute in 0..1439) (minute / 60).toString().padStart(2, '0') + ":" +
            (minute % 60).toString().padStart(2, '0') else "未设置"

    suspend fun records(context: Context): List<AlertRecord> {
        val app = context.applicationContext
        if (!Part.DEVICES.enabled(app) || !OpsPrefsStore.read(app).enabled) return emptyList()
        val settings = readSettings(app) ?: return emptyList()
        if (!isAuthorized(settings)) return emptyList()
        val account = accountKey(settings) ?: return emptyList()
        return AlertRecordStore.read(app, AlertKind.OPS, account)
    }

    /** Explicit account deletion only: remove that account's patrol history, never all accounts. */
    internal fun clearAccountHistory(context: Context, rawAccount: String) {
        if (rawAccount.isNotBlank()) {
            AlertRecordStore.clear(context.applicationContext, AlertKind.OPS, rawScope = rawAccount)
        }
    }

    private suspend fun readSettings(app: Context): SettingsState? =
        try {
            SettingsRepository(app).current()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun hidden(prefs: OpsPrefs, message: String): OpsView =
        OpsView(prefs = prefs, summary = null, loading = false, message = message, cached = false)

    private fun unauthorizedMessage(settings: SettingsState?): String =
        when {
            settings == null -> "暂时无法读取绑定信息"
            isRevoked(settings) -> "手机授权已失效，请重新验证后使用巡检"
            settings.localOnly || settings.pairing == null -> "请先绑定手机后使用服务器巡检"
            !ServiceProfile.routes.ready -> "服务器路线尚未就绪，暂时无法查看巡检"
            else -> "请先完成手机验证后查看巡检"
        }

    private fun cancelActiveRefreshLocked() {
        refreshToken++
        activeRefresh?.cancel()
        activeRefresh = null
        OpsClient.cancelAll()
    }

    private fun clearRevokedAuthLocked(app: Context, prefs: OpsPrefs, account: String?) {
        if (account != null) revokedAccount = account
        authGeneration++
        OpsClient.cancelAll()
        OpsVault(app).clear()
        OpsNotify.cancel(app)
        OpsScheduler.cancel(app)
        baseSummary = null
        baseFetchedWall = 0L
        loadedAccount = null
        lastPrefs = prefs
        lastAccount = account
        lastAuthorized = false
        lastWorkKey = "cancelled"
        state.value = hidden(prefs, "手机授权已失效，请重新验证后使用巡检")
        OpsNotify.redraw(app)
    }

    private fun loadCachedViewLocked(app: Context, account: String, prefs: OpsPrefs): OpsView {
        val cache = try {
            OpsCache(OpsVault(app)).load(account)
        } catch (_: Exception) {
            null
        }
        val parsed = cache?.summaryRaw?.let { raw ->
            try {
                OpsProtocol.parseSummary(raw)
            } catch (_: Exception) {
                null
            }
        }
        baseSummary = parsed
        baseFetchedWall = if (parsed != null) (cache?.fetchedAtWall ?: 0L) else 0L
        loadedAccount = account
        val elapsed = if (parsed != null) (wallNow() - baseFetchedWall).coerceAtLeast(0L) else 0L
        return OpsView(
            prefs = prefs,
            summary = parsed?.let { OpsPolicy.effectiveSummary(it, elapsed) },
            loading = false,
            message = if (parsed == null) "尚未同步巡检数据" else null,
            cached = parsed != null,
        )
    }

    private fun resetNoticeCacheLocked(app: Context, account: String?) {
        if (account == null) return
        try {
            val cache = OpsCache(OpsVault(app)).load(account) ?: return
            val next = cache.copy(eventState = cache.eventState.withoutNotices())
            if (next != cache) OpsCache(OpsVault(app)).save(account, next)
        } catch (_: Exception) {}
    }

    fun observe(context: Context): StateFlow<OpsView> {
        val app = context.applicationContext
        synchronized(lock) {
            if (watchJob?.isActive != true || watchApp !== app) {
                watchJob?.cancel()
                watchApp = app
                watchJob = scope.launch { watch(app) }
            }
            if (tickerJob?.isActive != true) {
                tickerJob = scope.launch { ticker() }
            }
        }
        return state
    }

    private suspend fun watch(app: Context) {
        try {
            val repo = SettingsRepository(app)
            combine(repo.settings, Part.revision) { settings, _ -> settings }.collect { settings ->
                try {
                    handleSettings(app, settings)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    synchronized(lock) {
                        if (state.value.loading) {
                            state.value = state.value.copy(loading = false, message = "暂时无法读取巡检数据")
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun ticker() {
        while (true) {
            delay(60_000L)
            synchronized(lock) {
                val base = baseSummary
                val current = state.value
                val summary = current.summary
                if (base != null && summary != null) {
                    val elapsed = (wallNow() - baseFetchedWall).coerceAtLeast(0L)
                    val effective = OpsPolicy.effectiveSummary(base, elapsed)
                    if (effective != summary) state.value = current.copy(summary = effective)
                }
            }
        }
    }

    private fun handleSettings(app: Context, settings: SettingsState) {
        val prefs = OpsPrefsStore.read(app)
        val partOn = Part.DEVICES.enabled(app)
        val authorized = isAuthorized(settings)
        val account = if (authorized) accountKey(settings) else null
        synchronized(lock) {
            val previousPrefs = lastPrefs
            val previousAccount = lastAccount
            val previousAuthorized = lastAuthorized
            val previousPart = lastPartOn
            val initial = previousAuthorized == null
            lastAccount = account
            lastAuthorized = authorized
            lastPartOn = partOn
            lastPrefs = prefs

            if (!partOn) {
                cancelActiveRefreshLocked()
                OpsScheduler.cancel(app)
                OpsNotify.cancel(app)
                val transition = initial || previousPart != false
                val lost = initial || previousAuthorized != false || previousAccount != null
                if (!authorized) {
                    if (lost) {
                        authGeneration++
                        OpsVault(app).clear()
                    }
                } else if (transition) {
                    resetNoticeCacheLocked(app, account)
                }
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
                state.value = hidden(prefs, "设备监控已关闭")
                if (transition) OpsNotify.redraw(app)
                return
            }

            if (!authorized) {
                val lost = initial || previousAuthorized != false || previousAccount != null
                if (lost) {
                    authGeneration++
                    cancelActiveRefreshLocked()
                    OpsScheduler.cancel(app)
                    OpsNotify.cancel(app)
                    OpsVault(app).clear()
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    OpsNotify.redraw(app)
                }
                state.value = hidden(prefs, unauthorizedMessage(settings))
                return
            }

            val switched = !initial && previousAccount != null && previousAccount != account
            val became = !initial && (previousAuthorized != true || previousPart == false)
            if (switched) {
                revokedAccount = null
                authGeneration++
                cancelActiveRefreshLocked()
                OpsVault(app).clear()
                OpsNotify.cancel(app)
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
            } else if (became) {
                cancelActiveRefreshLocked()
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
            }

            if (!prefs.enabled) {
                cancelActiveRefreshLocked()
                OpsScheduler.cancel(app)
                OpsNotify.cancel(app)
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
                state.value = hidden(prefs, "巡检已关闭，开启后查看")
                if (initial || previousPrefs?.enabled != false || became || switched) {
                    OpsNotify.redraw(app)
                }
                return
            }

            val needsLoad =
                initial || switched || became || loadedAccount != account || state.value.summary == null
            if (needsLoad) {
                val cached = loadCachedViewLocked(app, account!!, prefs)
                val loading = activeRefresh?.isActive == true && state.value.loading
                state.value = if (loading) cached.copy(loading = true) else cached
            } else {
                state.value = state.value.copy(prefs = prefs)
            }
            val hasBackground = OpsScheduler.backgroundNeeded(app, prefs)
            val workKey = "$account|${prefs.enabled}|${prefs.intervalMin}|$hasBackground"
            if (initial || switched || became || previousPrefs != prefs || lastWorkKey != workKey) {
                OpsScheduler.reconcile(
                    app,
                    prefs,
                    replace = !initial && previousPrefs != null && previousPrefs != prefs,
                )
                lastWorkKey = workKey
            }
            if (initial || switched || became || previousPrefs != prefs) OpsNotify.redraw(app)
        }
    }

    fun current(context: Context): OpsView {
        val app = context.applicationContext
        return runBlocking {
            withContext(Dispatchers.IO) {
                try {
                    currentSnapshot(app)
                } catch (_: Exception) {
                    hidden(OpsPrefsStore.read(app), "暂时无法读取巡检数据")
                }
            }
        }
    }

    private suspend fun currentSnapshot(app: Context): OpsView {
        val prefs = OpsPrefsStore.read(app)
        if (!Part.DEVICES.enabled(app)) return hidden(prefs, "设备监控已关闭")
        if (!prefs.enabled) return hidden(prefs, "巡检已关闭，开启后查看")
        val settings = readSettings(app)
        if (settings == null || !isAuthorized(settings)) return hidden(prefs, unauthorizedMessage(settings))
        val account = accountKey(settings) ?: return hidden(prefs, unauthorizedMessage(settings))
        synchronized(lock) {
            if (loadedAccount == account && baseSummary != null) {
                val current = state.value
                val summary = current.summary
                if (summary != null) {
                    val elapsed = (wallNow() - baseFetchedWall).coerceAtLeast(0L)
                    val effective = baseSummary?.let { OpsPolicy.effectiveSummary(it, elapsed) }
                    return current.copy(
                        prefs = prefs,
                        summary = effective ?: summary,
                        loading = false,
                    )
                }
            }
        }
        val cache = (try {
            OpsCache(OpsVault(app)).load(account)
        } catch (_: Exception) {
            null
        }) ?: return hidden(prefs, "尚未同步巡检数据")
        val raw = cache.summaryRaw ?: return hidden(prefs, "尚未同步巡检数据")
        val base = try {
            OpsProtocol.parseSummary(raw)
        } catch (_: Exception) {
            return hidden(prefs, "缓存数据不可读，请刷新")
        }
        val elapsed = (wallNow() - cache.fetchedAtWall).coerceAtLeast(0L)
        return OpsView(
            prefs = prefs,
            summary = OpsPolicy.effectiveSummary(base, elapsed),
            loading = false,
            message = null,
            cached = true,
        )
    }

    suspend fun configure(context: Context, prefs: OpsPrefs) {
        val valid = OpsPolicy.validatePrefs(prefs)
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            OpsPrefsStore.write(app, valid)
            val settings = readSettings(app)
            val partOn = Part.DEVICES.enabled(app)
            val authorized = settings != null && isAuthorized(settings)
            val account = if (authorized) accountKey(settings!!) else null
            synchronized(lock) {
                val previousPrefs = lastPrefs
                if (account != null && revokedAccount != null && revokedAccount != account) {
                    revokedAccount = null
                }
                lastPrefs = valid
                lastAccount = account
                lastAuthorized = authorized
                lastPartOn = partOn
                cancelActiveRefreshLocked()
                val replaceWork =
                    previousPrefs?.intervalMin != valid.intervalMin ||
                        previousPrefs?.enabled != valid.enabled ||
                        previousPrefs?.notify != valid.notify
                if (!partOn) {
                    OpsScheduler.cancel(app)
                    OpsNotify.cancel(app)
                    resetNoticeCacheLocked(app, account)
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    state.value = hidden(valid, "设备监控已关闭")
                } else if (!authorized) {
                    authGeneration++
                    OpsScheduler.cancel(app)
                    OpsNotify.cancel(app)
                    OpsVault(app).clear()
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    state.value = hidden(valid, unauthorizedMessage(settings))
                } else if (!valid.enabled) {
                    OpsScheduler.cancel(app)
                    OpsNotify.cancel(app)
                    resetNoticeCacheLocked(app, account)
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    state.value = hidden(valid, "巡检已关闭，开启后查看")
                } else {
                    if (!valid.notify) {
                        OpsNotify.cancel(app)
                        if (previousPrefs?.notify != false) resetNoticeCacheLocked(app, account)
                    }
                    val needsLoad = previousPrefs?.enabled != true || loadedAccount != account
                    if (needsLoad) {
                        state.value = loadCachedViewLocked(app, account!!, valid)
                    } else {
                        state.value = state.value.copy(prefs = valid, loading = false)
                    }
                    val hasBackground = OpsScheduler.backgroundNeeded(app, valid)
                    val workKey = "$account|${valid.enabled}|${valid.intervalMin}|$hasBackground"
                    OpsScheduler.reconcile(
                        app,
                        valid,
                        replace = replaceWork || lastWorkKey != workKey,
                    )
                    lastWorkKey = workKey
                }
            }
            OpsNotify.redraw(app)
        }
    }

    suspend fun refresh(context: Context) {
        val app = context.applicationContext
        withContext(Dispatchers.IO) { refreshInternal(app) }
    }

    private suspend fun refreshInternal(app: Context) {
        val prefs = OpsPrefsStore.read(app)
        val partOn = Part.DEVICES.enabled(app)
        if (!partOn) {
            synchronized(lock) {
                cancelActiveRefreshLocked()
                OpsScheduler.cancel(app)
                OpsNotify.cancel(app)
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
                lastPrefs = prefs
                lastPartOn = false
                state.value = hidden(prefs, "设备监控已关闭")
            }
            return
        }
        val settings = readSettings(app)
        val authorized = settings != null && isAuthorized(settings)
        val account = if (authorized) accountKey(settings!!) else null
        if (!prefs.enabled) {
            synchronized(lock) {
                cancelActiveRefreshLocked()
                OpsScheduler.cancel(app)
                OpsNotify.cancel(app)
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
                lastPrefs = prefs
                lastAuthorized = authorized
                lastPartOn = true
                lastAccount = account
                state.value = hidden(prefs, "巡检已关闭，开启后查看")
            }
            return
        }
        if (!authorized || account == null || settings == null) {
            synchronized(lock) {
                authGeneration++
                cancelActiveRefreshLocked()
                OpsScheduler.cancel(app)
                OpsNotify.cancel(app)
                OpsVault(app).clear()
                baseSummary = null
                baseFetchedWall = 0L
                loadedAccount = null
                lastPrefs = prefs
                lastAuthorized = false
                lastPartOn = true
                lastAccount = null
                state.value = hidden(prefs, unauthorizedMessage(settings))
            }
            return
        }
        val accountId = account ?: return
        var token = 0L
        var started: Job? = null
        synchronized(lock) {
            if (revokedAccount != null && revokedAccount != accountId) revokedAccount = null
            cancelActiveRefreshLocked()
            token = refreshToken
            lastPrefs = prefs
            lastAuthorized = true
            lastPartOn = true
            lastAccount = accountId
            if (loadedAccount != accountId || state.value.summary == null) {
                state.value = loadCachedViewLocked(app, accountId, prefs)
            }
            state.value = state.value.copy(prefs = prefs, loading = true, message = null)
            val job = scope.launch { runRefresh(app, accountId, token) }
            activeRefresh = job
            started = job
        }
        val job = started ?: return
        try {
            job.join()
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (activeRefresh === job) {
                    activeRefresh = null
                    refreshToken++
                    if (state.value.loading) state.value = state.value.copy(loading = false)
                }
            }
            job.cancel()
            throw e
        } finally {
            synchronized(lock) {
                if (activeRefresh === job) activeRefresh = null
            }
        }
    }

    private suspend fun fetchEvents(app: Context, startAfter: Long): List<OpsEvent> {
        val result = ArrayList<OpsEvent>()
        var after = startAfter
        var pages = 0
        while (pages < OpsPolicy.EVENT_PAGE_CAP) {
            val raw = OpsClient.get("/ops/v1/events/$after", "events")
            val page = OpsProtocol.parseEventsPage(raw, after)
            result += page.events
            if (!page.more) break
            if (page.events.isEmpty()) break
            after = page.events.last().seq
            pages++
        }
        return result
    }

    private suspend fun runRefresh(
        app: Context,
        account: String,
        token: Long,
    ) {
        try {
            val cacheBefore = synchronized(lock) {
                if (token != refreshToken) return
                OpsCache(OpsVault(app)).load(account) ?: OpsCacheData()
            }
            val firstSync = !cacheBefore.eventState.initialized
            val summaryRaw = OpsClient.get("/ops/v1/summary", "summary")
            val summary = OpsProtocol.parseSummary(summaryRaw)
            val nextEventState: OpsEventState
            if (firstSync) {
                nextEventState = initialEventState(summary)
            } else {
                val events = fetchEvents(app, cacheBefore.eventState.cursor)
                nextEventState = cacheBefore.eventState.applyEvents(events)
            }

            val settingsNow = readSettings(app)
            val prefsNow = OpsPrefsStore.read(app)
            val allowedNow = synchronized(lock) { token == refreshToken } &&
                Part.DEVICES.enabled(app) &&
                prefsNow.enabled &&
                settingsNow != null &&
                isAuthorized(settingsNow) &&
                accountKey(settingsNow) == account
            if (!allowedNow) {
                synchronized(lock) {
                    if (token == refreshToken) {
                        state.value = state.value.copy(loading = false)
                        if (Part.DEVICES.enabled(app)) {
                            val hiddenView = when {
                                !prefsNow.enabled -> hidden(prefsNow, "巡检已关闭，开启后查看")
                                settingsNow == null || !isAuthorized(settingsNow) ->
                                    hidden(prefsNow, unauthorizedMessage(settingsNow))
                                else -> hidden(prefsNow, "账号已切换，请重新打开巡检")
                            }
                            state.value = hiddenView
                        }
                    }
                }
                return
            }

            val wall = wallNow()
            synchronized(lock) {
                if (token != refreshToken) return
                val latestCache = OpsCache(OpsVault(app)).load(account) ?: OpsCacheData()
                var eventState = nextEventState
                var cacheData = OpsCacheData(
                    summaryRaw = summaryRaw,
                    fetchedAtWall = wall,
                    histories = latestCache.histories,
                    eventState = eventState,
                )
                OpsCache(OpsVault(app)).save(account, cacheData)
                baseSummary = summary
                baseFetchedWall = wall
                loadedAccount = account
                state.value = OpsView(
                    prefs = prefsNow,
                    summary = OpsPolicy.effectiveSummary(summary, 0L),
                    loading = false,
                    message = null,
                    cached = false,
                )

                if (!firstSync) {
                    val zone = ZoneId.systemDefault()
                    val quiet = OpsPolicy.silentAt(prefsNow, wall, zone)
                    val expectedOffline = OpsPolicy.expectedOfflineAt(prefsNow, wall, zone)
                    val blocked = OpsNotify.block(app, prefsNow.faultHigh)
                    val allowed = blocked == null
                    if (!allowed) OpsNotify.cancel(app)
                    val canDeliver = !quiet && allowed
                    val plan = planNotice(
                        state = eventState,
                        prefs = prefsNow,
                        nowWall = wall,
                        canDeliver = canDeliver,
                        quiet = quiet,
                        expectedOffline = expectedOffline,
                    )
                    var finalState = plan.state
                    val posted = when (plan.action) {
                        OpsNoticeAction.POST_OPEN -> OpsNotify.postOpen(app, prefsNow.faultHigh)
                        OpsNoticeAction.POST_RECOVERY -> OpsNotify.postRecovery(app)
                        OpsNoticeAction.CANCEL -> {
                            OpsNotify.cancel(app)
                            true
                        }
                        OpsNoticeAction.NONE -> true
                    }
                    val dataAt = summary.latest?.checked ?: summary.now
                    val activeCount = eventState.active.size
                    val recoveredCount = eventState.recovered.size
                    val repeating = plan.action == OpsNoticeAction.POST_OPEN &&
                        eventState.notified.isNotEmpty() &&
                        eventState.active.any { (key, event) -> eventState.notified[key] == event.seq }
                    val failure = when {
                        !prefsNow.notify -> AlertOutcome.SKIPPED_DISABLED to "巡检通知已关闭"
                        quiet -> AlertOutcome.SKIPPED_QUIET to
                            "静默时段 ${minuteLabel(prefsNow.quietStart)}–${minuteLabel(prefsNow.quietEnd)}，暂缓提醒"
                        blocked != null -> blocked.outcome to blocked.detail
                        else -> AlertOutcome.FAILED to "系统通知调用失败"
                    }
                    when (plan.action) {
                        OpsNoticeAction.POST_OPEN -> {
                            val source = if (repeating) "服务器巡检 · 重复故障" else "服务器巡检 · 新故障"
                            val detail = if (repeating)
                                "持续故障 $activeCount 项；重复提醒间隔 ${prefsNow.repeatMin} 分钟"
                            else "检测到 $activeCount 项未恢复"
                            if (posted) {
                                recordAlert(
                                    app, account, source, AlertOutcome.SUBMITTED,
                                    "$detail；已提交系统通知", dataAt, wall,
                                )
                            } else {
                                recordAlert(
                                    app, account, source, failure.first,
                                    "$detail；${failure.second}", dataAt, wall,
                                )
                            }
                        }
                        OpsNoticeAction.POST_RECOVERY -> {
                            val detail = "近期恢复 $recoveredCount 项"
                            if (posted) {
                                recordAlert(
                                    app, account, "服务器巡检 · 恢复提醒", AlertOutcome.SUBMITTED,
                                    "$detail；已提交系统通知", dataAt, wall,
                                )
                            } else {
                                recordAlert(
                                    app, account, "服务器巡检 · 恢复提醒", failure.first,
                                    "$detail；${failure.second}", dataAt, wall,
                                )
                            }
                        }
                        OpsNoticeAction.NONE -> {
                            val suppressed = when {
                                activeCount == 0 && recoveredCount == 0 -> null
                                !prefsNow.notify -> AlertOutcome.SKIPPED_DISABLED to
                                    "巡检通知已关闭；$activeCount 项未恢复未提醒"
                                quiet -> AlertOutcome.SKIPPED_QUIET to
                                    "静默时段 ${minuteLabel(prefsNow.quietStart)}–${minuteLabel(prefsNow.quietEnd)}；" +
                                    "$activeCount 项未恢复暂缓提醒"
                                blocked != null -> blocked.outcome to
                                    "${blocked.detail}；$activeCount 项未恢复未投递"
                                expectedOffline && eventState.active.values.any { it.code == "stale" } ->
                                    AlertOutcome.SKIPPED_EXPECTED_OFFLINE to "预期离线时段暂缓 stale 提醒"
                                activeCount > 0 && eventState.notified.isNotEmpty() ->
                                    AlertOutcome.SKIPPED_REPEAT to if (prefsNow.repeatMin == 0)
                                        "重复提醒设为只提醒一次；$activeCount 项持续故障未再次提醒"
                                    else
                                        "重复提醒间隔 ${prefsNow.repeatMin} 分钟未到；$activeCount 项持续故障未再次提醒"
                                else -> null
                            }
                            if (suppressed != null) {
                                recordAlert(
                                    app, account, "服务器巡检 · 提醒暂缓", suppressed.first,
                                    suppressed.second, dataAt, wall,
                                )
                            }
                        }
                        OpsNoticeAction.CANCEL -> Unit
                    }
                    if (
                        !posted &&
                            (plan.action == OpsNoticeAction.POST_OPEN ||
                                plan.action == OpsNoticeAction.POST_RECOVERY)
                    ) {
                        finalState = planNotice(
                            state = eventState,
                            prefs = prefsNow,
                            nowWall = wall,
                            canDeliver = false,
                            quiet = quiet,
                            expectedOffline = expectedOffline,
                        ).state
                    }
                    if (finalState != eventState) {
                        eventState = finalState
                        cacheData = cacheData.copy(eventState = eventState)
                        OpsCache(OpsVault(app)).save(account, cacheData)
                    }
                } else {
                    val active = nextEventState.active.size
                    val recovered = nextEventState.recovered.size
                    if (active > 0 || recovered > 0) {
                        recordAlert(
                            app, account, "服务器巡检 · 首次同步", AlertOutcome.SKIPPED_FIRST_SYNC,
                            "首次同步已建立基准（$active 项未恢复，$recovered 项近期恢复），不补发历史提醒",
                            summary.latest?.checked ?: summary.now, wall,
                        )
                    }
                }
                OpsNotify.redraw(app)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: OpsAuthException) {
            val prefsNow = OpsPrefsStore.read(app)
            synchronized(lock) {
                if (token != refreshToken) return
                clearRevokedAuthLocked(app, prefsNow, account)
            }
            return
        } catch (_: Exception) {
            val settingsNow = readSettings(app)
            val prefsNow = OpsPrefsStore.read(app)
            val partOn = Part.DEVICES.enabled(app)
            synchronized(lock) {
                if (token != refreshToken) return
                val authorized = settingsNow != null && isAuthorized(settingsNow)
                val accountNow = if (authorized) accountKey(settingsNow!!) else null
                if (!partOn || !prefsNow.enabled || !authorized) {
                    state.value = hidden(
                        prefsNow,
                        when {
                            !partOn -> "设备监控已关闭"
                            !prefsNow.enabled -> "巡检已关闭，开启后查看"
                            else -> unauthorizedMessage(settingsNow)
                        },
                    )
                    OpsNotify.redraw(app)
                    return
                }
                if (accountNow != account) {
                    state.value = hidden(prefsNow, "账号已切换，请重新打开巡检")
                    OpsNotify.redraw(app)
                    return
                }
                if (baseSummary == null || loadedAccount != account) {
                    val cachedView = loadCachedViewLocked(app, account, prefsNow)
                    val hasSummary = cachedView.summary != null
                    state.value = cachedView.copy(
                        loading = false,
                        message = if (hasSummary) {
                            "暂时无法更新巡检数据，已显示上次缓存"
                        } else {
                            "暂时无法更新巡检数据，请稍后重试"
                        },
                        cached = hasSummary,
                    )
                } else {
                    val elapsed = (wallNow() - baseFetchedWall).coerceAtLeast(0L)
                    val summary = baseSummary?.let { OpsPolicy.effectiveSummary(it, elapsed) }
                    state.value = OpsView(
                        prefs = prefsNow,
                        summary = summary,
                        loading = false,
                        message = if (summary != null) {
                            "暂时无法更新巡检数据，已显示上次缓存"
                        } else {
                            "暂时无法更新巡检数据，请稍后重试"
                        },
                        cached = summary != null,
                    )
                }
                OpsNotify.redraw(app)
            }
        }
    }

    suspend fun history(context: Context, id: String): List<OpsPoint> {
        if (id !in OpsPolicy.HOSTS) return emptyList()
        val app = context.applicationContext
        return withContext(Dispatchers.IO) {
            if (!Part.DEVICES.enabled(app)) return@withContext emptyList()
            val prefs = OpsPrefsStore.read(app)
            if (!prefs.enabled) return@withContext emptyList()
            val settings = readSettings(app) ?: return@withContext emptyList()
            if (!isAuthorized(settings)) return@withContext emptyList()
            val account = accountKey(settings) ?: return@withContext emptyList()
            val generation = synchronized(lock) { authGeneration }
            try {
                val raw = OpsClient.get("/ops/v1/history/$id", "history-$id")
                val page = OpsProtocol.parseHistory(raw, id)
                val points = OpsPolicy.trimHistory(page.points, page.now)
                val settingsAfter = SettingsRepository(app).current()
                val prefsAfter = OpsPrefsStore.read(app)
                if (
                    !Part.DEVICES.enabled(app) ||
                        !prefsAfter.enabled ||
                        !isAuthorized(settingsAfter) ||
                        accountKey(settingsAfter) != account
                ) {
                    return@withContext emptyList()
                }
                val saved = synchronized(lock) {
                    if (
                        !isAuthorized(settingsAfter) ||
                            accountKey(settingsAfter) != account ||
                            generation != authGeneration
                    ) {
                        false
                    } else {
                        val vault = OpsVault(app)
                        val cache = OpsCache(vault).load(account) ?: OpsCacheData()
                        OpsCache(vault).save(
                            account,
                            cache.copy(histories = cache.histories + (id to raw)),
                        )
                        true
                    }
                }
                if (!saved) return@withContext emptyList()
                points
            } catch (e: CancellationException) {
                throw e
            } catch (_: OpsAuthException) {
                val prefsNow = OpsPrefsStore.read(app)
                synchronized(lock) {
                    cancelActiveRefreshLocked()
                    clearRevokedAuthLocked(app, prefsNow, account)
                }
                return@withContext emptyList()
            } catch (_: Exception) {
                if (!Part.DEVICES.enabled(app)) return@withContext emptyList()
                val prefsNow = OpsPrefsStore.read(app)
                if (!prefsNow.enabled) return@withContext emptyList()
                val settingsNow = readSettings(app) ?: return@withContext emptyList()
                if (!isAuthorized(settingsNow) || accountKey(settingsNow) != account) {
                    return@withContext emptyList()
                }
                val cached = synchronized(lock) {
                    if (generation != authGeneration) return@synchronized null
                    val cache = OpsCache(OpsVault(app)).load(account) ?: return@synchronized null
                    val raw = cache.histories[id] ?: return@synchronized null
                    val page = try {
                        OpsProtocol.parseHistory(raw, id)
                    } catch (_: Exception) {
                        return@synchronized null
                    }
                    OpsPolicy.trimHistory(page.points, page.now)
                }
                cached ?: emptyList()
            }
        }
    }

    /** Lifecycle hook for Part.DEVICES toggles; keeps encrypted cache but drops active work/notices. */
    suspend fun onModuleChanged(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        try {
            withContext(Dispatchers.IO) {
                val prefs = OpsPrefsStore.read(app)
                val settings = readSettings(app)
                val authorized = settings != null && isAuthorized(settings)
                val account = if (authorized) accountKey(settings!!) else null
                synchronized(lock) {
                    if (account != null && revokedAccount != null && revokedAccount != account) {
                        revokedAccount = null
                    }
                    lastPrefs = prefs
                    lastAuthorized = authorized
                    lastPartOn = enabled
                    lastAccount = account
                    cancelActiveRefreshLocked()
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    if (!enabled) {
                        OpsScheduler.cancel(app)
                        OpsNotify.cancel(app)
                        resetNoticeCacheLocked(app, account)
                        state.value = hidden(prefs, "设备监控已关闭")
                    } else if (authorized && prefs.enabled) {
                        state.value = loadCachedViewLocked(app, account!!, prefs)
                        val hasBackground = OpsScheduler.backgroundNeeded(app, prefs)
                        if (hasBackground) {
                            OpsScheduler.reconcile(app, prefs, replace = false)
                            lastWorkKey = "$account|${prefs.enabled}|${prefs.intervalMin}|true"
                        } else {
                            OpsScheduler.cancel(app)
                            lastWorkKey = "$account|${prefs.enabled}|${prefs.intervalMin}|false"
                        }
                    } else if (authorized) {
                        OpsScheduler.cancel(app)
                        state.value = hidden(prefs, "巡检已关闭，开启后查看")
                    } else {
                        OpsScheduler.cancel(app)
                        state.value = hidden(prefs, unauthorizedMessage(settings))
                    }
                    OpsNotify.redraw(app)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    /** Lifecycle hook for authorization/unpair; wipes account cache/events and queued work. */
    suspend fun onAuthorizationChanged(context: Context, granted: Boolean) {
        val app = context.applicationContext
        try {
            withContext(Dispatchers.IO) {
                val prefs = OpsPrefsStore.read(app)
                val settings = readSettings(app)
                val partOn = Part.DEVICES.enabled(app)
                synchronized(lock) {
                    revokedAccount = null
                    val authorized = granted && settings != null && baseAuthorized(settings)
                    val account = if (authorized) accountKeyOf(settings!!) else null
                    authGeneration++
                    lastPrefs = prefs
                    lastAuthorized = authorized
                    lastPartOn = partOn
                    lastAccount = account
                    cancelActiveRefreshLocked()
                    OpsNotify.cancel(app)
                    OpsScheduler.cancel(app)
                    OpsVault(app).clear()
                    baseSummary = null
                    baseFetchedWall = 0L
                    loadedAccount = null
                    lastWorkKey = null
                    when {
                        !authorized -> state.value = hidden(prefs, unauthorizedMessage(settings))
                        !partOn -> state.value = hidden(prefs, "设备监控已关闭")
                        !prefs.enabled -> state.value = hidden(prefs, "巡检已关闭，开启后查看")
                        else -> {
                            state.value = OpsView(
                                prefs = prefs,
                                loading = false,
                                message = "尚未同步巡检数据",
                            )
                            OpsScheduler.reconcile(app, prefs, replace = false)
                        }
                    }
                    OpsNotify.redraw(app)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    /** Called from RefreshPlan's device lifecycle to restore missing periodic work on app start. */
    fun onDevicePlanScheduled(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (planPulseJob?.isActive == true) return
            planPulseJob = scope.launch {
                try {
                    val prefs = OpsPrefsStore.read(app)
                    val settings = readSettings(app)
                    val authorized = settings != null && isAuthorized(settings)
                    val partOn = Part.DEVICES.enabled(app)
                    if (!prefs.enabled || !partOn || !authorized) {
                        synchronized(lock) {
                            if (lastWorkKey != "cancelled") {
                                OpsScheduler.cancel(app)
                                lastWorkKey = "cancelled"
                            }
                        }
                        return@launch
                    }
                    val account = accountKey(settings!!)
                    synchronized(lock) {
                        OpsScheduler.reconcile(app, prefs, replace = false)
                        lastPrefs = prefs
                        lastAuthorized = true
                        lastPartOn = true
                        lastAccount = account
                        lastWorkKey = "$account|${prefs.enabled}|${prefs.intervalMin}|" +
                            OpsScheduler.backgroundNeeded(app, prefs)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
        }
    }
}
