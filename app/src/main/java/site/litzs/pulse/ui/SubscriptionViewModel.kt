package site.litzs.pulse.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONException
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.QuotaWidgetProvider

internal data class SubscriptionTask(
    val busy: Boolean = false,
    val message: String = "",
    val revision: Long = 0,
    val failedProvider: String? = null,
) {
    fun messageFor(settings: SettingsState): String =
        message.takeIf { failedProvider == null || failedProvider in settings.quotaProviderFailures }.orEmpty()

    fun withFailure(detail: String, provider: String?, marked: Boolean): SubscriptionTask =
        copy(
            message = if (provider == null) detail else "同步失败 · $detail",
            failedProvider = provider.takeIf { marked },
        )
}

internal class SubscriptionViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)
    private val document = QuotaDocument(app)
    private val service = QuotaService(app)

    fun connected() = service.configured()

    fun queryCodex() = run(failedProvider = AiProvider.CODEX.id) {
        service.codex()
        repo.setQuotaVisibility(AiProvider.CODEX.id, "Codex", true, fromFile = false)
        "已从服务器读取 Codex 用量"
    }

    fun refreshCodex() = run(failedProvider = AiProvider.CODEX.id) {
        if (service.refreshVisibleCodex()) "已从服务器读取 Codex 用量" else "订阅已变化，请重新打开"
    }

    fun visibility(id: String, name: String, show: Boolean, fileEpoch: Long? = null) = run {
        repo.setQuotaVisibility(id, name, show, fromFile = fileEpoch != null, fileEpoch = fileEpoch)
        if (show) "已在仪表显示" else "已从仪表隐藏"
    }

    fun authorize(p: AiProvider, key: String) = run {
        service.connect(p, key)
        repo.setQuotaVisibility(p.id, p.title, true, fromFile = false)
        "已验证并添加 " + p.title
    }

    fun forget(p: AiProvider) = run {
        service.disconnect(p)
        repo.setQuotaVisibility(p.id, p.title, false, fromFile = false)
        "已断开 " + p.title + "，保留上次读数"
    }

    fun updateVisible() = run {
        val failed = service.refreshVisible()
        val fileOk = try {
            document.refresh()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        when {
            failed.isEmpty() && fileOk -> "已查询用量"
            failed.isNotEmpty() -> "保留上次读数，暂时无法更新：" + failed.joinToString("、")
            else -> "快照文件未更新，已保留现有记录"
        }
    }

    private val mutable = MutableStateFlow(SubscriptionTask())
    val state = mutable.asStateFlow()

    private fun run(failedProvider: String? = null, action: suspend () -> String) {
        if (!Part.AI.enabled(getApplication()) || mutable.value.busy) return
        val previous = mutable.value
        mutable.value = previous.copy(busy = true, message = "")
        viewModelScope.launch {
            val result = try {
                val message = action()
                SubscriptionTask(message = message, revision = previous.revision + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail =
                    when (e) {
                        is PulseServiceError -> e.message.orEmpty()
                        is JSONException -> "服务未返回可识别的用量，请稍后重试。"
                        is SecurityException -> "无法读取原来的用量文件，请检查文件权限"
                        is java.io.IOException -> connectionMessage(e)
                        else -> e.message ?: "操作失败，请重试。"
                    }
                val marked =
                    if (failedProvider == null) false
                    else {
                        val failures =
                            try {
                                repo.current().quotaProviderFailures
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptySet()
                            }
                        failedProvider in failures
                    }
                previous.withFailure(detail, failedProvider, marked)
            }
            // Match the worker path for manual refreshes, credential replacement and hiding.
            QuotaAlerts.evaluate(getApplication())
            try {
                QuotaWidgetProvider.update(getApplication())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.value = result.copy(message = result.message.ifBlank { "暂时无法更新桌面小组件" })
                return@launch
            }
            mutable.value = result
        }
    }

    private suspend fun fileCount() = repo.current().let { state ->
        state.subscriptions.count { state.linkedQuotaRow(it) && quotaDigest(it.id) !in state.quotaDocumentMissing }
    }

    fun connect(uri: Uri, epoch: Long) = run {
        if (document.connect(uri, epoch)) "已关联 · ${fileCount()} 项"
        else "文件仅允许单次读取，已导入本次快照"
    }

    fun refresh(epoch: Long) = run {
        if (document.refresh { Part.AI.enabled(getApplication()) && repo.current().quotaDocumentEpoch == epoch })
            "已读取 · ${fileCount()} 项" else "文件关联已变化，请重新打开"
    }

    fun disconnect(epoch: Long) = run {
        document.disconnect(epoch)
        "已解除文件关联，保留现有记录"
    }

    fun save(s: Subscription) = run {
        repo.saveSubscriptions(listOf(s))
        "已保存订阅"
    }

    fun remove(row: Subscription, epoch: Long) = run {
        repo.removeSubscription(row.id, row, epoch)
        "已移除订阅"
    }
}
