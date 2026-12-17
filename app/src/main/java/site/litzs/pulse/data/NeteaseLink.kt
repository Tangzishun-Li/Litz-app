package site.litzs.pulse.data

import android.content.Context
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** Only short-lived, explicitly pasted NetEase fields. No Parcelable, saver or printable value. */
internal class NeteaseInput private constructor(private val chars: CharArray, val fields: Int) {
    fun clear() = chars.fill('\u0000')

    fun consume(): String {
        check(chars.isNotEmpty() && chars[0] != '\u0000')
        return String(chars).also { clear() }
    }

    companion object {
        private val names = listOf("MUSIC_U", "__csrf", "MUSIC_A", "MUSIC_R_T", "MUSIC_TU",
            "NMTID", "__remember_me", "os", "osver", "appver")
        private val header = Regex("(?i)^(?:set-cookie|cookie)\\s*:\\s*")
        private val domains = setOf("music.163.com", "163.com", "y.music.163.com", "m.music.163.com")

        /** Android sends a reduced Cookie header, never the original clip or unrelated fields. */
        fun parse(input: CharSequence?): NeteaseInput? {
            if (input == null || input.length !in 1..16384) return null
            val raw = input.toString().trim().removeSurrounding("\"").removeSurrounding("'")
            val values = linkedMapOf<String, String>()
            fun take(name: String, text: String) {
                val key = name.trim()
                val value = text.trim().removeSurrounding("\"")
                require(key.matches(Regex("[a-zA-Z0-9_.$%+-]+")))
                if (key.equals("domain", true)) require(value.lowercase().removePrefix(".") in domains)
                val canonical = names.firstOrNull { it.equals(key, true) } ?: return
                if (value.isEmpty() && canonical != "MUSIC_U") return
                require(value.isNotEmpty() && value.all { it.code in 33..126 && it !in "\",;\\" })
                require(values[canonical]?.let { it == value } != false)
                values[canonical] = value
            }
            return try {
                if (raw.startsWith("[")) {
                    val rows = JSONArray(raw)
                    require(rows.length() in 1..150)
                    for (i in 0 until rows.length()) {
                        val item = rows.getJSONObject(i)
                        if (item.has("domain")) take("domain", item.getString("domain"))
                        take(item.getString("name"), item.getString("value"))
                    }
                } else {
                    for (line in raw.lineSequence()) {
                        val row = line.trim().replaceFirst(header, "").trim().removeSurrounding("\"")
                        for (part in row.split(';')) {
                            val pair = part.trim()
                            if (pair.isEmpty() || pair.lowercase() in setOf("httponly", "secure", "partitioned")) continue
                            require('=' in pair)
                            take(pair.substringBefore('='), pair.substringAfter('='))
                        }
                    }
                }
                require("MUSIC_U" in values)
                val filtered = values.entries.joinToString("; ") { it.key + "=" + it.value }
                require(filtered.length <= 3500)
                NeteaseInput(filtered.toCharArray(), values.size)
            } catch (_: Exception) {
                null
            }
        }
    }
}

internal class NeteaseStatus(val linked: Boolean, val ticket: String, val stamp: Long, val review: Boolean)
internal class NeteaseProblem(val hint: String) : IOException(hint)

/** A phone is bound to one HTTPS edge. Neither a pasted value nor a response chooses its destination. */
internal class NeteaseLink(
    val destination: String, private val playlists: CloudCache? = null,
    private val exchange: suspend (ByteArray) -> JSONObject,
) {
    private suspend fun post(body: JSONObject): JSONObject {
        val bytes = body.toString().toByteArray()
        try {
            if (bytes.size > 4096) throw NeteaseProblem("内容过长，请只粘贴网易云登录字段")
            val response = exchange(bytes)
            if (response.optInt("version") != 1) throw NeteaseProblem(UPGRADE)
            return response
        } finally {
            bytes.fill(0)
        }
    }

    suspend fun status(): NeteaseStatus {
        val result = post(JSONObject().put("op", "status"))
        if (!result.optBoolean("enabled")) throw NeteaseProblem("服务器未开启手机授权，可在私有音乐服务中扫码或由管理员启用")
        val ticket = result.getString("ticket")
        check(ticket.matches(Regex("[a-f0-9]{64}")))
        return NeteaseStatus(result.getBoolean("linked"), ticket, result.getLong("stamp"), result.optBoolean("review"))
    }

    suspend fun change(current: NeteaseStatus, input: NeteaseInput?) {
        require(input != null || current.linked || current.review)
        val body = JSONObject().put("op", if (input == null) "unbind" else "bind")
            .put("confirm", true).put("stamp", current.stamp).put("ticket", current.ticket)
        if (input != null) body.put("cookie", input.consume())
        try {
            suspend fun send() { check(post(body).getBoolean("linked") == (input != null)) }
            if (playlists != null) playlists.reauthorize { send() } else send()
        } finally {
            body.remove("cookie")
        }
    }

    companion object {
        const val UPGRADE = "请先升级 Litz 服务器，再使用手机授权"
        private const val PATH = "/music/netease"
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(52, TimeUnit.SECONDS)
            .readTimeout(49, TimeUnit.SECONDS).build()

        internal fun failure(status: Int, code: String): String = when (code) {
            "netease_setup" -> "请先在服务器本机初始化音乐服务"
            "netease_local" -> "手机授权只支持本机独立音乐服务"
            "netease_admin" -> "请在服务器本机核对音乐服务管理配置"
            "netease_changed" -> "授权已变更或确认已过期，请重新检查"
            "netease_format" -> "请检查网易云登录字段"
            "netease_unverified" -> "未能验证个人歌单，已恢复原授权。请检查登录是否有效"
            "netease_restored" -> "音乐服务未完成更新，已恢复原授权"
            "netease_review" -> "授权状态待核验，请在服务器上确认后重新绑定或解除"
            "engine", "netease_backend" -> "音乐服务暂时不可用，请检查服务后重试"
            else -> when (status) {
                404, 405, 501 -> UPGRADE
                401, 403 -> "请先检查手机配对和系统时间"
                else -> "未能确认授权状态，请重新检查"
            }
        }

        fun paired(c: Context, p: Pairing): NeteaseLink {
            val edge = ServiceProfile.routes.edge
            val revision = ServiceProfile.revision.value
            fun attached() = Part.MUSIC.enabled(c) && Seoul.supports(p) &&
                revision == ServiceProfile.revision.value && edge == ServiceProfile.routes.edge
            return NeteaseLink(edge, CloudCache.device(c)) { bytes ->
                withContext(Dispatchers.IO) {
                    check(attached() && ServiceRoutes.endpoint(edge) == edge)
                    val signed = PhoneIdentity.request(edge, PATH, bytes)
                    check(signed.url.isHttps && attached())
                    val reply = suspendCancellableCoroutine<JSONObject> { wait ->
                        val call = client.newCall(signed)
                        wait.invokeOnCancellation { call.cancel() }
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                wait.resumeWith(Result.failure(IOException()))
                            }

                            override fun onResponse(call: Call, response: Response) {
                                wait.resumeWith(runCatching {
                                    response.use {
                                        val raw = it.peekBody(2049).bytes()
                                        val json = if (raw.size <= 2048) runCatching {
                                            JSONObject(raw.toString(Charsets.UTF_8))
                                        }.getOrNull() else null
                                        if (it.code != 200) throw NeteaseProblem(failure(it.code, json?.optString("code").orEmpty()))
                                        json ?: throw NeteaseProblem(UPGRADE)
                                    }
                                })
                            }
                        })
                    }
                    check(attached())
                    reply
                }
            }
        }
    }
}
