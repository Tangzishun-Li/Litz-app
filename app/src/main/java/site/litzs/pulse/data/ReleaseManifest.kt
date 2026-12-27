package site.litzs.pulse.data

import java.io.IOException
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal class ReleaseBlocked(val reason: String) : IOException(reason)

/** Only public asset GETs use this interceptor. API metadata and signed mirror requests never redirect. */
internal object ReleaseRedirects : Interceptor {
    fun allowed(location: String): Boolean {
        val url = location.toHttpUrlOrNull() ?: return false
        return location == url.toString() && url.isHttps && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
            url.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        repeat(4) {
            val response = chain.proceed(request)
            if (!response.isRedirect) return response
            val location = response.use { it.header("Location") }.orEmpty()
            if (!allowed(location)) throw IOException("Unexpected release redirect")
            request = request.newBuilder().url(location).build()
        }
        throw IOException("Too many release redirects")
    }
}

internal typealias ReadIndex = (String, Long) -> ByteArray

/** v1 has a fixed, compact ASCII encoding. URLs and permissions never come from the index. */
internal object ReleaseManifest {
    const val FILE = "Litz-release.json"
    private const val LIMIT = 32L * 1024
    private val digestPattern = Regex("sha256:[a-f0-9]{64}")
    private val desktopSuffix = Regex("preview[.][1-9][0-9]{0,4}")

    private fun JSONObject.integer(key: String): Long = when (val value = get(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Invalid number")
    }

    private data class Asset(val url: String, val size: Long, val digest: String, val id: Long)

    private fun asset(row: JSONObject, name: String, limit: Long, legacy: Boolean = false): Asset {
        val items = row.getJSONArray("assets")
        val item = (0 until items.length()).map { items.getJSONObject(it) }.single { it.opt("name") == name }
        require(item.opt("state") == "uploaded" || legacy && !item.has("state"))
        val url = "${Releases.PAGE}/download/${row.getString("tag_name")}/$name"
        val digest = item.getString("digest")
        val size = item.integer("size")
        require(item.opt("browser_download_url") == url && digestPattern.matches(digest) && size in 1L..limit)
        val id = if (item.has("id")) item.integer("id").coerceAtLeast(0) else 0L
        return Asset(url, size, digest.drop(7), id)
    }

    fun apk(row: JSONObject, version: String): Release {
        val file = asset(row, "Litz-$version.apk", 300L shl 20, legacy = true)
        return Release(version, file.url, file.digest, file.size, file.id)
    }

    fun check(row: JSONObject, apk: Release, read: ReadIndex?): Release {
        val assets = row.getJSONArray("assets")
        if ((0 until assets.length()).none { assets.getJSONObject(it).opt("name") == FILE }) return apk
        try {
            require(row.opt("draft") == false && row.opt("prerelease") == (apk.channel != null))
            val index = asset(row, FILE, LIMIT)
            val raw = requireNotNull(read)(index.url, index.size)
            val sha = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
            require(raw.size.toLong() == index.size && index.digest == sha)
            return apk.copy(versionCode = validate(row, raw.decodeToString(), apk))
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: ReleaseBlocked) {
            throw e
        } catch (_: Exception) {
            throw ReleaseBlocked("发布清单或附件校验失败，已停止更新。请稍后重新检查。")
        }
    }

    private fun validate(row: JSONObject, text: String, apk: Release): Long {
        // Bound nesting before invoking Android's lenient JSON parser.
        require(text.count { it == '{' } <= 4 && text.count { it == '[' } <= 3)
        val doc = JSONObject(text)
        require(canonical(doc) == text)
        require(doc.length() == 6 && doc.integer("schema") == 1L &&
            doc.opt("repository") == "Tangzishun-Li/Litz-app" && doc.opt("tag") == "v${apk.name}")
        val services = doc.getJSONArray("optionalServices")
        if (doc.getJSONArray("requiredServices").length() != 0 || services.length() != 2 ||
            services.opt(0) != "desktop-grants-v2" || services.opt(1) != "sync-grants-v2")
            throw ReleaseBlocked("此版本的服务要求无法确认。原有功能和授权保持不变。")
        val packages = doc.getJSONArray("packages")
        require(packages.length() in 1..3)
        val seen = mutableSetOf<String>()
        var androidCode: Long? = null
        for (i in 0 until packages.length()) {
            val p = packages.getJSONObject(i)
            val platform = p.getString("platform")
            require(p.length() == 9 && seen.add(platform))
            val code = p.integer("versionCode")
            val version = p.getString("version")
            val android = platform == "android"
            val name = if (android) {
                if (p.opt("arch") != "universal" || p.integer("minOs") != 26L)
                    throw ReleaseBlocked("没有与当前 Android 系统或架构匹配的安装包。")
                require(version == apk.name && code in 1L..2_100_000_000L)
                androidCode = code
                "Litz-$version.apk"
            } else {
                val base = apk.name.substringBefore('-')
                require(code == 0L && base.count { it == '.' } == 2 && version.startsWith("$base-") &&
                    desktopSuffix.matches(version.substringAfter('-')))
                val suffix = when (platform) {
                    "windows" -> {
                        require(p.opt("arch") == "x64" && p.integer("minOs") == 0L)
                        "Windows-x64"
                    }
                    "macos" -> {
                        require(p.opt("arch") == "arm64" && p.integer("minOs") == 14L)
                        "macOS-arm64"
                    }
                    else -> error("Unknown platform")
                }
                "Litz-Desktop-$version-$suffix.zip"
            }
            val channel = if (android && apk.channel == null) "stable" else "preview"
            require(p.opt("channel") == channel && p.opt("name") == name)
            val source = asset(row, name, if (android) 300L shl 20 else 512L shl 20)
            require(p.integer("size") == source.size && p.opt("sha256") == source.digest)
        }
        return requireNotNull(androidCode)
    }

    // Round trip detects duplicate fields, trailing input, non-integer numbers and coerced JSON.
    private fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            canonical(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is Int, is Long -> value.toString()
        is String -> {
            require(value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-./" })
            "\"$value\""
        }
        else -> error("Unknown JSON type")
    }
}
