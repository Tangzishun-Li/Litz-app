package site.litzs.pulse.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.InputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import site.litzs.pulse.data.ConnectionState
import site.litzs.pulse.data.RemoteClient
import site.litzs.pulse.data.RemoteException
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.data.SystemStatus
import site.litzs.pulse.data.WidgetState
import site.litzs.pulse.widget.RemoteWidget

/** 全局 UI 状态（面板 / 截图 / 文件 / 剪贴板 / 设置共用）。 */
data class AppUiState(
    val peerOnline: Boolean? = null,
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    val connectedAt: Long = 0L,
    val helloInfo: String = "",
    val lastStatus: SystemStatus? = null,
    val lastStatusAt: Long = 0L,
    val lastError: String? = null,
    val screenshotBase64: String? = null,
    val screenshotError: String? = null,
    val screenshotLoading: Boolean = false,
    val clipboardRemote: String = "",
    val clipboardError: String? = null,
    val clipboardSending: Boolean = false,
    val uploading: Boolean = false,
    val uploadName: String = "",
    val uploadProgress: Int = 0,
    val uploadResult: String? = null,
    val uploadError: String? = null,
    val testRunning: Boolean = false,
    val testResult: String? = null,
    val busy: Boolean = false,
    val message: String = "",
)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepository = SettingsRepository(application)

    val settings: StateFlow<SettingsState> =
        settingsRepository.settings.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsState())

    private val _ui = MutableStateFlow(AppUiState())
    val ui: StateFlow<AppUiState> = _ui.asStateFlow()

    private var client: RemoteClient? = null
    private var clientConfig: String = ""
    private var collectorJob: Job? = null

    init {
        viewModelScope.launch {
            settingsRepository.settings
                .map {
                    if (
                        it.legacyEnabled &&
                            it.hasRelay &&
                            site.litzs.pulse.data.Part.TOOLS.enabled(application)
                    )
                        Triple(it.serverUrl, it.token, it.deviceId)
                    else null
                }
                .distinctUntilChanged()
                .collect { config ->
                    if (config == null) {
                        collectorJob?.cancel()
                        client?.close()
                        client = null
                        clientConfig = ""
                        _ui.update {
                            it.copy(
                                connection = ConnectionState.DISCONNECTED,
                                peerOnline = null,
                                lastError = null,
                                message = "",
                                testResult = null,
                            )
                        }
                    } else {
                        ensureClient(config.first, config.second, config.third)
                    }
                }
        }
    }

    // ---------- 连接 ----------

    fun setLegacyEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setLegacyEnabled(enabled) }
    }

    fun reconnect() {
        viewModelScope.launch {
            val current = settingsRepository.current()
            if (!current.legacyEnabled) return@launch
            ensureClient(current.serverUrl, current.token, current.deviceId, force = true)
            _ui.update { it.copy(message = "正在重新连接…", lastError = null) }
        }
    }

    private fun ensureClient(
        serverUrl: String,
        token: String,
        deviceId: String,
        force: Boolean = false,
    ): RemoteClient {
        val key = serverUrl + "|" + token + "|" + deviceId
        val existing = client
        if (!force && existing != null && clientConfig == key) return existing
        collectorJob?.cancel()
        collectorJob = null
        existing?.close()
        val created = RemoteClient(serverUrl, token, deviceId)
        client = created
        clientConfig = key
        _ui.update {
            it.copy(peerOnline = null, lastStatus = null, lastStatusAt = 0, helloInfo = "")
        }
        collectorJob =
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineScope {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        created.connectionState.collect { state ->
                            _ui.update {
                                it.copy(
                                    connection = state,
                                    peerOnline =
                                        if (state == ConnectionState.CONNECTED) it.peerOnline
                                        else null,
                                    connectedAt =
                                        if (state == ConnectionState.CONNECTED) {
                                            System.currentTimeMillis()
                                        } else {
                                            it.connectedAt
                                        },
                                )
                            }
                        }
                    }
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        created.events.collect { event -> handleEvent(event, deviceId) }
                    }
                }
            }
        created.connect(viewModelScope)
        return created
    }

    private suspend fun currentClient(): RemoteClient {
        val current = settingsRepository.current()
        if (!current.legacyEnabled) throw RemoteException("disabled", "旧版中转已关闭")
        return ensureClient(current.serverUrl, current.token, current.deviceId)
    }

    private fun handleEvent(event: JSONObject, deviceId: String) {
        when (event.optString("type")) {
            "hello_ok" -> {
                val data = event.optJSONObject("data")
                val peers = data?.optJSONArray("peers")
                val peer =
                    (0 until (peers?.length() ?: 0))
                        .mapNotNull { peers?.optJSONObject(it) }
                        .firstOrNull { it.optString("device_id") == deviceId }
                _ui.update {
                    it.copy(
                        helloInfo = "已连接中转 · " + deviceId,
                        peerOnline = peer?.optBoolean("online") ?: false,
                        lastError = null,
                    )
                }
            }
            "event" -> {
                if (event.optString("from") != deviceId) return
                val eventName = event.optString("event")
                val data = event.optJSONObject("data")
                when (eventName) {
                    "status" -> {
                        val status = SystemStatus.fromJson(data)
                        val ts =
                            data?.optLong("ts", event.optLong("ts", System.currentTimeMillis()))
                                ?: event.optLong("ts", System.currentTimeMillis())
                        _ui.update {
                            it.copy(
                                lastStatus = status,
                                lastStatusAt = ts,
                                lastError = null,
                                peerOnline = true,
                            )
                        }
                    }
                    "notify" -> {
                        val title = data?.optString("title") ?: "新通知"
                        val body = data?.optString("body") ?: ""
                        _ui.update {
                            it.copy(message = title + (if (body.isBlank()) "" else "：" + body))
                        }
                    }
                    "watch" -> {
                        val title = data?.optString("title") ?: "文件变化"
                        _ui.update { it.copy(message = title) }
                    }
                }
            }
            "presence" -> {
                val peer = event.optJSONObject("data")
                if (peer?.optString("device_id") == deviceId) {
                    _ui.update { it.copy(peerOnline = peer.optBoolean("online")) }
                }
            }
            "error" -> {
                val nested = event.optJSONObject("error")
                val message =
                    event
                        .optString("message", "")
                        .ifBlank { nested?.optString("message", "") ?: "" }
                        .ifBlank { "服务端错误" }
                _ui.update { it.copy(lastError = message) }
            }
        }
    }

    // ---------- 面板 ----------

    fun refreshStatus() {
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, lastError = null) }
            try {
                val data = currentClient().request("system_info", JSONObject(), 10_000)
                val status = SystemStatus.fromJson(data)
                _ui.update {
                    it.copy(
                        busy = false,
                        lastStatus = status,
                        lastStatusAt = System.currentTimeMillis(),
                    )
                }
            } catch (e: Exception) {
                _ui.update { it.copy(busy = false, lastError = describe(e)) }
            }
        }
    }

    // ---------- 截图 ----------

    fun takeScreenshot() {
        viewModelScope.launch {
            _ui.update { it.copy(screenshotLoading = true, screenshotError = null) }
            try {
                val params = JSONObject().put("quality", 70)
                val data = currentClient().request("screenshot", params, 20_000)
                val base64 = data.optString("image_base64", "")
                if (base64.isBlank()) {
                    throw RemoteException("bad_response", "截图数据为空")
                }
                _ui.update { it.copy(screenshotLoading = false, screenshotBase64 = base64) }
            } catch (e: Exception) {
                _ui.update { it.copy(screenshotLoading = false, screenshotError = describe(e)) }
            }
        }
    }

    // ---------- 文件上传 ----------

    fun uploadFile(uri: Uri) {
        viewModelScope.launch {
            val application = getApplication<Application>()
            val resolver = application.contentResolver
            val displayName = withContext(Dispatchers.IO) { queryDisplayName(uri) }
            val size = withContext(Dispatchers.IO) { querySize(uri) }
            _ui.update {
                it.copy(
                    uploading = true,
                    uploadName = displayName,
                    uploadProgress = 0,
                    uploadResult = null,
                    uploadError = null,
                )
            }
            try {
                val openStream: () -> InputStream = {
                    resolver.openInputStream(uri) ?: throw RemoteException("io_error", "无法读取文件")
                }
                currentClient().upload(displayName, size, openStream) { percent ->
                    _ui.update { it.copy(uploadProgress = percent) }
                }
                _ui.update {
                    it.copy(
                        uploading = false,
                        uploadProgress = 100,
                        uploadResult = "上传完成：" + displayName,
                    )
                }
            } catch (e: Exception) {
                _ui.update { it.copy(uploading = false, uploadError = describe(e)) }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        var name = "upload.bin"
        try {
            getApplication<Application>().contentResolver.query(uri, null, null, null, null)?.use {
                cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) {
                    val value = cursor.getString(index)
                    if (!value.isNullOrBlank()) name = value
                }
            }
        } catch (e: Exception) {
            // 保留默认名
        }
        return name
    }

    private fun querySize(uri: Uri): Long {
        var size = 0L
        try {
            getApplication<Application>().contentResolver.query(uri, null, null, null, null)?.use {
                cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) {
                    size = cursor.getLong(index)
                }
            }
        } catch (e: Exception) {
            // 大小未知时继续走 AssetFileDescriptor 兜底
        }
        if (size > 0L) return size
        // 云盘/相册等 provider 常常不给 OpenableColumns.SIZE，用文件描述符长度兜底
        return try {
            getApplication<Application>().contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                it.length
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    // ---------- 剪贴板 ----------

    fun fetchClipboard() {
        viewModelScope.launch {
            try {
                val data = currentClient().request("clipboard_get", JSONObject(), 10_000)
                _ui.update {
                    it.copy(clipboardRemote = data.optString("text", ""), clipboardError = null)
                }
            } catch (e: Exception) {
                _ui.update { it.copy(clipboardError = describe(e)) }
            }
        }
    }

    fun sendClipboard(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            _ui.update { it.copy(clipboardSending = true, clipboardError = null) }
            try {
                currentClient().request("clipboard_set", JSONObject().put("text", text), 10_000)
                _ui.update { it.copy(clipboardSending = false, message = "已发送到电脑剪贴板") }
            } catch (e: Exception) {
                _ui.update { it.copy(clipboardSending = false, clipboardError = describe(e)) }
            }
        }
    }

    // ---------- 设置 ----------

    fun saveConnection(serverUrl: String, token: String, deviceId: String) {
        viewModelScope.launch {
            if (!settingsRepository.current().legacyEnabled) return@launch
            settingsRepository.saveConnection(serverUrl, token, deviceId)
            _ui.update { it.copy(message = "连接设置已保存，正在重连…") }
        }
    }

    fun saveDefaultCommand(commandName: String) {
        viewModelScope.launch {
            settingsRepository.saveDefaultCommand(commandName)
            _ui.update { it.copy(message = "默认快捷命令已保存") }
        }
    }

    fun testConnection(serverUrl: String, token: String, deviceId: String) {
        viewModelScope.launch {
            if (!settingsRepository.current().legacyEnabled) return@launch
            _ui.update { it.copy(testRunning = true, testResult = null) }
            val probe = RemoteClient(serverUrl, token, deviceId)
            try {
                val ready = probe.awaitReady(5_000)
                if (!ready) {
                    _ui.update { it.copy(testRunning = false, testResult = "失败：5s 内没有收到 hello_ok") }
                    return@launch
                }
                val hello = probe.hello.value
                val clientId = hello?.optString("client_id") ?: "?"
                val ping = probe.request("ping", JSONObject(), 5_000)
                _ui.update {
                    it.copy(
                        testRunning = false,
                        testResult =
                            "hello_ok 已收到（client_id=" +
                                clientId +
                                "）\nping ok，hostname=" +
                                ping.optString("hostname", "?") +
                                "，platform=" +
                                ping.optString("platform", "?"),
                    )
                }
            } catch (e: Exception) {
                _ui.update { it.copy(testRunning = false, testResult = "失败：" + describe(e)) }
            } finally {
                probe.close()
            }
        }
    }

    // ---------- 订阅 / 提醒 ----------

    fun addSubscription(name: String, expireDate: String, note: String) {
        viewModelScope.launch { settingsRepository.addSubscription(name, expireDate, note) }
    }

    fun removeSubscription(id: String) {
        viewModelScope.launch { settingsRepository.removeSubscription(id) }
    }

    fun addReminder(title: String, time: String) {
        viewModelScope.launch { settingsRepository.addReminder(title, time) }
    }

    fun removeReminder(id: String) {
        viewModelScope.launch { settingsRepository.removeReminder(id) }
    }

    /** 把最近一次 system_info / 订阅 / 提醒同步进小组件快照（面板手动刷新时也可用）。 */
    fun syncWidgetSnapshot() {
        viewModelScope.launch {
            val current = settingsRepository.current()
            val status = _ui.value.lastStatus
            val nearest = site.litzs.pulse.data.nearestSubscription(current.subscriptions)
            val firstReminder = current.reminders.sortedBy { it.time }.firstOrNull()
            val snapshot =
                WidgetState(
                    online =
                        _ui.value.peerOnline == true &&
                            _ui.value.connection == ConnectionState.CONNECTED,
                    hostname = status?.hostname ?: "",
                    cpuPercent = status?.cpuPercent ?: 0f,
                    memoryPercent = status?.memoryPercent ?: 0f,
                    diskPercent = status?.diskPercent ?: 0f,
                    subscriptionName = nearest?.first?.name ?: "",
                    subscriptionDaysLeft = nearest?.second ?: WidgetState.NO_SUBSCRIPTION,
                    reminderText = firstReminder?.let { it.title + "（" + it.time + "）" } ?: "",
                    updatedAt = System.currentTimeMillis(),
                    message = if (status == null) "尚未获取系统状态" else "已同步",
                )
            settingsRepository.saveWidgetSnapshot(snapshot)
            updateAppWidgets()
        }
    }

    /** 通知所有桌面小组件重新渲染（快照已写入 DataStore）。 */
    private suspend fun updateAppWidgets() {
        val context = getApplication<Application>()
        val widget = RemoteWidget()
        val manager = GlanceAppWidgetManager(context)
        val ids =
            try {
                manager.getGlanceIds(RemoteWidget::class.java)
            } catch (e: Exception) {
                return
            }
        for (id in ids) {
            try {
                widget.update(context, id)
            } catch (e: Exception) {
                // 单个小组件更新失败不影响其它实例
            }
        }
    }

    fun clearMessage() {
        _ui.update { it.copy(message = "") }
    }

    private fun describe(error: Exception): String {
        if (error is RemoteException) {
            return error.message + "（" + error.code + "）"
        }
        return error.message ?: error.javaClass.simpleName
    }

    override fun onCleared() {
        collectorJob?.cancel()
        collectorJob = null
        client?.close()
        client = null
        super.onCleared()
    }
}
