package site.litzs.pulse.data

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.InputStream
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * v2 协议客户端（docs/PROTOCOL.md）。
 *
 * - client 角色，connect 后等 relay 的 hello_ok 才算 CONNECTED；
 * - request(action, params) 用 id 关联 CompletableDeferred，收到同 id 的 response 返回；
 * - agent 主动推送的 event / relay 的 presence 通过 [events] 暴露；
 * - 文件上传按 file_begin / file_chunk(200KB base64) / file_end / file_done 四步走。
 */
class RemoteClient(
    private val serverUrl: String,
    private val token: String,
    private val deviceId: String,
) {

    private companion object {
        const val PROTOCOL_VERSION = 2
        const val CHUNK_SIZE = 200 * 1024
        const val MAX_FILE_BYTES = 200L * 1024L * 1024L
        const val MAX_QUEUED_BYTES = 8L * 1024L * 1024L
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** request -> response 关联（id 唯一）。 */
    private val pendingResponses = ConcurrentHashMap<String, CompletableDeferred<Result<JSONObject>>>()

    /** 文件传输按 id 收 file_ack / file_progress / file_done。 */
    private val fileWaiters = ConcurrentHashMap<String, Channel<JSONObject>>()

    private val _events = MutableSharedFlow<JSONObject>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<JSONObject> = _events.asSharedFlow()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _hello = MutableStateFlow<JSONObject?>(null)
    val hello: StateFlow<JSONObject?> = _hello.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var closed = false

    private var reconnectScope: CoroutineScope? = null
    private var reconnectJob: Job? = null

    val isConnected: Boolean
        get() = connectionState.value == ConnectionState.CONNECTED

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // 等 hello_ok 才算真正就绪（协议 §2）。
            _connectionState.value = ConnectionState.CONNECTING
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // v2 不使用二进制帧（协议 §0）。
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(1000, null)
            } catch (_: Exception) {
            }
            handleDisconnected("连接关闭 code=" + code)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleDisconnected("连接已关闭 code=" + code)
            scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleDisconnected("连接失败: " + (t.message ?: t.javaClass.simpleName))
            scheduleReconnect()
        }
    }

    /** 建立连接；断线后由传入的 scope 负责 3s 重连。 */
    fun connect(scope: CoroutineScope = this.scope) {
        if (closed) return
        reconnectScope = scope
        if (webSocket != null) return
        openSocket()
    }

    /** 等待 relay 的 hello_ok；成功返回 true。 */
    suspend fun awaitReady(timeoutMs: Long = 5_000): Boolean {
        if (closed) return false
        if (connectionState.value == ConnectionState.CONNECTED) return true
        openSocket()
        return try {
            withTimeoutOrNull(timeoutMs) {
                connectionState.first { it == ConnectionState.CONNECTED }
                true
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 发送 request 并等待同 id 的 response。
     * @throws RemoteException 协议错误码（timeout / not_connected / agent_offline ...）
     */
    suspend fun request(
        action: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 10_000,
    ): JSONObject {
        if (connectionState.value != ConnectionState.CONNECTED) {
            if (!awaitReady(5_000)) {
                throw RemoteException("not_connected", "未连接到服务器（未收到 hello_ok）")
            }
        }
        val id = "r-" + UUID.randomUUID().toString().take(8)
        val deferred = CompletableDeferred<Result<JSONObject>>()
        pendingResponses[id] = deferred
        val payload = JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("type", "request")
            put("id", id)
            put("to", deviceId)
            put("action", action)
            put("params", params)
            put("ts", System.currentTimeMillis())
        }
        try {
            if (!sendText(payload.toString())) {
                throw RemoteException("not_connected", "WebSocket 未连接")
            }
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?: throw RemoteException("timeout", "请求 " + action + " 超时（" + timeoutMs + "ms）")
            return result.getOrThrow()
        } finally {
            pendingResponses.remove(id)
        }
    }

    /**
     * 上传文件到 agent 的 downloads 目录。
     * @param openStream 每次调用返回新的输入流（内部只调用一次）。
     */
    suspend fun upload(
        name: String,
        size: Long,
        openStream: () -> InputStream,
        onProgress: (Int) -> Unit = {},
    ) {
        if (size <= 0L) {
            throw RemoteException("bad_params", "无法获取文件大小")
        }
        if (size > MAX_FILE_BYTES) {
            throw RemoteException("payload_too_large", "文件超过 200MB 上限")
        }
        if (connectionState.value != ConnectionState.CONNECTED && !awaitReady(5_000)) {
            throw RemoteException("not_connected", "未连接到服务器（未收到 hello_ok）")
        }
        val id = "f-" + UUID.randomUUID().toString().take(8)
        val waiter = Channel<JSONObject>(Channel.UNLIMITED)
        fileWaiters[id] = waiter
        try {
            val begin = JSONObject().apply {
                put("v", PROTOCOL_VERSION)
                put("type", "file_begin")
                put("id", id)
                put("to", deviceId)
                put("name", name)
                put("size", size)
                put("dir", "downloads")
                put("ts", System.currentTimeMillis())
            }
            if (!sendText(begin.toString())) {
                throw RemoteException("not_connected", "WebSocket 未连接")
            }
            val ack = awaitFileMessage(waiter, 15_000) {
                it.optString("type") == "file_ack" || it.optString("type") == "file_done"
            } ?: throw RemoteException("timeout", "等待 file_ack 超时")
            if (ack.optString("type") == "file_done" && !ack.optBoolean("ok", false)) {
                throw fileError(ack)
            }

            var sentBytes = 0L
            var sequence = 0
            withContext(Dispatchers.IO) {
                openStream().use { input ->
                    val buffer = ByteArray(CHUNK_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        val chunk = JSONObject().apply {
                            put("v", PROTOCOL_VERSION)
                            put("type", "file_chunk")
                            put("id", id)
                            put("seq", sequence)
                            put("data", Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                        }
                        if (!sendText(chunk.toString())) {
                            throw RemoteException("not_connected", "WebSocket 已断开")
                        }
                        // 简单背压：发送队列超过 8MB 就等一会儿，避免 200MB 文件全堆内存。
                        while (queuedBytes() > MAX_QUEUED_BYTES) {
                            delay(20)
                        }
                        sentBytes += read
                        sequence += 1
                        val percent = ((sentBytes * 100L) / size).toInt().coerceIn(0, 99)
                        onProgress(percent)
                    }
                }
            }

            val end = JSONObject().apply {
                put("v", PROTOCOL_VERSION)
                put("type", "file_end")
                put("id", id)
                put("ts", System.currentTimeMillis())
            }
            if (!sendText(end.toString())) {
                throw RemoteException("not_connected", "WebSocket 已断开")
            }
            val done = awaitFileMessage(waiter, 60_000) { it.optString("type") == "file_done" }
                ?: throw RemoteException("timeout", "等待 file_done 超时")
            if (!done.optBoolean("ok", false)) {
                throw fileError(done)
            }
            onProgress(100)
        } finally {
            fileWaiters.remove(id)
            waiter.close()
        }
    }

    /** 主动断开；之后不可复用，需要重新 new。 */
    fun close() {
        closed = true
        reconnectScope = null
        reconnectJob?.cancel()
        reconnectJob = null
        try {
            webSocket?.close(1000, "bye")
        } catch (_: Exception) {
        }
        webSocket = null
        _connectionState.value = ConnectionState.DISCONNECTED
        _hello.value = null
        failAllPending(RemoteException("disconnected", "连接已关闭"))
        val ids = ArrayList(fileWaiters.keys)
        for (id in ids) {
            fileWaiters.remove(id)?.close()
        }
        // 释放 OkHttp 的线程池/连接池：小组件每个动作都会 new 一个 RemoteClient，
        // 不释放会累积线程（ActionCallback 场景尤其明显）。
        try {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        } catch (_: Exception) {
        }
        scope.cancel()
    }

    @Synchronized
    private fun openSocket() {
        if (closed || webSocket != null) return
        _connectionState.value = ConnectionState.CONNECTING
        val request = Request.Builder().url(buildUrl()).build()
        webSocket = httpClient.newWebSocket(request, listener)
    }

    private fun scheduleReconnect() {
        if (closed) return
        val scope = reconnectScope ?: return
        if (!scope.isActive) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            delay(3_000)
            if (!closed && webSocket == null) openSocket()
        }
    }

    private fun handleDisconnected(message: String) {
        webSocket = null
        _connectionState.value = ConnectionState.DISCONNECTED
        failAllPending(RemoteException("disconnected", message))
    }

    private fun failAllPending(error: RemoteException) {
        val ids = ArrayList(pendingResponses.keys)
        for (id in ids) {
            pendingResponses.remove(id)?.complete(Result.failure(error))
        }
    }

    private fun sendText(text: String): Boolean {
        val socket = webSocket ?: return false
        return socket.send(text)
    }

    private fun queuedBytes(): Long = try {
        webSocket?.queueSize() ?: 0L
    } catch (e: Exception) {
        0L
    }

    private fun handleMessage(text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        val type = json.optString("type", "")
        val id = json.optString("id", "")
        when (type) {
            "hello_ok" -> {
                _hello.value = json.optJSONObject("data")
                _connectionState.value = ConnectionState.CONNECTED
                _lastError.value = null
                _events.tryEmit(json)
            }
            "response" -> {
                if (id.isNotEmpty()) {
                    val deferred = pendingResponses.remove(id)
                    if (deferred != null) {
                        deferred.complete(parseResponse(json))
                    }
                }
            }
            "error" -> {
                // relay 的 error 帧是顶层 code/message；response 里的 error 才是嵌套对象（协议 §5/§10）。
                val nested = json.optJSONObject("error")
                val code = json.optString("code", "").ifBlank {
                    nested?.optString("code", "") ?: ""
                }.ifBlank { "error" }
                val message = json.optString("message", "").ifBlank {
                    nested?.optString("message", "") ?: ""
                }.ifBlank { "服务端错误" }
                _lastError.value = message
                if (id.isNotEmpty()) {
                    val deferred = pendingResponses.remove(id)
                    if (deferred != null) {
                        deferred.complete(Result.failure(RemoteException(code, message)))
                    }
                }
                _events.tryEmit(json)
            }
            "event", "presence" -> {
                _events.tryEmit(json)
            }
            else -> {
                if (type.startsWith("file_") && id.isNotEmpty()) {
                    fileWaiters[id]?.trySend(json)
                }
            }
        }
    }

    private fun parseResponse(json: JSONObject): Result<JSONObject> {
        if (!json.optBoolean("ok", false)) {
            val error = json.optJSONObject("error")
            return Result.failure(
                RemoteException(
                    error?.optString("code") ?: "unknown",
                    error?.optString("message") ?: "请求失败",
                )
            )
        }
        return Result.success(json.optJSONObject("data") ?: JSONObject())
    }

    private fun fileError(message: JSONObject): RemoteException {
        val error = message.optJSONObject("error")
        return RemoteException(
            error?.optString("code") ?: "io_error",
            error?.optString("message") ?: "文件传输失败",
        )
    }

    private suspend fun awaitFileMessage(
        waiter: Channel<JSONObject>,
        timeoutMs: Long,
        accept: (JSONObject) -> Boolean,
    ): JSONObject? {
        return try {
            withTimeoutOrNull(timeoutMs) {
                var found: JSONObject? = null
                while (found == null) {
                    val message = waiter.receive()
                    if (accept(message)) found = message
                }
                found
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun buildUrl(): String {
        val raw = serverUrl.trim().ifEmpty { AppDefaults.SERVER_URL }
        val withScheme = if (raw.startsWith("ws://") || raw.startsWith("wss://")) raw else "ws://" + raw
        val withoutQuery = withScheme.substringBefore('?').trimEnd('/')
        val afterScheme = withoutQuery.removePrefix("ws://").removePrefix("wss://")
        val base = if (afterScheme.contains('/')) withoutQuery else withoutQuery + "/ws"
        return base + "?token=" + encode(token) + "&device_id=" + encode(deviceId) + "&role=client"
    }

    private fun encode(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (e: Exception) {
        value
    }
}
