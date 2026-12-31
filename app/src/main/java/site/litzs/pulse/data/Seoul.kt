package site.litzs.pulse.data

import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient

internal data class NodeRead(val raw: String, val serverNow: Long?)

internal object Seoul {

    fun supports(p: Pairing?) = p != null && p.url.trimEnd('/') == PhoneIdentity.HUB && ServiceProfile.routes.ready

    private val http =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    // A one-shot POST must not be replayed when an idle mobile connection expires.
    private val post =
        http
            .newBuilder()
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .build()
    private val fast = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
    private val codex =
        http
            .newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .callTimeout(32, TimeUnit.SECONDS)
            .build()

    // Signed playlist reads can share a TLS connection. Retrying a failed action
    // is a separate user choice. Leaving this page cancels its active HTTP call.
    private val account = http.newBuilder().retryOnConnectionFailure(false)
        .callTimeout(28, TimeUnit.SECONDS).readTimeout(24, TimeUnit.SECONDS).build()

    private val follow = account.newBuilder().callTimeout(48, TimeUnit.SECONDS)
        .readTimeout(44, TimeUnit.SECONDS).build()

    suspend fun playlists(p: Pairing?, json: String) = playlistRequest(p, "/music/search", json)

    suspend fun followPlaylist(p: Pairing?, json: String, detailed: Boolean = false) =
        playlistRequest(p, "/music/follow", json, detailed)

    // Uses the same no-redirect, non-replaying client as other signed phone actions.
    internal fun desktopCall(request: okhttp3.Request) = post.newCall(request)

    internal fun deliveryCall(routes: ServiceRoutes) =
        post.signedCall(PhoneIdentity.request(routes.edge, "/gateway/delivery"))

    internal fun gatewayCall(routes: ServiceRoutes) =
        post.signedCall(PhoneIdentity.request(routes.edge, "/gateway/status"))

    internal fun panelCall(routes: ServiceRoutes, panel: OnlinePanel) =
        post.signedCall(PhoneIdentity.request(routes.edge, "/gateway/panels/" + panel.route))

    private suspend fun playlistRequest(p: Pairing?, path: String, json: String, detailed: Boolean = false): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            require(supports(p)) { "请先验证手机" }
            val request = PhoneIdentity.request(PhoneIdentity.EDGE, path, json.toByteArray())
            kotlinx.coroutines.suspendCancellableCoroutine { wait ->
                val call = (if (path == "/music/follow") follow else account).newCall(request)
                wait.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        wait.resumeWith(Result.failure(e))
                    }
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        wait.resumeWith(runCatching { answer(path, response, detailed) })
                    }
                })
            }
        }

    fun read(p: Pairing?, path: String, body: String? = null): String =
        read(p, path, body, baseline = false)

    fun readQuotaBaseline(p: Pairing?, path: String, body: String?): String {
        require(path == "/codex" || path.startsWith("/quota/"))
        return read(p, path, body, baseline = true)
    }

    private fun read(p: Pairing?, path: String, body: String?, baseline: Boolean): String {
        require(p != null && supports(p)) { "请先验证手机" }
        val request = PhoneIdentity.request(PhoneIdentity.EDGE, path, body?.toByteArray())
        val client =
            if (path == "/music/search" || path.startsWith("/music/lyric/"))
                post
                    .newBuilder()
                    .callTimeout(28, TimeUnit.SECONDS)
                    .readTimeout(24, TimeUnit.SECONDS)
                    .build()
            else if (body != null) post
            else
                when (path) {
                    "/node" -> fast
                    "/codex" -> codex
                    else -> http
                }
        val call = client.newCall(request)
        if (baseline) call.timeout().timeout(8L, TimeUnit.SECONDS)
        return answer(path, call.execute(), baseline = baseline)
    }

    /**
     * The local node response is served by the same server clock as its
     * `seen` sample. Use the HTTP Date header as the partial snapshot's
     * server time; leave it unknown if the header is absent or malformed.
     */
    internal fun readNode(p: Pairing?, routes: ServiceRoutes = ServiceProfile.routes): NodeRead {
        require(p != null && supports(p) && routes == ServiceProfile.routes) { "请先验证手机" }
        val request = PhoneIdentity.request(routes.edge, "/node")
        var serverNow: Long? = null
        val raw =
            answer("/node", fast.newCall(request).execute()) { response ->
                serverNow = serverTimeFromHttpDate(response.header("Date"))
            }
        return NodeRead(raw, serverNow?.takeIf { it > 0L })
    }

    private fun answer(
        path: String,
        response: okhttp3.Response,
        detailed: Boolean = false,
        baseline: Boolean = false,
        onResponse: ((okhttp3.Response) -> Unit)? = null,
    ): String {
        return response.use {
            if (!it.isSuccessful) {
                val code =
                    runCatching {
                            org.json.JSONObject(it.peekBody(1024).string()).optString("code")
                        }
                        .getOrNull()
                val reason =
                    when (code) {
                        "playlist_expired" -> "歌单已过期，请重新打开"
                        "backup_changed" -> "歌单、扫描结果或任务已有变化，请重新核对飞牛后确认"
                        "follow_changed" -> "同步状态或账号有变化，请刷新后重新确认"
                        "follow_busy" -> "正在检查另一张歌单，请稍后再试"
                        "follow_paused" -> "飞牛入库已暂停，请先在入库任务里恢复"
                        "follow_limit" -> "最多同步 50 张歌单，请先关闭不再需要的同步"
                        "playlist_size" -> "这张歌单超过服务的单次读取上限，请先拆分歌单"
                        "receiver_needed" -> "请启动支持曲库扫描的飞牛接收端"
                        "scan_active" -> "已有扫描任务，请更新进度"
                        "list_limit" -> "最多 80 张歌单，每张最多 1000 首"
                        "list_exists" -> "已有同名歌单，请换个名字"
                        "list_missing" -> "歌单已移除，请返回列表"
                        "list_conflict" -> "其他设备已修改歌单，请先另存手机副本，或重新读取再编辑"
                        "already_bound" -> "已有接收端，请先解除绑定"
                        "limit" -> "最多可连接 32 台额外设备"
                        "queue_full" -> "队列已满，请先处理待下载任务"
                        "expired" -> "记录已过期，请重新搜索"
                        "quality_invalid" -> "请选择有效的音质档位"
                        "quality_unsupported" -> "当前服务器未声明音质能力，请使用自动档"
                        "quality_unavailable" -> "当前网易云账号未验证所选音质，请改选可用档位"
                        "quality_receiver" -> "飞牛接收端不支持所选音质格式"
                        "quality_limit" -> "所选歌曲超出该音质档位的时长或大小上限"
                        "quality_lossless_disabled" -> "本批禁用无损下载，仅支持可验证的 MP3 档位"
                        "quality_rights" -> "当前账号无权下载所选音质，未降级绕过"
                        "quality_paid" -> "所选歌曲需要付费购买，未绕过限制"
                        "quality_preview" -> "所选歌曲仅提供试听，未下载"
                        "engine",
                        "upstream" -> "暂时无法从来源取得内容，请稍后再试或更换来源"
                        else -> null
                    }
                throw PulseServiceError(
                    reason
                        ?: when (it.code) {
                            409 -> "服务器正在抓取，请稍后再试"
                            401 ->
                                if (path.startsWith("/quota/")) "密钥验证失败，请核对 API Key 和服务器配对"
                                else "请检查系统时间或在账号设置中重新绑定"
                            403 ->
                                if (path == "/quota/opencode-go") "此密钥未获 Go 授权，请核对工作区和订阅账号"
                                else "请核对套餐权限"
                            429 -> "官方查询过于频繁，请稍后重试"
                            503 -> if (path == "/codex") "请检查服务器的 Codex 登录和网络" else "服务器正在启动"
                            else -> "服务器查询失败（HTTP ${it.code}）"
                        },
                    transient = baseline && (it.code == 408 || it.code in 500..599),
                    fleetDenied = path == "/node" && (it.code == 401 || it.code == 403),
                )
            }
            onResponse?.invoke(it)
            val source = it.body?.source() ?: error("服务器未返回数据")
            // Only an explicit per-track inspection can contain 3,000 song summaries.
            val limit = if (detailed && path == "/music/follow") 4L shl 20 else 524288L
            require(!source.request(limit + 1)) { "服务器响应过大" }
            source.readUtf8()
        }
    }
}
