package site.litzs.pulse.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.BuildConfig

internal data class Release(
    val name: String, val download: String, val digest: String, val bytes: Long,
    val asset: Long = 0L, val versionCode: Long? = null,
) {
    val channel: PreviewChannel? get() = LitzVersion.read(name)?.channel

    fun eligibleFrom(current: String, currentCode: Long = BuildConfig.VERSION_CODE.toLong()): Boolean {
        if (versionCode != null) return canInstallVersion(current, currentCode, name, versionCode, channel != null)
        val installed = LitzVersion.read(current) ?: return false
        return LitzVersion.read(name)?.eligibleFrom(installed) == true
    }
}

internal object Releases {
    const val PROJECT = "https://github.com/Tangzishun-Li/Litz-app"
    const val PAGE = "$PROJECT/releases"
    const val GUIDE = "$PROJECT/blob/main/docs/server.md"
    private const val API = "https://api.github.com/repos/Tangzishun-Li/Litz-app/releases"
    private val net by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
    }

    private fun sha(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    @Suppress("DEPRECATION")
    private fun signatures(pkg: PackageInfo): Set<String> {
        val certs = if (Build.VERSION.SDK_INT >= 28) pkg.signingInfo?.apkContentsSigners else pkg.signatures
        return certs.orEmpty().map { sha(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }
    @Suppress("DEPRECATION")
    private val flags: Int get() = if(Build.VERSION.SDK_INT>=28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    @Suppress("DEPRECATION")
    fun certificate(c: Context) = signatures(c.packageManager.getPackageInfo(c.packageName, flags)).sorted().joinToString("\n")
    @Suppress("DEPRECATION")
    fun verify(c: Context, file: File, target: String, previewSelected: Boolean = false, expectedCode: Long? = null) {
        val own=c.packageManager.getPackageInfo(c.packageName,flags)
        val next=c.packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: error("无法解析安装包")
        fun code(p:PackageInfo)=if(Build.VERSION.SDK_INT>=28)p.longVersionCode else p.versionCode.toLong()
        require(next.packageName == own.packageName && next.versionName == target &&
            (expectedCode == null || code(next) == expectedCode) &&
            canInstallVersion(own.versionName.orEmpty(), code(own), target, code(next), previewSelected)) { "版本或包名不匹配" }
        require(signatures(own).isNotEmpty() && signatures(own)==signatures(next)) { "安装包签名不一致" }
        require((next.applicationInfo?.minSdkVersion ?: 0) <= Build.VERSION.SDK_INT)
        ZipFile(file).use { apk ->
            val names = apk.entries().asSequence().map { it.name }
            require(supportsAbi(names, Build.SUPPORTED_ABIS.toSet())) { "安装包架构不匹配" }
        }
    }

    internal fun supportsAbi(names: Sequence<String>, supported: Set<String>): Boolean {
        val native = names.filter { it.startsWith("lib/") && it.endsWith(".so") }
            .map { it.removePrefix("lib/").substringBefore('/') }.toSet()
        return native.isEmpty() || native.any { it in supported }
    }
    fun newer(release: String, current: String = BuildConfig.VERSION_NAME): Boolean {
        val stable = LitzVersion.read(release) ?: return false
        val installed = LitzVersion.read(current) ?: return false
        return stable.channel == null && stable.eligibleFrom(installed)
    }

    fun parse(
        json: JSONObject, current: String = BuildConfig.VERSION_NAME,
        currentCode: Long = BuildConfig.VERSION_CODE.toLong(), readIndex: ReadIndex? = null,
    ): Release? {
        if (listOf("draft", "prerelease").any { json.has(it) && json.opt(it) != false }) return null
        val tag = json.getString("tag_name")
        if (!tag.startsWith("v") || !newer(tag.drop(1), current)) return null
        val apk = try {
            ReleaseManifest.apk(json, tag.drop(1))
        } catch (_: Exception) {
            throw ReleaseBlocked("未找到唯一且来源、长度和摘要有效的 Android 安装包。")
        }
        val release = ReleaseManifest.check(json, apk, readIndex)
        if (!release.eligibleFrom(current, currentCode))
            throw ReleaseBlocked("安装序号不高于当前版本，无法覆盖更新。")
        return release
    }

    /** Select at most one candidate per known channel before fetching any indexes. */
    fun parsePreviews(rows: JSONArray, readIndex: ReadIndex? = null): List<Release> {
        val parsed = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            if (row.opt("prerelease") != true || row.opt("draft") != false) return@mapNotNull null
            val tag = row.optString("tag_name")
            if (!tag.startsWith("v") || LitzVersion.read(tag.drop(1))?.channel == null)
                return@mapNotNull null
            runCatching { ReleaseManifest.apk(row, tag.drop(1)) to row }.getOrNull()
        }
        return parsed.groupBy { it.first.name }.values.mapNotNull { it.singleOrNull() }
            .groupBy { it.first.channel }.values.mapNotNull { group ->
                group.maxWithOrNull { a, b ->
                    checkNotNull(LitzVersion.read(a.first.name)).compareBase(checkNotNull(LitzVersion.read(b.first.name)))
                }
            }.map { (apk, row) -> ReleaseManifest.check(row, apk, readIndex) }.sortedBy { it.channel?.ordinal }
    }

    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val body = try {
            metadata(publicRequest("$API/latest"))
        } catch (e: IOException) {
            if (!ServiceProfile.routes.ready) throw e
            val request = PhoneIdentity.request(PhoneIdentity.EDGE, "/updates/latest")
            val hint = parse(JSONObject(metadata(request, privateRequest = true))) ?: return@withContext null
            return@withContext confirmMirror(hint)
        }
        // A published but unreadable or invalid index must never fall back to a legacy mirror.
        parse(JSONObject(body), readIndex = ::readIndex)
    }

    private fun publicRequest(url: String) =
        Request.Builder().url(url).header("Accept", "application/vnd.github+json").build()

    // Explicitly requested only. The stable startup check never contacts this endpoint.
    suspend fun previews(): List<Release> = withContext(Dispatchers.IO) {
        val body = try {
            metadata(publicRequest("$API?per_page=30"))
        } catch (e: IOException) {
            if (!ServiceProfile.routes.ready) throw e
            val request = PhoneIdentity.request(PhoneIdentity.EDGE, "/updates/previews")
            return@withContext parsePreviews(JSONArray(metadata(request, privateRequest = true)))
                .map { confirmMirror(it) }
        }
        parsePreviews(JSONArray(body), ::readIndex)
    }

    // A bound server can supply a hint or the APK bytes, never their verification authority.
    // Only a parsed Litz tag reaches this lookup. Keep no device headers on the public request.
    private fun confirmMirror(hint: Release): Release {
        val request = publicRequest("$API/tags/v" + hint.name)
        val row = JSONObject(metadata(request))
        val verified = if (hint.channel == null) parse(row, readIndex = ::readIndex)
            else parsePreviews(JSONArray().put(row), ::readIndex).singleOrNull()
        return matchMirror(hint, verified)
    }

    internal fun matchMirror(hint: Release, verified: Release?): Release {
        if (verified == null || hint.name != verified.name || hint.download != verified.download ||
            hint.digest != verified.digest || hint.bytes != verified.bytes)
            throw ReleaseBlocked("缓存信息与公开发行不一致，请重新检查更新。")
        return verified
    }

    private fun readIndex(url: String, size: Long): ByteArray {
        val client = net.newBuilder().addInterceptor(ReleaseRedirects).build()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        return client.newCall(request).execute().use { response ->
            require(response.code == 200 && response.header("Content-Encoding", "identity").equals("identity", true))
            val source = response.body.source()
            require(!source.request(size + 1))
            source.readByteArray()
        }
    }

    private fun metadata(request: Request, privateRequest: Boolean = false): String {
        val client = if (privateRequest) net.newBuilder().retryOnConnectionFailure(false).build() else net
        return client.newCall(request).execute().use { response ->
            if (response.code != 200) throw IOException()
            val src = response.body.source()
            require(!src.request(2L * 1024 * 1024 + 1))
            src.readUtf8()
        }
    }
    suspend fun install(c: Context, file: File, release: Release) {
        withContext(Dispatchers.IO) {
            if (!ReleaseDownload(c.cacheDir, release).ready(file)) throw ReleaseMismatch()
            verify(c, file, release.name, previewSelected = release.channel != null,
                expectedCode = release.versionCode)
        }
        val status = AppUpdate.state.value
        val previews = AppUpdate.previews.value
        if (status.file != file || status.release != release || release.channel != null &&
            (previews.loading || previews.unavailable || release !in previews.choices)) throw ReleaseMismatch()
        if(!c.packageManager.canRequestPackageInstalls()){
            c.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+c.packageName)))
            return
        }
        val uri=FileProvider.getUriForFile(c,c.packageName+".install",file)
        c.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri,"application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
