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
import org.json.JSONObject
import site.litzs.pulse.BuildConfig

internal data class Release(val name: String, val download: String, val digest: String, val bytes: Long, val asset: Long = 0L)

internal object Releases {
    const val PROJECT = "https://github.com/Tangzishun-Li/Litz-app"
    const val PAGE = "$PROJECT/releases"
    const val GUIDE = "$PROJECT/blob/main/docs/server.md"
    private const val API = "https://api.github.com/repos/Tangzishun-Li/Litz-app/releases/latest"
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
    fun verify(c: Context, file: File, target: String) {
        val own=c.packageManager.getPackageInfo(c.packageName,flags)
        val next=c.packageManager.getPackageArchiveInfo(file.absolutePath,flags) ?: error("无法解析安装包")
        fun code(p:PackageInfo)=if(Build.VERSION.SDK_INT>=28)p.longVersionCode else p.versionCode.toLong()
        require(next.packageName==own.packageName && code(next)>code(own) && next.versionName==target) { "版本或包名不匹配" }
        require(signatures(own).isNotEmpty() && signatures(own)==signatures(next)) { "安装包签名不一致" }
    }
    private val version=Regex("[0-9]{1,5}(\\.[0-9]{1,5}){1,2}")
    fun newer(release: String, current:String=BuildConfig.VERSION_NAME):Boolean {
        if(!version.matches(release) || !version.matches(current)) return false
        val a=release.split('.').map{it.toInt()}
        val b=current.split('.').map{it.toInt()}
        for(i in 0..2) {
            val diff=(a.getOrNull(i)?:0)-(b.getOrNull(i)?:0)
            if(diff!=0)return diff>0
        }
        return false
    }
    fun parse(json:JSONObject,current:String=BuildConfig.VERSION_NAME):Release? {
        if(json.optBoolean("draft")||json.optBoolean("prerelease"))return null
        val tag=json.getString("tag_name")
        val v=tag.removePrefix("v")
        if(!newer(v,current))return null
        val items=json.getJSONArray("assets")
        val name="Litz-$v.apk"
        val file=(0 until items.length()).map { items.getJSONObject(it) }.singleOrNull{ it.optString("name")==name } ?: error("缺少正式安装包")
        val url=file.getString("browser_download_url")
        val hash=file.optString("digest").removePrefix("sha256:").lowercase()
        val bytes=file.getLong("size")
        require(url=="$PAGE/download/$tag/$name" && hash.matches(Regex("[a-f0-9]{64}")) && bytes in 1L..(300L shl 20))
        return Release(v,url,hash,bytes,file.optLong("id",0L).coerceAtLeast(0L))
    }
    suspend fun latest():Release?=withContext(Dispatchers.IO){
        try {
            metadata(Request.Builder().url(API).header("Accept","application/vnd.github+json").build())
        } catch (e: CancellationException) { throw e }
        catch (e:Exception) {
            if(!ServiceProfile.routes.ready) throw e
            metadata(PhoneIdentity.request(PhoneIdentity.EDGE,"/updates/latest"),privateRequest=true)
        }
    }
    private fun metadata(request:Request,privateRequest:Boolean=false):Release? {
        val client=if(privateRequest)net.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build() else net
        return client.newCall(request).execute().use { response ->
            if(!response.isSuccessful)throw IOException()
            val src=checkNotNull(response.body).source()
            require(!src.request(1024L*1024+1))
            parse(JSONObject(src.readUtf8()))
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
