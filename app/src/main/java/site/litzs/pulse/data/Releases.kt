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
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.BuildConfig

internal data class Release(val name: String, val download: String, val digest: String, val bytes: Long, val asset: Long = 0L) {
    val channel: PreviewChannel? get() = LitzVersion.read(name)?.channel
}

internal object Releases {
    const val PROJECT = "https://github.com/Tangzishun-Li/Litz-app"
    const val PAGE = "$PROJECT/releases"
    const val GUIDE = "$PROJECT/blob/main/docs/server.md"
    private const val API = "https://api.github.com/repos/Tangzishun-Li/Litz-app/releases"
    private val net by lazy { OkHttpClient.Builder().followSslRedirects(false).connectTimeout(4,TimeUnit.SECONDS).callTimeout(6,TimeUnit.SECONDS).build() }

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
    fun verify(c: Context, file: File, target: String, previewSelected: Boolean = false) {
        val own=c.packageManager.getPackageInfo(c.packageName,flags)
        val next=c.packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: error("无法解析安装包")
        fun code(p:PackageInfo)=if(Build.VERSION.SDK_INT>=28)p.longVersionCode else p.versionCode.toLong()
        require(next.packageName == own.packageName && next.versionName == target &&
            canInstallVersion(own.versionName.orEmpty(), code(own), target, code(next), previewSelected)) { "版本或包名不匹配" }
        require(signatures(own).isNotEmpty() && signatures(own)==signatures(next)) { "安装包签名不一致" }
    }
    fun newer(release: String, current: String = BuildConfig.VERSION_NAME): Boolean {
        val stable = LitzVersion.read(release) ?: return false
        val installed = LitzVersion.read(current) ?: return false
        return stable.channel == null && stable.eligibleFrom(installed)
    }

    fun parse(json: JSONObject, current: String = BuildConfig.VERSION_NAME): Release? {
        if (listOf("draft", "prerelease").any { json.has(it) && json.opt(it) != false }) return null
        val tag = json.getString("tag_name")
        if (!tag.startsWith("v") || !newer(tag.drop(1), current)) return null
        return packageAsset(json, tag)
    }

    /** GitHub also returns drafts, old trains and unrelated attachments. Ignore malformed
     * rows independently. An ambiguous tag never gets an installation action. */
    fun parsePreviews(rows: JSONArray): List<Release> {
        val parsed = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            if (row.opt("prerelease") != true || row.opt("draft") != false) return@mapNotNull null
            val tag = row.optString("tag_name")
            if (!tag.startsWith("v") || LitzVersion.read(tag.drop(1))?.channel == null)
                return@mapNotNull null
            runCatching { packageAsset(row, tag) }.getOrNull()
        }
        return parsed.groupBy { it.name }.values.mapNotNull { it.singleOrNull() }
            .groupBy { it.channel }.values.mapNotNull { group ->
                group.maxWithOrNull { a, b ->
                    checkNotNull(LitzVersion.read(a.name)).compareBase(checkNotNull(LitzVersion.read(b.name)))
                }
            }.sortedBy { it.channel?.ordinal }
    }

    private fun packageAsset(json: JSONObject, tag: String): Release {
        val v = tag.drop(1)
        val items=json.getJSONArray("assets")
        val name="Litz-$v.apk"
        val file=(0 until items.length()).map { items.getJSONObject(it) }.singleOrNull{ it.optString("name")==name } ?: error("缺少唯一的安装包")
        require(file.optString("state","uploaded") == "uploaded")
        val url=file.getString("browser_download_url")
        val digest=file.getString("digest")
        require(digest.startsWith("sha256:"))
        val hash=digest.removePrefix("sha256:").lowercase()
        val bytes = when (val size = file.get("size")) {
            is Int -> size.toLong()
            is Long -> size
            else -> error("安装包大小无效")
        }
        require(url=="$PAGE/download/$tag/$name" && hash.matches(Regex("[a-f0-9]{64}")) && bytes in 1L..(300L shl 20))
        return Release(v,url,hash,bytes,file.optLong("id",0L).coerceAtLeast(0L))
    }
    suspend fun latest():Release?=withContext(Dispatchers.IO){
        try {
            parse(JSONObject(metadata(publicRequest(API + "/latest"))))
        } catch (e: CancellationException) { throw e }
        catch (e:Exception) {
            if(!ServiceProfile.routes.ready) throw e
            parse(JSONObject(metadata(PhoneIdentity.request(PhoneIdentity.EDGE,"/updates/latest"), privateRequest = true)))
        }
    }
    private fun publicRequest(url: String) =
        Request.Builder().url(url).header("Accept", "application/vnd.github+json").build()

    // Explicitly requested only. The stable startup check never contacts this endpoint.
    suspend fun previews(): List<Release> = withContext(Dispatchers.IO) {
        try {
            parsePreviews(JSONArray(metadata(publicRequest(API + "?per_page=30"))))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (!ServiceProfile.routes.ready) throw e
            val request = PhoneIdentity.request(PhoneIdentity.EDGE, "/updates/previews")
            parsePreviews(JSONArray(metadata(request, privateRequest = true)))
        }
    }

    private fun metadata(request: Request, privateRequest: Boolean = false): String {
        val client=if(privateRequest)net.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build() else net
        return client.newCall(request).execute().use { response ->
            if(!response.isSuccessful)throw IOException()
            val src=checkNotNull(response.body).source()
            require(!src.request(2L * 1024 * 1024 + 1))
            src.readUtf8()
        }
    }
    fun install(c:Context, file:File) {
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
