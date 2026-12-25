package site.litzs.pulse.sync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import site.litzs.pulse.MainActivity
import site.litzs.pulse.data.MusicRoutes
import site.litzs.pulse.data.NasAccess
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.interests.InterestVault

internal class SyncStatus(
    val message: String = "",
    val queued: Int = 0,
    val last: Long = 0L,
    val report: SyncReport? = null,
)

internal fun syncMessage(error: Exception): String = when (error) {
    is SyncFault -> error.hint
    is SyncScopeChanged -> "账号、模块或内容已变化，请核对同步范围。"
    is java.io.IOException -> "暂时无法联系同步服务。"
    is java.security.GeneralSecurityException -> "无法验证密钥或密文，未覆盖本地内容。"
    else -> "无法核对同步资料，请检查本机存储、数据和服务版本。"
}

/** Remember the off edge even across a fast off/on, a paused worker or a
 * process restart. Only a fresh approval can clear this local veto. */
internal class RecordingGrant(
    private val prefs: SharedPreferences,
    private val changed: () -> Unit,
) : SharedPreferences.OnSharedPreferenceChangeListener {
    private val veto = "sync.history.revoked"
    val revoked get() = !prefs.getBoolean("record", true) || prefs.getBoolean(veto, false)

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        if (key != null && key != "record") return
        if (key == null || !prefs.getBoolean("record", true)) prefs.edit().putBoolean(veto, true).apply()
        changed()
    }

    fun approve(account: SyncAccount) {
        if (!prefs.getBoolean("record", true)) throw SyncScopeChanged("history")
        if (!prefs.getBoolean(veto, false)) return
        // A stale settings page cannot resume the old grant.
        if ("history" in account.grants) throw SyncScopeChanged("history")
        prefs.edit().remove(veto).apply()
    }
}

internal suspend fun SyncAccount.reviewGrants(
    source: SyncSource, recording: RecordingGrant, denied: String? = null,
): SyncAccount {
    val valid = grants.filter { (kind, granted) ->
        allowsServer(kind) && kind != denied && (kind != "history" || !recording.revoked) &&
            (!running || source.scope(kind) == granted)
    }
    return if (valid == grants) this else withAccess(valid, running)
}

internal object SyncRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val latest = MutableStateFlow(SyncStatus())
    private val configChanged = MutableStateFlow(0L)
    val status = latest.asStateFlow()
    val revision = configChanged.asStateFlow()
    private var foreground: Context? = null
    private var worker: Job? = null
    private var editing = 0
    // SharedPreferences holds listeners weakly. Keep this one for the app lifetime.
    private lateinit var recording: RecordingGrant

    fun install(app: Application) {
        val prefs = MusicRoutes.prefs(app)
        recording = RecordingGrant(prefs) {
            restart()
            configChanged.update { it + 1L }
        }
        prefs.registerOnSharedPreferenceChangeListener(recording)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity is MainActivity) onVisibility(app)
            }
            override fun onActivityPaused(activity: Activity) {
                if (activity is MainActivity) onVisibility(null)
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    @Synchronized
    private fun onVisibility(context: Context?) {
        foreground = context
        restart()
    }

    @Synchronized
    private fun restart() {
        worker?.cancel()
        worker = null
        latest.value = SyncStatus()
        val app = foreground ?: return
        if (editing > 0) return
        worker = scope.launchWorker(app)
    }

    private fun CoroutineScope.launchWorker(app: Context) = launch {
        combine(
            Part.revision, RssRequests.reading.generation, NasAccess.changes, InterestVault.spaceRevision,
        ) { _, _, _, _ -> Unit }.collectLatest {
            mutex.withLock {
                latest.value = SyncStatus()
                try {
                    run(app)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    latest.value = SyncStatus(syncMessage(failure))
                }
            }
        }
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, "sync-journal-v1.sqlite")

    private suspend fun run(app: Context) {
        val store = SyncAccountStore(app)
        var account = store.load() ?: return
        val source = SyncMapping(app)
        suspend fun review(denied: String? = null): Boolean {
            val next = account.reviewGrants(source, recording, denied)
            if (next === account) return false
            currentCoroutineContext().ensureActive()
            account = next
            store.save(account)
            configChanged.update { it + 1L }
            latest.value = SyncStatus("已撤销不可用内容的同步授权，恢复后请重新勾选。")
            return true
        }
        review()
        if (!account.running) return
        SyncJournal(file(app)).use { db ->
            var engine = SyncEngine(account, source, db)
            var retry = 5L
            var pull = true
            var last = 0L
            var queued = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    val report = engine.step(pull) { queued = it }
                    currentCoroutineContext().ensureActive()
                    last = System.currentTimeMillis()
                    queued = report.queued
                    latest.value = SyncStatus(
                        if (report.more) "正在补齐变化" else "前台自动同步中",
                        queued, last, report,
                    )
                    retry = 5
                    if (report.more) {
                        pull = true
                        delay(250)
                    } else {
                        pull = engine.waitForChanges()
                        if (pull) delay(200)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    // A mapper can also detect a changed scope inside its own
                    // transaction and fail a check before the next engine guard.
                    if ((failure is SyncScopeChanged || failure is IllegalStateException) &&
                        review((failure as? SyncScopeChanged)?.kind)) {
                        if (!account.running) return
                        engine = SyncEngine(account, source, db)
                        retry = 5L
                        queued = 0
                        pull = true
                        continue
                    }
                    val stop = failure !is java.io.IOException && (failure !is SyncFault || failure.stop)
                    if (stop) {
                        store.save(account.withAccess(account.grants, false))
                        configChanged.update { it + 1L }
                        latest.value = SyncStatus(syncMessage(failure), queued, last)
                        return
                    }
                    latest.value = SyncStatus(syncMessage(failure) + " $retry 秒后重试。", queued, last)
                    delay(retry * 1_000)
                    retry = (retry * 2).coerceAtMost(60)
                    pull = true
                }
            }
        }
    }

    private suspend fun <T> edit(block: suspend () -> T): T {
        synchronized(this) {
            editing++
            restart()
        }
        return try {
            withContext(Dispatchers.IO) { mutex.withLock { block() } }
        } finally {
            synchronized(this) {
                editing--
                configChanged.update { it + 1L }
                restart()
            }
        }
    }

    private fun checkSession(context: Context, expected: SyncAccount): SyncAccount {
        val current = SyncAccountStore(context).load()
        if (current == null || current.device != expected.device || current.vault != expected.vault)
            throw SyncScopeChanged()
        return current
    }

    suspend fun join(
        context: Context,
        address: String,
        code: String,
        supplied: String,
        grants: Set<String> = emptySet(),
    ) = edit {
        val store = SyncAccountStore(context)
        check(store.load() == null)
        val recovery = store.staged()
        if (recovery != null && recovery.endpoint != syncAddress(address))
            throw SyncFault("请先保管并清除上次中断配对的密钥。")
        val key = when {
            code.startsWith("O-") -> store.prepare(address)
            code.startsWith("R-") && supplied.isBlank() ->
                recovery?.secret ?: throw SyncFault("恢复此空间需要原来的密钥。")
            else -> supplied
        }
        if (recovery != null && key != recovery.secret)
            throw SyncFault("原密钥与输入不一致，请先保管并清除上次中断配对的密钥。")
        val account = SyncPairing.join(address, code, key, grants)
        store.save(account)
        store.clearStaged()
    }

    suspend fun clearStaged(context: Context, expected: StagedKey) = edit {
        val store = SyncAccountStore(context)
        check(store.load() == null && store.staged()?.secret == expected.secret)
        store.clearStaged()
    }

    suspend fun permissions(context: Context, expected: SyncAccount, selected: Map<String, String>, run: Boolean) = edit {
        val account = checkSession(context, expected)
        if (account.serverGrants != expected.serverGrants ||
            account.grants != expected.grants || account.running != expected.running
        ) throw SyncScopeChanged()
        if (selected.keys.any { !account.allowsServer(it) }) throw SyncScopeChanged()
        if (run) {
            val source = SyncMapping(context)
            for ((kind, approved) in selected) {
                if (source.scope(kind) != approved) throw SyncScopeChanged()
            }
            if ("history" in selected) recording.approve(account)
        }
        SyncAccountStore(context).save(account.withAccess(selected, run))
    }

    /** Re-read this device's current grants before trusting a stale daily selection. */
    suspend fun refreshGrants(context: Context, expected: SyncAccount): SyncAccount = edit {
        val account = checkSession(context, expected)
        if (account.serverGrants != expected.serverGrants) throw SyncScopeChanged()
        val self = SyncPairing.selfDevice(account)
        val nextServer = if (self.legacy) null else self.grants
        val filtered = account.grants.filterKeys { kind ->
            nextServer?.contains(kind) ?: true
        }
        val next = account.withAccess(filtered, account.running && filtered.isNotEmpty())
            .withServerGrants(nextServer)
        if (next.serverGrants != account.serverGrants ||
            next.grants != account.grants || next.running != account.running
        ) {
            SyncAccountStore(context).save(next)
        }
        next
    }

    suspend fun recover(
        context: Context,
        expected: SyncAccount,
        code: String,
        grants: Set<String> = emptySet(),
    ) = edit {
        val previous = checkSession(context, expected)
        require(!code.startsWith("O-"))
        val current = SyncPairing.join(previous.endpoint, code, previous.secret, grants)
        if (previous.vault != current.vault || previous.device == current.device)
            throw SyncFault("空间与原连接不符，未替换本机连接。")
        val cipher = SyncCipher(current.secret)
        SyncJournal(file(context)).use { db ->
            db.transaction {
                for ((kind, scope) in previous.grants) {
                    db.rebase(
                        cipher.namespace(previous.vault, kind, previous.device + "\n" + scope),
                        cipher.namespace(current.vault, kind, current.device + "\n" + scope),
                    )
                }
            }
        }
        SyncAccountStore(context).save(current)
    }

    suspend fun choose(context: Context, expected: SyncAccount, issue: SyncIssue, localWins: Boolean) = edit {
        val account = checkSession(context, expected)
        if (issue.kind == "history" && recording.revoked) throw SyncScopeChanged("history")
        SyncJournal(file(context)).use { db ->
            SyncEngine(account, SyncMapping(context), db).choose(issue, localWins)
        }
    }

    suspend fun disconnect(context: Context, expected: SyncAccount, revoke: Boolean) = edit {
        val account = checkSession(context, expected)
        if (revoke) SyncPairing.revoke(account, account.device)
        val store = SyncAccountStore(context)
        store.save(null)
        store.clearStaged()
        val journal = file(context)
        if (journal.exists()) check(SQLiteDatabase.deleteDatabase(journal))
    }
}
