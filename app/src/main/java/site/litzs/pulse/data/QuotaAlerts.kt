package site.litzs.pulse.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.ui.Destination

/**
 * Optional AI quota low-balance notification. It piggybacks on the existing quota
 * background refresh and keeps only hashed dedupe keys in private preferences.
 */
internal object QuotaAlerts {
    private const val PREFS = "quota_alert_prefs"
    private const val STATE = "quota_alert_state"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_THRESHOLD = "threshold"
    private const val KEY_STATE = "state"
    private const val KEY_AUTH_CHANGED = "auth_changed_at"
    @Volatile private var activeAccount: String? = null

    fun prefs(context: Context): QuotaAlertPrefs {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val threshold =
            prefs.getInt(KEY_THRESHOLD, QUOTA_ALERT_DEFAULT_THRESHOLD)
                .takeIf { it in 1..100 } ?: QUOTA_ALERT_DEFAULT_THRESHOLD
        return QuotaAlertPrefs(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            threshold = threshold,
        )
    }

    fun enabled(context: Context): Boolean = prefs(context).enabled

    fun save(context: Context, next: QuotaAlertPrefs) {
        val valid = validateQuotaAlertPrefs(next)
        val app = context.applicationContext
        val previous = this.prefs(app)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, valid.enabled)
            .putInt(KEY_THRESHOLD, valid.threshold)
            .apply()
        if (!valid.enabled || !previous.enabled || previous.threshold != valid.threshold) {
            cancelAndForget(app)
        }
    }

    fun onModuleChanged(context: Context, enabled: Boolean) {
        if (!enabled) {
            activeAccount = null
            cancelAndForget(context)
        }
    }

    fun onAuthorizationChanged(context: Context) {
        val app = context.applicationContext
        activeAccount = null
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_AUTH_CHANGED, System.currentTimeMillis() / 1000)
            .apply()
        cancelAndForget(app)
    }

    fun cancelAndForget(context: Context) {
        val app = context.applicationContext
        activeAccount = null
        QuotaNotice.cancel(app)
        app.getSharedPreferences(STATE, Context.MODE_PRIVATE).edit()
            .remove(KEY_STATE)
            .apply()
    }

    private val evaluation = Mutex()

    suspend fun evaluate(context: Context) = evaluation.withLock { evaluateOnce(context) }

    private suspend fun evaluateOnce(context: Context) {
        val app = context.applicationContext
        try {
            if (!Part.AI.enabled(app)) {
                cancelAndForget(app)
                return
            }
            val alertPrefs = prefs(app)
            if (!alertPrefs.enabled) {
                cancelAndForget(app)
                return
            }
            val repo = SettingsRepository(app)
            val scope = repo.quotaScope()
            val settings = repo.current()
            val pairing = settings.pairing
            if (settings.localOnly || pairing == null || scope.pairing == null) {
                cancelAndForget(app)
                return
            }
            val account =
                quotaAlertAccountKey(
                    pairingUrl = pairing.url,
                    token = pairing.token,
                    binding = scope.binding,
                    authEpoch = scope.authEpoch,
                )
            var previous = readState(app)
            if (previous.account.isNotEmpty() && previous.account != account) {
                QuotaNotice.cancel(app)
                activeAccount = null
                previous = QuotaAlertState()
            }
            val now = System.currentTimeMillis() / 1000
            val service = QuotaService(app)
            val connected = service.configured()
            val disconnected = AiProvider.entries.filter { it.requiresKey && it !in connected }.map { it.id }
            val scan =
                scanQuotaAlerts(
                    subscriptions = settings.visibleSubscriptions.filterNot {
                        it.id in disconnected && it.source != QUOTA_DOCUMENT_SOURCE
                    },
                    generations = settings.quotaAlertGenerations,
                    failures = settings.quotaFailures,
                    now = now,
                    threshold = alertPrefs.threshold,
                    minMeasuredAt = authChangedAt(app),
                )
            val plan =
                planQuotaAlert(
                    previous = previous,
                    account = account,
                    prefs = alertPrefs,
                    scan = scan,
                    canDeliver = QuotaNotice.blocked(app) == null,
                    moduleEnabled = true,
                )
            val latest = repo.quotaScope()
            if (!scope.sameAccount(latest.pairing, latest.binding, latest.authEpoch) ||
                pairing.quotaAccount() != latest.pairing.quotaAccount() ||
                alertPrefs != prefs(app) || !Part.AI.enabled(app)) return
            val current = repo.current()
            if (settings.quotaAlertGenerations != current.quotaAlertGenerations ||
                settings.visibleSubscriptions != current.visibleSubscriptions ||
                settings.quotaFailures != current.quotaFailures || connected != service.configured()) return
            activeAccount = account
            val blocked = QuotaNotice.blocked(app)
            val dataAt = settings.visibleSubscriptions
                .filterNot { it.id in disconnected && it.source != QUOTA_DOCUMENT_SOURCE }
                .mapNotNull { it.measuredAt }
                .maxOrNull() ?: 0L
            var next = plan.state
            when (plan.action) {
                QuotaAlertAction.POST_LOW -> {
                    if (!QuotaNotice.postLow(app)) {
                        next = next.copy(noticeState = "none")
                        recordQuota(
                            app, account, "AI 额度 · 低余量",
                            blocked?.outcome ?: AlertOutcome.FAILED,
                            blocked?.detail ?: "系统通知调用失败",
                            dataTime = dataAt, attemptTime = now,
                        )
                    } else {
                        recordQuota(
                            app, account, "AI 额度 · 低余量",
                            AlertOutcome.SUBMITTED,
                            "剩余不高于 ${alertPrefs.threshold}% 的额度窗口 ${scan.low.size} 项；已提交系统通知",
                            dataTime = dataAt, attemptTime = now,
                        )
                    }
                }
                QuotaAlertAction.POST_RECOVERY -> {
                    if (!QuotaNotice.postRecovery(app)) {
                        next = previous
                        recordQuota(
                            app, account, "AI 额度 · 恢复提醒",
                            blocked?.outcome ?: AlertOutcome.FAILED,
                            blocked?.detail ?: "系统通知调用失败",
                            dataTime = dataAt, attemptTime = now,
                        )
                    } else {
                        recordQuota(
                            app, account, "AI 额度 · 恢复提醒",
                            AlertOutcome.SUBMITTED,
                            "此前偏低额度已恢复或重置；已提交系统通知",
                            dataTime = dataAt, attemptTime = now,
                        )
                    }
                }
                QuotaAlertAction.CLEAR -> {
                    QuotaNotice.cancel(app)
                    next = QuotaAlertState()
                }
                QuotaAlertAction.NONE -> {
                    val suppressed = when {
                        scan.low.isNotEmpty() && previous.noticeState != "open" && blocked != null ->
                            blocked.outcome to
                                "检测到低余量窗口 ${scan.low.size} 项，但未投递：${blocked.detail}"
                        blocked != null && previous.low.isNotEmpty() ->
                            blocked.outcome to "存在待更新额度提醒，但未投递：${blocked.detail}"
                        previous.noticeState == "open" && scan.low.isEmpty() &&
                            scan.unavailable.isNotEmpty() &&
                            previous.low.any { it.substringBefore(':') in scan.unavailable } ->
                            AlertOutcome.SKIPPED_UNAVAILABLE to
                                "额度读数已过期、同步失败或未授权，无法确认恢复；保留原提醒状态"
                        else -> null
                    }
                    if (suppressed != null) {
                        recordQuota(
                            app, account, "AI 额度 · 提醒未投递",
                            suppressed.first, suppressed.second,
                            dataTime = dataAt, attemptTime = now,
                        )
                    }
                }
            }
            writeState(app, next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private fun authChangedAt(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_AUTH_CHANGED, 0L)

    private fun readState(context: Context): QuotaAlertState {
        val raw =
            context.applicationContext.getSharedPreferences(STATE, Context.MODE_PRIVATE)
                .getString(KEY_STATE, null) ?: return QuotaAlertState()
        return runCatching {
            val json = JSONObject(raw)
            val low = LinkedHashSet<String>()
            val array = json.optJSONArray("low") ?: JSONArray()
            for (i in 0 until array.length()) {
                array.optString(i).takeIf { it.isNotBlank() }?.let(low::add)
            }
            val notice =
                json.optString("notice", "none")
                    .takeIf { it == "none" || it == "open" || it == "recovery" } ?: "none"
            QuotaAlertState(
                account = json.optString("account", ""),
                low = low,
                noticeState = notice,
            )
        }.getOrDefault(QuotaAlertState())
    }

    private fun writeState(context: Context, state: QuotaAlertState) {
        val edit =
            context.applicationContext.getSharedPreferences(STATE, Context.MODE_PRIVATE).edit()
        if (state.account.isEmpty() && state.low.isEmpty() && state.noticeState == "none") {
            edit.remove(KEY_STATE).apply()
            return
        }
        val array = JSONArray()
        state.low.sorted().forEach { array.put(it) }
        val json =
            JSONObject()
                .put("account", state.account)
                .put("low", array)
                .put("notice", state.noticeState)
        edit.putString(KEY_STATE, json.toString()).apply()
    }

    private fun recordQuota(
        app: Context,
        account: String,
        source: String,
        outcome: AlertOutcome,
        detail: String,
        dataTime: Long,
        attemptTime: Long,
    ): AlertRecord? =
        AlertRecordStore.append(
            app, AlertKind.QUOTA, account, source, outcome, detail,
            dataTime = dataTime, attemptTime = attemptTime,
            active = {
                activeAccount == account && Part.AI.enabled(app) && prefs(app).enabled
            },
        )

    suspend fun records(context: Context): List<AlertRecord> {
        val app = context.applicationContext
        if (!Part.AI.enabled(app) || !prefs(app).enabled) return emptyList()
        return try {
            val repo = SettingsRepository(app)
            val scope = repo.quotaScope()
            val settings = repo.current()
            val pairing = settings.pairing
            if (settings.localOnly || pairing == null || scope.pairing == null) return emptyList()
            val account = quotaAlertAccountKey(
                pairingUrl = pairing.url,
                token = pairing.token,
                binding = scope.binding,
                authEpoch = scope.authEpoch,
            )
            AlertRecordStore.read(app, AlertKind.QUOTA, account)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Explicit account deletion only: remove that account's quota history, never all accounts. */
    internal fun clearAccountHistory(context: Context, account: String) {
        if (account.isNotBlank()) {
            AlertRecordStore.clear(context.applicationContext, AlertKind.QUOTA, rawScope = account)
        }
    }
}

private object QuotaNotice {
    data class Block(val outcome: AlertOutcome, val detail: String)

    private const val TAG = "quota-alerts"
    private const val NOTICE_ID = 9002
    private const val REQUEST_CODE = 606

    fun blocked(context: Context): Block? {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) return Block(AlertOutcome.SKIPPED_PERMISSION, "未授予 Litz 系统通知权限")
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return Block(AlertOutcome.FAILED, "系统通知服务不可用")
        if (!manager.areNotificationsEnabled()) {
            return Block(AlertOutcome.SKIPPED_NOTIFICATIONS, "系统设置中关闭了 Litz 的应用通知")
        }
        val channel = manager.getNotificationChannel(QUOTA_ALERT_CHANNEL)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return Block(AlertOutcome.SKIPPED_CHANNEL, "AI 额度提醒渠道已关闭")
        }
        return null
    }

    fun allowed(context: Context): Boolean = blocked(context) == null

    fun postLow(context: Context): Boolean =
        post(context, "AI 额度余量偏低", "有额度周期剩余不足，点按查看详情")

    fun postRecovery(context: Context): Boolean =
        post(context, "AI 额度提醒已恢复", "此前偏低的额度已重新充足或重置，点按查看最新状态")

    private fun post(context: Context, title: String, text: String): Boolean {
        if (!Part.AI.enabled(context) || !allowed(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            manager.createNotificationChannel(
                NotificationChannel(
                    QUOTA_ALERT_CHANNEL,
                    "AI 额度提醒",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "AI 订阅额度低于自定义阈值时提醒；可在系统设置中关闭。"
                }
            )
            val open =
                PendingIntent.getActivity(
                    context,
                    REQUEST_CODE,
                    Intent(context, MainActivity::class.java).setAction(Destination.AI.action),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            val note =
                Notification.Builder(context, QUOTA_ALERT_CHANNEL)
                    .setSmallIcon(R.drawable.ic_notice)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(open)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .build()
            manager.notify(TAG, NOTICE_ID, note)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun cancel(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(TAG, NOTICE_ID)
        } catch (_: Exception) {}
    }
}
