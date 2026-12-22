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
        if (!enabled) cancelAndForget(context)
    }

    fun onAuthorizationChanged(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_AUTH_CHANGED, System.currentTimeMillis() / 1000)
            .apply()
        cancelAndForget(app)
    }

    fun cancelAndForget(context: Context) {
        val app = context.applicationContext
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
                    canDeliver = QuotaNotice.allowed(app),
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
            var next = plan.state
            when (plan.action) {
                QuotaAlertAction.POST_LOW -> {
                    if (!QuotaNotice.postLow(app)) {
                        next = next.copy(noticeState = "none")
                    }
                }
                QuotaAlertAction.POST_RECOVERY -> {
                    if (!QuotaNotice.postRecovery(app)) {
                        next = previous
                    }
                }
                QuotaAlertAction.CLEAR -> {
                    QuotaNotice.cancel(app)
                    next = QuotaAlertState()
                }
                QuotaAlertAction.NONE -> Unit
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
}

private object QuotaNotice {
    private const val TAG = "quota-alerts"
    private const val NOTICE_ID = 9002
    private const val REQUEST_CODE = 606

    fun allowed(context: Context): Boolean {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(QUOTA_ALERT_CHANNEL)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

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
