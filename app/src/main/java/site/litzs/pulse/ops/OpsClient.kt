package site.litzs.pulse.ops

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import site.litzs.pulse.data.PhoneIdentity

internal class OpsAuthException : IOException("巡检授权已失效")

/**
 * Bound-phone EDGE reads only. No query strings, no redirects, no replay, at most 512 KiB,
 * and all in-flight calls can be revoked on logout/module disable.
 */
internal object OpsClient {
    private val http =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(16, TimeUnit.SECONDS)
            .build()
    private val active = ConcurrentHashMap<String, Call>()

    fun cancelAll() {
        val calls = active.values.toList()
        active.clear()
        calls.forEach { runCatching { it.cancel() } }
    }

    fun cancel(key: String) {
        active.remove(key)?.let { runCatching { it.cancel() } }
    }

    private fun validatePath(path: String) {
        require(
            path.startsWith("/ops/v1/") &&
                !path.contains("..") &&
                !path.contains("?") &&
                !path.contains("#")
        ) { "无效巡检路由" }
    }

    suspend fun get(path: String, key: String): String {
        validatePath(path)
        val request =
            try {
                PhoneIdentity.request(PhoneIdentity.EDGE, path)
            } catch (_: Exception) {
                throw IOException("巡检服务尚未就绪")
            }
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            val previous = active.put(key, call)
            previous?.let { runCatching { it.cancel() } }
            continuation.invokeOnCancellation {
                if (active[key] === call) active.remove(key)
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (active[key] === call) active.remove(key)
                        continuation.resumeWith(Result.failure(IOException("无法连接巡检服务")))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (active[key] === call) active.remove(key)
                        val result = runCatching { readResponse(response) }
                        continuation.resumeWith(result)
                    }
                }
            )
        }
    }

    private fun readResponse(response: Response): String =
        response.use {
            if (it.code == 401 || it.code == 403) throw OpsAuthException()
            if (it.code != 200) throw IOException("巡检服务暂不可用")
            if (it.isRedirect) throw IOException("巡检服务拒绝重定向")
            val body = it.body ?: throw IOException("巡检响应为空")
            val declared = body.contentLength()
            if (declared > OpsPolicy.MAX_RESPONSE_BYTES) throw IOException("巡检响应过大")
            val input = body.byteStream()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > OpsPolicy.MAX_RESPONSE_BYTES) throw IOException("巡检响应过大")
                output.write(buffer, 0, read)
            }
            output.toByteArray().decodeToString()
        }
}
