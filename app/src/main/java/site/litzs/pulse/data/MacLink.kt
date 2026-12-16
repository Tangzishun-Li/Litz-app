package site.litzs.pulse.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONObject

internal enum class MacAction(val wire: String) {
    STATUS("status"), ISSUE("issue"), CANCEL("cancel"), REVOKE("revoke")
}

// Deliberately no generated toString or serializable/saved state. The desktop gets
// its own credential directly from the server, never a copy of the phone's key.
internal class MacStatus(val enabled: Boolean, val expiresAt: Long, val code: String? = null)
internal class MacLinkFailure(val hint: String) : Exception()

internal class MacLink(
    val edge: String,
    private val send: suspend (String) -> String,
) {
    init { require(edge == ServiceRoutes.endpoint(edge)) }
    // The desktop client deliberately never guesses an unfamiliar proxy path.
    val canIssue = edge.toHttpUrl().encodedPath == "/pulse-edge"

    suspend fun request(action: MacAction): MacStatus {
        require(action != MacAction.ISSUE || canIssue)
        val raw = send(JSONObject().put("action", action.wire).toString())
        require(raw.length <= 4096)
        val reply = JSONObject(raw)
        val enabled = reply.get("enabled") as Boolean
        val expiry = reply.get("expiresAt")
        require(expiry is Long || expiry is Int)
        val ends = (expiry as Number).toLong()
        require(ends in 0..253402300799L)
        val code = if (action == MacAction.ISSUE) {
            require(ends > System.currentTimeMillis() / 1000L)
            (reply.get("code") as String).also { require(it.matches(Regex("[A-Z2-7]{20}"))) }
        } else {
            require(!reply.has("code"))
            if (action != MacAction.STATUS) require(ends == 0L)
            if (action == MacAction.REVOKE) require(!enabled)
            null
        }
        return MacStatus(enabled, ends, code)
    }

    companion object {
        fun from(settings: SettingsState): MacLink? {
            val routes = ServiceProfile.routes
            if (!settings.servicesReady || !Seoul.supports(settings.pairing)) return null
            return MacLink(routes.edge) { json ->
                withContext(Dispatchers.IO) {
                    check(ServiceProfile.routes == routes)
                    val signed = PhoneIdentity.request(routes.edge, "/desktop/link", json.toByteArray())
                    val response = suspendCancellableCoroutine<String> { wait ->
                        val call = Seoul.desktopCall(signed)
                        wait.invokeOnCancellation { call.cancel() }
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: java.io.IOException) {
                                wait.resumeWith(Result.failure(e))
                            }

                            override fun onResponse(call: Call, response: Response) {
                                wait.resumeWith(runCatching { parse(response) })
                            }
                        })
                    }
                    check(ServiceProfile.routes == routes)
                    response
                }
            }
        }

        private fun parse(response: Response): String = response.use {
            when (it.code) {
                200 -> Unit
                401, 403 -> throw MacLinkFailure("手机授权未通过。请检查连接设置和手机时间。")
                404, 405, 501 -> throw MacLinkFailure("此服务器尚不支持连接 Mac，请先更新服务器。")
                429 -> throw MacLinkFailure("操作过于频繁，请稍等再试。")
                else -> throw MacLinkFailure("未收到配对状态，请稍后重新查询。")
            }
            val source = checkNotNull(it.body?.source())
            require(!source.request(4097))
            source.readUtf8()
        }
    }
}
