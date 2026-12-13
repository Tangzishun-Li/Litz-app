package site.litzs.pulse.data

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody

internal class BackupHttp(val status:Int):IOException()

/** Explicit HTTPS PUT and GET to a single WebDAV file. No redirects, cookies or credential cache. */
internal class ArchiveServer(url:String,user:String,credential:String,client:OkHttpClient=OkHttpClient()) {
    private val endpoint=ServiceRoutes.endpoint(url).let{if(it.endsWith(".zip",true))it else it+"/Litz-backup.zip"}
    private val auth=if(user.isBlank()) "Bearer "+credential else Credentials.basic(user.trim(),credential,Charsets.UTF_8)
    private val http=client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .connectTimeout(15,TimeUnit.SECONDS).readTimeout(75,TimeUnit.SECONDS)
        .writeTimeout(75,TimeUnit.SECONDS).callTimeout(45,TimeUnit.MINUTES).build()
    init {require(credential.isNotBlank()&&user.none{it==':'||it.isISOControl()}&&credential.none{it.isISOControl()})}
    private fun request()=Request.Builder().url(endpoint).header("Authorization",auth).header("Cache-Control","no-store")
    suspend fun upload(c:Context,password:CharArray,opt:ArchiveOptions,replace:Boolean=false)=withContext(Dispatchers.IO){
        val tmp=File.createTempFile("litz-upload-",".zip",c.cacheDir)
        try{
            val report=tmp.outputStream().use{LocalArchive.write(c,it,password,opt)}
            val b=request().put(tmp.asRequestBody("application/zip".toMediaType()))
            if(!replace)b.header("If-None-Match","*")
            http.newCall(b.build()).execute().use{res->
                if(!res.isSuccessful)throw BackupHttp(res.code)
                report+"，已上传"
            }
        }finally{tmp.delete()}
    }
    suspend fun download(c:Context,password:CharArray)=withContext(Dispatchers.IO){
        http.newCall(request().get().build()).execute().use{res->
            if(!res.isSuccessful)throw BackupHttp(res.code)
            val body=checkNotNull(res.body)
            require(body.contentLength()<=17L shl 30)
            LocalArchive.inspect(c,body.byteStream(),password)
        }
    }
}
