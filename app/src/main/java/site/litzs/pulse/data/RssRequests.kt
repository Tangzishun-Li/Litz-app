package site.litzs.pulse.data

import android.content.Context
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONObject
import site.litzs.pulse.rss.GatewayImages
import site.litzs.pulse.rss.imageReferer
import site.litzs.pulse.rss.ReaderWeb
import site.litzs.pulse.widget.SourceSchedule

internal fun rssMessage(error: Exception): String = when (error) {
    is java.net.ConnectException -> "无法连接订阅服务，请检查网关和网络"
    is IllegalArgumentException, is IllegalStateException, is org.json.JSONException ->
        "订阅响应与请求不符，请重新读取状态"
    else -> connectionMessage(error)
}

/** The two parts share a transport and lock, never a cancellation ticket. */
internal object RssRequests {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(25, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .build()
    // An article must never share an authenticated connection, cookies or proxy with the service API.
    private val articleClient by lazy {
        OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(ReaderWeb.publicDns())
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }
    private enum class Payload { Data, Picture, Article, GatewayPicture }
    private val imageTypes = setOf("png", "jpeg", "webp", "gif", "x-icon")

    class Group(private val part: Part) {
        val pending = mutableSetOf<Call>()
        private val revision = MutableStateFlow(0L)
        val generation = revision.asStateFlow()

        fun active(c: Context, ticket: Long) = ticket == generation.value && part.enabled(c)

        fun stop() = synchronized(RssRequests) {
            revision.value++
            pending.toList().forEach(Call::cancel)
            pending.clear()
        }
    }

    val reading = Group(Part.READ_YOU)
    private val maintenance = Group(Part.RSS)
    val generation = maintenance.generation
    fun active(c: Context, ticket: Long) = maintenance.active(c, ticket)
    fun stop() = maintenance.stop()

    private fun error(response: Response, changed: () -> Unit): PulseServiceError {
        val code = runCatching { JSONObject(response.peekBody(1024).string()).optString("code") }.getOrNull()
        val reason = when (code) {
            "duplicate" -> "这个频道已经订阅，可在视频订阅中查找"
            "rss_account" -> {
                if (response.code == 409) changed()
                "FreshRSS 账号已变化，请重新读取状态"
            }
            "feed_missing" -> "这个订阅源已移除，请重新读取状态"
            "article_missing" -> "部分文章已不在原订阅中，本次标记尚未同步"
            "folder_missing" -> "分类已变化，请重新读取状态"
            "folder_exists" -> "已有同名分类，请换个名称"
            "auth" -> "FreshRSS 登录失败，请核对服务器上的 API 密码"
            "rss" -> "服务器尚未配置 FreshRSS"
            else -> when (response.code) {
                400 -> "请检查名称、频道和分类是否有效"
                401, 403 -> "验证未通过，请核对设备时间和服务授权"
                404 -> "目标不存在或服务未提供此操作，请更新状态"
                409 -> "服务正忙或目标已变化，请重新读取状态"
                429 -> "请求过于频繁，请稍后再试"
                502, 503, 504 -> "FreshRSS 暂时没有响应，请检查服务健康"
                else -> "服务返回 HTTP " + response.code
            }
        }
        return PulseServiceError(reason, response.code >= 500)
    }

    suspend fun call(
        context: Context, profile: Pairing, path: String, body: JSONObject? = null,
        ticket: Long = generation.value, emptyPost: Boolean = false, transport: Call.Factory? = null,
        reader: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        require(path != "/rss/image" && path != "/rss/radar")
        val article = path == "/rss/inbox" || path == "/rss/flags"
        require(if (reader) article || (path == "/rss" && body == null && !emptyPost) else !article)
        val group = if (reader) reading else maintenance
        val service = ServiceProfile.routes
        fun checkActive() {
            if (!group.active(context, ticket) || service != ServiceProfile.routes)
                throw CancellationException("RSS 已停用或连接已切换")
        }
        checkActive()
        if (!service.ready || profile.url.trimEnd('/') != service.hub) throw PulseServiceError("请先验证手机")
        val bytes = body?.toString()?.toByteArray() ?: if (emptyPost) byteArrayOf() else null
        val call = (transport ?: client).newCall(PhoneIdentity.request(service.edge, path, bytes))
        execute(group, context, ticket, call, if (path == "/rss/inbox") 3L * 1024 * 1024 else 524288L, ::checkActive) {
            error(it) {
                synchronized(this@RssRequests) {
                    checkActive()
                    RssIntegration.accountChanged(context)
                }
            }
        }.toString(Charsets.UTF_8)
    }

    // An opaque ID only selects a picture on the already paired gateway. No URL is accepted.
    suspend fun gatewayImage(
        context: Context, profile: Pairing, ticket: Long, owner: String, id: String,
        transport: Call.Factory?, checkImage: () -> Unit,
    ): ByteArray = withContext(Dispatchers.IO) {
        val safe = Regex("[0-9a-f]{64}")
        require(safe.matches(owner) && safe.matches(id))
        val service = ServiceProfile.routes
        fun checkActive() {
            if (!reading.active(context, ticket) || service != ServiceProfile.routes || SourceSchedule.account(context) != owner)
                throw CancellationException("RSS 阅读已停用或连接已切换")
            checkImage()
        }
        checkActive()
        if (!service.ready || profile.url.trimEnd('/') != service.hub) throw PulseServiceError("请先验证手机")
        val request = JSONObject().put("account", owner).put("id", id).toString().toByteArray()
        val signed = PhoneIdentity.request(service.edge, "/rss/image", request)
        execute(reading, context, ticket, (transport ?: client).newCall(signed), 5L * 1024 * 1024,
            ::checkActive, Payload.GatewayPicture) { PulseServiceError("网关图片暂时不可用") }
    }

    suspend fun radar(
        context: Context, profile: Pairing, ticket: Long, request: JSONObject,
        transport: Call.Factory?, checkActive: () -> Unit,
    ): String = withContext(Dispatchers.IO) {
        checkActive()
        val service = ServiceProfile.routes
        if (!service.ready || profile.url.trimEnd('/') != service.hub) throw RadarNotPaired()
        val signed = PhoneIdentity.request(service.edge, "/rss/radar", request.toString().toByteArray())
        execute(reading, context, ticket, (transport ?: client).newCall(signed), 65536L, checkActive) {
            if (it.code == 409) throw RadarChanged()
            if (it.code == 404 || it.code == 503) PulseServiceError("当前网关未开启题材反馈或暂不可用")
            else error(it) {}
        }.toString(Charsets.UTF_8)
    }

    // Direct FreshRSS calls never use the device signature.
    suspend fun direct(context: Context, ticket: Long, request: okhttp3.Request,
                       transport: Call.Factory = client): String = withContext(Dispatchers.IO) {
        require(request.url.isHttps)
        val limit = if ("/stream/" in request.url.encodedPath) 8L * 1024 * 1024 else 2L * 1024 * 1024
        execute(reading, context, ticket, transport.newCall(request), limit, {
            if (!reading.active(context, ticket)) throw CancellationException("RSS 连接已变化")
        }) { response ->
            PulseServiceError(when (response.code) {
                401, 403 -> "FreshRSS 凭据已失效，请用 API 密码重新登录"
                404 -> "找不到 FreshRSS 接口，请检查站点地址和 API 开关"
                in 300..399 -> "站点要求跳转，请直接填写最终的 HTTPS 地址"
                429 -> "同步过于频繁，请稍后再试"
                else -> "FreshRSS 返回 HTTP " + response.code
            })
        }.toString(Charsets.UTF_8)
    }

    // A separate unsigned request. No cookies, redirects, server credentials or device signature.
    suspend fun publisher(context: Context, ticket: Long, url: String, image: Boolean = false,
                          transport: Call.Factory = client): ByteArray = withContext(Dispatchers.IO) {
        val request = okhttp3.Request.Builder().url(url).build()
        require(request.url.isHttps && request.url.username.isEmpty() && request.url.password.isEmpty() &&
            !GatewayImages.embeddedIn(request.url))
        execute(reading, context, ticket, transport.newCall(request), (if (image) 5L else 2L) * 1024 * 1024, {
            if (!reading.active(context, ticket)) throw CancellationException("RSS 连接已变化")
        }, if (image) Payload.Picture else Payload.Data) { response ->
            PulseServiceError(if (response.code in 300..399) "地址要求跳转，请改用最终的 HTTPS 地址"
                else "来源返回 HTTP " + response.code)
        }
    }

    // Only the reader's foreground media and article extraction use this transport. User-entered
    // subscription and account URLs retain their own explicit login and discovery paths.
    suspend fun articleResource(
        context: Context, ticket: Long, url: String, image: Boolean, transport: Call.Factory? = null,
        source: String? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        val target = ReaderWeb.address(url, image) ?: throw PulseServiceError("此链接不适合自动访问")
        val builder = okhttp3.Request.Builder().url(target)
        if (image) imageReferer(target, source)?.let { builder.header("Referer", it) }
        val request = builder.build()
        execute(reading, context, ticket, (transport ?: articleClient).newCall(request),
            (if (image) 5L else 2L) * 1024 * 1024, {
                if (!reading.active(context, ticket)) throw CancellationException("RSS 阅读已停用")
            }, if (image) Payload.Picture else Payload.Article) { PulseServiceError("原站暂时不可用") }
    }

    private suspend fun execute(
        group: Group, context: Context, ticket: Long, call: Call, max: Long,
        checkActive: () -> Unit, payload: Payload = Payload.Data,
        failure: (Response) -> PulseServiceError,
    ): ByteArray {
        val bytes = suspendCancellableCoroutine<ByteArray> { continuation ->
            synchronized(this@RssRequests) {
                checkActive()
                group.pending.add(call)
            }
            fun finish() = synchronized(this@RssRequests) { group.pending.remove(call) }
            continuation.invokeOnCancellation {
                call.cancel()
                finish()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finish()
                    continuation.resumeWithException(if (!group.active(context, ticket)) CancellationException("RSS 已取消") else e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            if (!it.isSuccessful || payload == Payload.GatewayPicture && it.code != 200) throw failure(it)
                            val body = it.body ?: throw PulseServiceError("服务未返回数据")
                            val mime = body.contentType()
                            if (payload == Payload.GatewayPicture &&
                                (mime == null || mime.type != "image" || mime.subtype !in imageTypes))
                                throw PulseServiceError("网关未提供受支持的图片")
                            if (payload == Payload.Picture && mime?.type != "image") throw PulseServiceError("来源未提供图片")
                            if (payload == Payload.Article && mime?.let { type ->
                                    type.type == "text" && type.subtype in setOf("html", "plain") ||
                                        type.type == "application" && type.subtype == "xhtml+xml"
                                } != true) throw PulseServiceError("原站未提供可读网页")
                            if (body.contentLength() > max) throw PulseServiceError("内容过大")
                            val source = body.source()
                            if (source.request(max + 1)) throw PulseServiceError("订阅响应过大，请缩小范围")
                            source.readByteArray()
                        }
                        checkActive()
                        continuation.resume(result)
                    } catch (e: Exception) {
                        continuation.resumeWithException(e)
                    } finally {
                        finish()
                    }
                }
            })
        }
        checkActive()
        return bytes
    }
}
