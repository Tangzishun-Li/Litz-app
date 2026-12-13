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
)

internal class SubscriptionViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)
    private val document = QuotaDocument(app)
    private val service = QuotaService(app)

    fun connected() = service.configured()

    fun queryCodex() = run {
        service.codex()
        repo.setQuotaVisibility(AiProvider.CODEX.id, "Codex", true)
        "已从服务器读取 Codex 用量"
    }

    fun visibility(id: String, name: String, show: Boolean) = run {
        if (show && id == AiProvider.CODEX.id && Seoul.supports(repo.current().pairing)) {
            repo.setQuotaVisibility(id, name, true)
            service.codex()
        } else repo.setQuotaVisibility(id, name, show)
        if (show) "已在仪表显示" else "已从仪表隐藏"
    }

    fun authorize(p: AiProvider, key: String) = run {
        service.connect(p, key)
        repo.setQuotaVisibility(p.id, p.title, true)
        "已验证并添加 " + p.title
    }

    fun forget(p: AiProvider) = run {
        service.disconnect(p)
        repo.setQuotaVisibility(p.id, p.title, false)
        "已断开 " + p.title + "，保留上次读数"
    }

    fun updateVisible() = run {
        val failed = service.refreshVisible().toMutableList()
        try {
            document.refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed += "快照文件"
        }
        if (failed.isEmpty()) "已完成用量更新" else "保留上次读数，暂时无法更新：" + failed.joinToString("、")
    }

    private val mutable = MutableStateFlow(SubscriptionTask())
    val state = mutable.asStateFlow()

    private fun run(action: suspend () -> String) {
        if (!Part.AI.enabled(getApplication()) || mutable.value.busy) return
        val previous = mutable.value
        mutable.value = previous.copy(busy = true, message = "")
        viewModelScope.launch {
            try {
                val message = action()
                QuotaWidgetProvider.update(getApplication())
                mutable.value =
                    SubscriptionTask(message = message, revision = previous.revision + 1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail =
                    when (e) {
                        is PulseServiceError -> e.message.orEmpty()
                        is JSONException -> "服务未返回可识别的用量，请核对套餐与密钥。"
                        is SecurityException -> "无法读取原来的用量文件，请检查文件权限"
                        is java.io.IOException -> connectionMessage(e) + "，已保留上次读数"
                        else -> e.message ?: "操作失败，请重试。"
                    }
                mutable.value = previous.copy(message = detail)
            }
        }
    }

    fun connect(uri: Uri) = run {
        if (document.connect(uri)) "已关联文件并读取快照" else "已导入本次快照，文件提供方仅允许单次读取"
    }

    fun refresh() = run { if (document.refresh()) "已重新读取关联文件" else "请先关联快照文件" }

    fun disconnect() = run {
        document.disconnect()
        "已解除文件关联，保留现有记录"
    }

    fun save(s: Subscription) = run {
        repo.saveSubscriptions(listOf(s))
        "已保存订阅"
    }

    fun remove(id: String) = run {
        repo.removeSubscription(id)
        "已移除订阅"
    }
}
