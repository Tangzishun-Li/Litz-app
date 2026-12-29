package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import site.litzs.pulse.widget.QuotaRefreshWorker
import site.litzs.pulse.widget.RefreshPlan

/** Shared by manual, foreground and scheduled refreshes. Only a deliberate start requests a reading. */
internal object QuotaAlerts {
    private val evaluation = Mutex()
    private val gate = Any()
    private val changes = MutableStateFlow(0)
    val revision = changes.asStateFlow()

    fun enabled(context: Context) = QuotaWatchStore(context.applicationContext).enabled

    fun hasDaily(context: Context): Boolean = Part.AI.enabled(context) &&
        QuotaWatchStore(context.applicationContext).read().values.any { it.daily != null && !it.paused }

    fun notificationBlock(context: Context): String? = QuotaNotice.blocked(context)?.detail

    fun ensureChannel(context: Context) = QuotaNotice.ensureChannel(context)

    // Preserve the pre-account preference API for upgrades and explicit legacy resets.
    fun prefs(context: Context): QuotaAlertPrefs = QuotaWatchStore(context.applicationContext).defaults

    fun save(context: Context, next: QuotaAlertPrefs) {
        val app = context.applicationContext
        synchronized(gate) {
            QuotaWatchStore(app).reset(validateQuotaAlertPrefs(next))
            clearNotices(app)
            changes.value++
        }
    }

    fun onModuleChanged(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        if (!enabled) QuotaRefreshWorker.stopBaselines()
        synchronized(gate) {
            if (!enabled) {
                clearNotices(app)
                val store = QuotaWatchStore(app)
                val now = System.currentTimeMillis() / 1000
                // Keep goals and completed watches. Never charge the gap while the module is off.
                if (store.defaults.enabled) {
                    store.reset(store.defaults)
                } else if (store.configured) {
                    val watches = store.read().mapValues { it.value.pause(now) }
                    store.write(watches, store.enabled)
                }
            }
            changes.value++
        }
    }

    fun onAuthorizationChanged(context: Context) {
        val app = context.applicationContext
        QuotaRefreshWorker.stopBaselines()
        synchronized(gate) {
            val store = QuotaWatchStore(app)
            // Measurements use whole seconds. A reading from the same second may predate rebinding.
            store.reset(store.defaults.copy(enabled = false), System.currentTimeMillis() / 1000 + 1L)
            clearNotices(app)
            changes.value++
        }
    }

    private fun clearNotices(app: Context) {
        runCatching { dismissChannel(app, QUOTA_ALERT_CHANNEL) }
        QuotaNotice.cancelLegacy(app)
    }

    suspend fun editor(context: Context): Pair<List<QuotaAlertAccount>, List<AlertRecord>>? =
        session(context) { accounts() to records() }

    suspend fun accounts(context: Context): List<QuotaAlertAccount> =
        session(context) { accounts() }.orEmpty()

    suspend fun saveAccount(
        context: Context,
        account: QuotaAlertAccount,
        restartTask: Boolean = false,
    ): String = checkNotNull(session(context, reschedule = false) { save(account, restartTask) }) {
        "账号已改变，请重新选择"
    }

    suspend fun records(context: Context): List<AlertRecord> =
        if (QuotaWatchStore(context.applicationContext).configured) session(context) { records() }.orEmpty()
        else emptyList()

    /**
     * A deliberate start may take one sample even on a manual plan. Only the selected provider
     * or its linked document is read. Revalidate on entering its lock, after any older request.
     */
    suspend fun refreshBaseline(
        context: Context,
        key: String,
        version: String,
        explicitStart: Boolean,
    ): QuotaBaseline {
        val app = context.applicationContext
        suspend fun status(retry: Boolean = false): QuotaBaseline {
            session(app) { baseline(key, version, retry) }?.let { return it }
            if (!Part.AI.enabled(app) || SettingsRepository(app).quotaScope().pairing == null ||
                QuotaWatchStore(app).read()[key]?.captureVersion != version) return QuotaBaseline.Retired
            return QuotaBaseline.Retry
        }
        val target = status(explicitStart)
        if (target !is QuotaBaseline.Read) return target
        val needed: suspend () -> Boolean = { status() is QuotaBaseline.Read }
        if (target.provider == null) QuotaDocument(app).refresh(needed)
        else QuotaService(app, Seoul::readQuotaBaseline).refreshForAlert(target.provider, needed)
        return when (val after = status()) {
            is QuotaBaseline.Read -> QuotaBaseline.Retry
            else -> after
        }
    }

    // Even if the visible subscriptions are changing, retire only this still-pending request.
    suspend fun baselineFailed(context: Context, key: String, version: String): Unit =
        withContext(Dispatchers.IO) {
            synchronized(gate) {
                val store = QuotaWatchStore(context.applicationContext)
                val watches = store.read()
                val watch = watches[key] ?: return@synchronized
                if (watch.captureVersion != version || watch.captureSince == 0L || watch.paused) return@synchronized
                val updated = watches + (key to watch.copy(captureFailed = true))
                if (store.write(updated, store.enabled)) changes.value++
            }
        }

    /** Retry undelivered goals after an Android permission change without fetching any data. */
    suspend fun retryPending(context: Context) {
        if (enabled(context) && notificationBlock(context) == null) session(context) { evaluate(pendingOnly = true) }
    }

    suspend fun evaluate(context: Context) {
        val app = context.applicationContext
        if (!QuotaWatchStore(app).configured || !Part.AI.enabled(app)) return
        try {
            session(app) { evaluate() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Notification failure must not turn a successful quota fetch into a provider failure.
        }
    }

    /**
     * Suspendable reads never hold the synchronous revocation gate. Re-check the binding,
     * provider credentials, failed reads, visibility and module revision before committing.
     */
    private suspend fun <T> session(
        context: Context,
        reschedule: Boolean = true,
        action: QuotaAlertSession.() -> T,
    ): T? =
        withContext(Dispatchers.IO) {
            evaluation.withLock {
                val app = context.applicationContext
                val version = changes.value
                val binding = ServiceProfile.bindingRevision.value
                if (!Part.AI.enabled(app)) return@withLock null
                val repo = SettingsRepository(app)
                val scope = repo.quotaScope()
                val pairing = scope.pairing ?: return@withLock null
                val settings = repo.current()
                if (settings.localOnly || settings.pairing.quotaAccount() != pairing.quotaAccount() ||
                    settings.fleetAuthEpoch != scope.authEpoch) return@withLock null
                val service = QuotaService(app)
                val connected = service.configured()
                val account = quotaAlertAccountKey(pairing.url, pairing.token, scope.binding, scope.authEpoch)
                val current = repo.current()
                val latest = repo.quotaScope()
                if (!scope.sameAccount(latest.pairing, latest.binding, latest.authEpoch) ||
                    settings.quotaAlertGenerations != current.quotaAlertGenerations ||
                    settings.hiddenSubscriptions != current.hiddenSubscriptions ||
                    settings.subscriptions != current.subscriptions ||
                    settings.quotaDocument != current.quotaDocument ||
                    settings.quotaDocumentEpoch != current.quotaDocumentEpoch ||
                    settings.quotaDocumentRows != current.quotaDocumentRows ||
                    settings.quotaFailures != current.quotaFailures || connected != service.configured()) {
                    return@withLock null
                }
                ensureActive()
                val store = QuotaWatchStore(app)
                val active = store.enabled
                val authorized = {
                    version == changes.value && binding == ServiceProfile.bindingRevision.value &&
                        Part.AI.enabled(app) && scope.moduleRevision == Part.revision.value
                }
                val result = synchronized(gate) {
                    if (!authorized()) return@synchronized null
                    val session = QuotaAlertSession(
                        app, account, settings, connected, store,
                        System.currentTimeMillis() / 1000, authorized,
                    )
                    val value = session.action()
                    if (!authorized()) return@synchronized null
                    if (session.persist()) changes.value++
                    value
                }
                // A completed, hidden or removed watch may have been the only reason to poll.
                if (reschedule && active != store.enabled) RefreshPlan.QUOTA.schedule(app)
                result
            }
        }

    /** Explicit account deletion only. Never remove another account's notification history. */
    internal fun clearAccountHistory(context: Context, account: String) {
        if (account.isNotBlank()) synchronized(gate) {
            AlertRecordStore.clear(context.applicationContext, AlertKind.QUOTA, rawScope = account)
        }
    }
}
