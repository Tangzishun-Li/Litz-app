package site.litzs.pulse.sync

import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal val syncKinds = linkedMapOf(
    "book" to "公开书架",
    "position" to "阅读位置",
    "playlist" to "本地歌单",
    "history" to "最近播放",
    "read" to "RSS 已读",
    "star" to "RSS 星标",
    "interest" to "兴趣馆收藏",
    "favorites" to "喜欢的音乐",
    "queue" to "播放队列与位置",
)

/** Only a value explicitly set to null represents deletion. Absence from a scan never does. */
internal class SyncItem(val id: String, val modifiedMs: Long, val value: JSONObject?)

internal interface SyncSource {
    suspend fun scope(kind: String): String?
    suspend fun scan(kind: String, scope: String): List<SyncItem>
    suspend fun apply(kind: String, scope: String, item: SyncItem, expected: SyncItem?): Boolean
    fun canSend(kind: String, scope: String, item: SyncItem): Boolean = accepts(kind, scope, item)
    fun appliedProjection(kind: String, source: SyncItem): SyncItem = source
    fun accepts(kind: String, scope: String, item: SyncItem): Boolean = true
}

internal class SyncFault(val hint: String, val stop: Boolean = false) : Exception()

internal fun JSONObject.number(name: String): Long {
    val v = get(name)
    require(v is Int || v is Long)
    return (v as Number).toLong().also { require(it >= 0L) }
}

private val hex16 = Regex("[0-9a-f]{32}")
private val hex32 = Regex("[0-9a-f]{64}")
private val digits = "0123456789abcdef"
private fun ByteArray.hex() = buildString(size * 2) {
    for (byte in this@hex) {
        append(digits[(byte.toInt() ushr 4) and 15])
        append(digits[byte.toInt() and 15])
    }
}

private fun ByteArray.base64(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun String.unbase64(): ByteArray = Base64.getUrlDecoder().decode(this).also {
    require(it.base64() == this)
}
private val random = SecureRandom()
private fun noise(size: Int) = ByteArray(size).also { random.nextBytes(it) }

// Server order and JSONObject insertion order can differ. Only semantic changes dirty an item.
private fun stable(value: Any?, depth: Int = 0): String {
    require(depth <= 32)
    return when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + stable(value.get(it), depth + 1)
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") {
            stable(value.get(it), depth + 1)
        }
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Number -> JSONObject.numberToString(value)
        else -> error("Invalid sync value")
    }
}

internal class SyncCipher(secret: String) {
    private val encryption: SecretKeySpec
    private val index: SecretKeySpec

    init {
        require(secret.length == 86)
        val raw = secret.unbase64()
        try {
            require(raw.size == 64)
            encryption = SecretKeySpec(raw, 0, 32, "AES")
            index = SecretKeySpec(raw, 32, 32, "HmacSHA256")
        } finally {
            raw.fill(0)
        }
    }

    companion object {
        fun generate() = noise(64).base64()
    }

    private fun sign(bytes: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(index)
        doFinal(bytes).hex()
    }

    fun check() = sign("litz-sync-key-v1\n".toByteArray() + encryption.encoded)
    fun key(kind: String, id: String) = sign("$kind\n$id".toByteArray())
    fun stamp(item: SyncItem) = sign(("litz-sync-value-v1\n" + stable(item.value)).toByteArray())
    fun namespace(vault: String, kind: String, scope: String) =
        sign("litz-sync-local-v1\n$vault\n$kind\n$scope".toByteArray())

    private fun aad(vault: String, kind: String, key: String, base: Long, op: String) =
        "litz-sync-v1\n$vault\n$kind\n$key\n$base\n$op".toByteArray()

    fun seal(vault: String, kind: String, base: Long, item: SyncItem): JSONObject {
        require(vault.matches(hex16) && kind in syncKinds && base >= 0)
        require(item.id.matches(syncId(kind)) && item.modifiedMs in 1..253402300799999L)
        val key = key(kind, item.id)
        val op = noise(16).hex()
        val clear = JSONObject().put("id", item.id).put("modified_ms", item.modifiedMs)
            .put("deleted", item.value == null).put("value", item.value ?: JSONObject.NULL)
            .toString().toByteArray()
        try {
            if (clear.size > 49152 - 28) throw Oversize()
            val iv = noise(12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, encryption, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad(vault, kind, key, base, op))
            return JSONObject().put("kind", kind).put("key", key).put("base", base)
                .put("op", op).put("box", (iv + cipher.doFinal(clear)).base64())
        } finally {
            clear.fill(0)
        }
    }

    class Oversize : Exception()

    fun open(vault: String, kind: String, row: JSONObject): SyncItem {
        require(vault.matches(hex16) && kind in syncKinds && row.get("kind") == kind)
        val key = row.get("key") as String
        val op = row.get("op") as String
        val base = row.number("base")
        require(key.matches(hex32) && op.matches(hex16))
        val box = row.get("box") as String
        require(box.length in 39..65536)
        val data = box.unbase64()
        require(data.size in 29..49152)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, encryption, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(aad(vault, kind, key, base, op))
        val clear = cipher.doFinal(data, 12, data.size - 12)
        val body = try { JSONObject(clear.decodeToString(throwOnInvalidSequence = true)) }
        finally { clear.fill(0) }
        val id = body.get("id") as String
        val modified = body.number("modified_ms")
        require(id.matches(syncId(kind)) && modified in 1..253402300799999L && key == this.key(kind, id))
        val raw = body.get("value")
        val deleted = body.get("deleted") as Boolean
        require(if (deleted) raw === JSONObject.NULL else raw is JSONObject)
        return SyncItem(id, modified, raw as? JSONObject)
    }
}

internal fun syncAddress(entered: String): String {
    val text = entered.trim()
    require(text.length in 1..2048 && '\\' !in text && text.none { it.isWhitespace() })
    val raw = URI(text)
    val root = "/litz-sync/v1/"
    require(raw.scheme == "https" && !raw.host.isNullOrEmpty() && raw.rawUserInfo == null &&
        raw.rawQuery == null && raw.rawFragment == null && (raw.port == -1 || raw.port in 1..65535))
    require(raw.rawPath in setOf("", "/", root, root.dropLast(1)))
    return text.toHttpUrl().newBuilder().encodedPath(root).build().toString()
}

internal fun interface SyncRelay {
    suspend fun post(action: String, body: JSONObject): JSONObject
}

/** Separate client, no shared gateway identity, cookies, caches, tracing or redirects. */
internal class HttpsRelay(endpoint: String, private val token: String?) : SyncRelay {
    private val base = syncAddress(endpoint)

    private companion object {
        val http = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(24, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun post(action: String, body: JSONObject): JSONObject {
        require(action in setOf("pair", "invite", "devices", "revoke", "cancel", "pull", "push", "wait"))
        require((action == "pair") == (token == null))
        val request = Request.Builder().url(base + action)
            .apply { if (token != null) header("Authorization", "Bearer $token") }
            .header("Cache-Control", "no-store")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { result ->
            val call = http.newCall(request)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    result.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    result.resumeWith(runCatching { response.use { decode(action, it) } })
                }
            })
        }
    }

    private fun decode(action: String, response: Response): JSONObject {
        val pairing = action == "pair"
        when (response.code) {
            200 -> Unit
            401 -> throw SyncFault(if (pairing) "配对码已用过或失效，请重新获取。" else
                "设备授权失效。请保留空间密钥和待同步内容，先不要移除本机连接。如服务刚从备份恢复，请在「设备与密钥」中选择「服务恢复后重新配对」。否则请联系管理员核对设备授权。", true)
            403 -> throw SyncFault(if (pairing) "请核对原空间密钥和配对码。" else "这台设备没有此操作权限。", true)
            409 -> when (action) {
                "pair", "invite" -> throw SyncFault("同步空间已达设备上限，请先撤销不用的设备。")
                "push" -> Unit
                else -> throw syncRollback()
            }
            413 -> throw SyncFault("同步空间或单项已超出容量，请检查自建服务。", true)
            429 -> throw SyncFault("请求较多，将稍后再试。")
            in 500..599 -> throw SyncFault("同步服务暂不可用。")
            else -> throw SyncFault("请核对同步服务地址与协议版本。", true)
        }
        val source = response.body!!.source()
        // Bound the decoded response, including a chunked or gzip encoded body.
        require(!source.request(if (action == "pull") 1_153_435L else 131_073L))
        val json = JSONObject(source.readByteArray().decodeToString(throwOnInvalidSequence = true))
        if (response.code == 409 && !json.has("current")) throw syncRollback()
        if (response.code == 200 && action == "push") require(!json.has("current"))
        return json
    }
}

internal fun syncRollback() = SyncFault("服务端版本回退。已暂停同步，请先恢复完整数据再继续。", true)
