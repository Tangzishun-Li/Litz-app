package site.litzs.pulse.data

import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient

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

    fun read(p: Pairing?, path: String, body: String? = null): String {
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
        return client.newCall(request).execute().use {
            if (!it.isSuccessful) {
                val code =
                    runCatching {
                            org.json.JSONObject(it.peekBody(1024).string()).optString("code")
                        }
                        .getOrNull()
                val reason =
                    when (code) {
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
                                else "请检查系统时间或在连接设置中重新绑定"
                            403 ->
                                if (path == "/quota/opencode-go") "此密钥未获 Go 授权，请核对工作区和订阅账号"
                                else "请核对套餐权限"
                            429 -> "官方查询过于频繁，请稍后重试"
                            503 -> if (path == "/codex") "请检查服务器的 Codex 登录和网络" else "服务器正在启动"
                            else -> "服务器查询失败（HTTP ${it.code}）"
                        }
                )
            }
            val source = it.body?.source() ?: error("服务器未返回数据")
            require(!source.request(524289)) { "服务器响应过大" }
            source.readUtf8()
        }
    }
}
