package site.litzs.pulse.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*

internal data class Article(val local:String=UUID.randomUUID().toString(),val site:String="",
    val id:String="", val version:Int=0,val title:String="",val text:String="",val kind:String="post",
    val slug:String="",val folder:String="",val meta:String="{}",val published:Boolean=false,
    val stamp:String=Instant.now().toString()) {
    fun toDocument() = JSONObject().put("kind",kind).put("slug",slug).put("folder",folder)
        .put("title",title).put("body",text).put("meta",JSONObject(meta)).put("version",version)
    fun packet()=toDocument().put("site",site).put("id",id).put("local",local)
        .put("updated_at",stamp).put("published",published)
    val label get()=if(kind=="wiki")"知识库" else "文章"
    companion object {
        fun parse(j:JSONObject,endpoint:String,uid:String=UUID.randomUUID().toString()):Article {
            val id=j.optString("id")
            require(id.isEmpty()||id.matches(Regex("[0-9a-zA-Z_-]{1,100}")))
            require(uid.matches(Regex("[0-9a-f-]{36}")))
            return Article(uid,endpoint,id,j.optInt("version"),j.optString("title"),j.optString("body"),
                j.optString("kind","post"),j.optString("slug"),j.optString("folder"),
                j.optJSONObject("meta")?.toString()?:"{}",j.optBoolean("published")||j.optJSONObject("published")!=null,
                j.optString("updated_at"))
        }
    }
}

internal object Drafts {
    private val mutex=Mutex()
    private fun dir(c:Context)=File(c.filesDir,"litz-drafts").apply{mkdirs()}
    private fun file(c:Context,d:Article):File{
        require(d.local.matches(Regex("[0-9a-f-]{36}")))
        return File(dir(c),d.local+".json")
    }
    suspend fun save(c:Context,d:Article)=withContext(Dispatchers.IO){
        mutex.withLock{
            val af=AtomicFile(file(c,d))
            val out=af.startWrite()
            try {out.write(d.copy(stamp=Instant.now().toString()).packet().toString().toByteArray())
                af.finishWrite(out)}
            catch(e:Exception){af.failWrite(out); throw e}
        }
    }
    suspend fun discard(c:Context,d:Article)=withContext(Dispatchers.IO){mutex.withLock{AtomicFile(file(c,d)).delete()}}
    suspend fun list(c:Context)=withContext(Dispatchers.IO){mutex.withLock{
        dir(c).listFiles().orEmpty().filter{it.extension=="json" && it.length()<=16000000}.mapNotNull{
            runCatching{
                val j=JSONObject(AtomicFile(it).readFully().decodeToString())
                Article.parse(j,j.optString("site"),it.nameWithoutExtension)
            }.getOrNull()
        }.sortedByDescending{it.stamp}
    }}
}

internal class StudioError(message:String):Exception(message)

/** Per-origin, memory-only session. Never send a password or session through the monitoring service. */
internal class BlogStudio private constructor(val site:String,private val client:OkHttpClient){
    @Volatile private var signed=false
    val usingPhone get()=signed
    companion object{
        @Volatile var active: BlogStudio?=null
            private set
        fun create(raw:String,client: OkHttpClient = OkHttpClient()):BlogStudio{
            val url=ServiceRoutes.endpoint(raw).toHttpUrl()
            require(url.encodedPath=="/"){"只需填网站首页的 HTTPS 地址"}
            return BlogStudio(url.toString().trimEnd('/'),client.newBuilder().retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
                .callTimeout(22,TimeUnit.SECONDS).build())
        }
        fun phoneSite():String? {
            val routes=ServiceProfile.routes
            if(!routes.ready) return null
            val origin=routes.hub.toHttpUrl().newBuilder().encodedPath("/").build().toString().trimEnd('/')
            return ServiceProfile.previous("blog").trimEnd('/').takeIf { it==origin }
        }
        suspend fun connectPhone(c:Context, client:OkHttpClient=OkHttpClient()):List<Article> = withContext(Dispatchers.IO) {
            val repo=SettingsRepository(c)
            check(Part.BLOG.enabled(c) && repo.registered() && repo.current().pairing?.url==PhoneIdentity.HUB)
            val studio=create(phoneSite() ?: throw StudioError("原服务器没有提供博客地址"),client)
            studio.signed=true
            val result=studio.articles()
            currentCoroutineContext().ensureActive()
            if(!Part.BLOG.enabled(c) || !repo.registered()) throw StudioError("手机连接已更改")
            forget()
            active=studio
            result
        }
        fun forget(){
            active?.let{it.cookie=null;it.signed=false;it.client.dispatcher.cancelAll()}
            active=null
        }
    }
    @Volatile private var cookie:String?=null
    private suspend fun call(path:String,method:String="GET",payload:JSONObject?=null):JSONObject=withContext(Dispatchers.IO){
        val base=site+"/api/studio"
        val login=path=="/login"
        val device=signed
        val request=Request.Builder().url(base+if(device)"/device-documents" else path)
            .header("Origin",site).header("X-Studio","1").header("Accept","application/json")
            .header("Cache-Control","no-store")
        if(device) {
            check(site==phoneSite() && !login && path.startsWith("/documents"))
            val envelope=JSONObject().put("method",method).put("path",path).put("payload",payload).toString()
            val bytes=envelope.toByteArray()
            require(bytes.size<=4*1024*1024)
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val proof=PhoneIdentity.request(PhoneIdentity.HUB,"/device/blog",
                ("litz-studio-v1\n"+site+"\n"+hash).toByteArray())
            for(name in listOf("X-Pulse-Key","X-Pulse-Sig","X-Pulse-Nonce","X-Pulse-Time"))
                request.header(name,checkNotNull(proof.header(name)))
            request.post(JSONObject().put("document",envelope).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            if(!login)request.header("Cookie",cookie?:throw StudioError("请重新登录工作室"))
            if(payload!=null)request.method(method,payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        val req=request.build()
        client.newCall(req).execute().use{ res->
            currentCoroutineContext().ensureActive()
            when(res.code){
                401 -> {cookie=null;signed=false;if(active===this@BlogStudio)active=null;throw StudioError(if(device)"站点未授权这台手机，原草稿仍在本机" else if(login)"密码或动态码不正确" else "登录已过期，草稿保留在手机")}
                403 -> throw StudioError("网站不接受此来源，请核对站点和登录设置")
                409 -> throw StudioError("服务器已有新版本或链接名冲突。本机草稿已保留，请对照后再保存。")
                400 -> throw StudioError("请检查标题、文件名和目录。已发布的文章不能更改链接。")
                429 -> throw StudioError("操作过于频繁，请稍后再试")
            }
            if(!res.isSuccessful)throw StudioError("网站暂时不可用（HTTP "+res.code+"）")
            val source=checkNotNull(res.body).source()
            require(!source.request(16_000_001))
            val result=JSONObject(source.readUtf8())
            if(login){
                val pair=Cookie.parseAll(req.url,res.headers).singleOrNull{it.name=="studio_session" && it.value.isNotEmpty()}
                    ?:throw StudioError("未获得工作室会话，请核对地址")
                cookie=pair.name+"="+pair.value
            }
            result
        }
    }
    suspend fun login(password:String,code:String){
        call("/login","POST",JSONObject().put("password",password).put("code",code))
        active?.takeIf{it!==this}?.let{it.cookie=null}
        active=this
    }
    suspend fun logout(){try{if(!signed)call("/logout","POST",JSONObject())}finally{cookie=null;signed=false;if(active===this)active=null}}
    suspend fun articles():List<Article>{
        val a=call("/documents").getJSONArray("items")
        return List(a.length()){a.getJSONObject(it)}.filter{it.optInt("deleted")==0 && !it.optBoolean("deleted")}.map{ Article.parse(it,site) }
    }
    private fun path(d:Article):String{
        require(d.site==site && d.id.matches(Regex("[0-9a-zA-Z_-]{1,100}")))
        return "/documents/"+d.id
    }
    suspend fun read(d:Article) = Article.parse(call(path(d)),site,d.local)
    suspend fun versions(d:Article):List<Pair<Long,Int>>{
        val a=call(path(d)+"/revisions").getJSONArray("items")
        return List(a.length()){a.getJSONObject(it).let { it.getLong("id") to it.getInt("version") }}
    }
    suspend fun revision(d:Article,rev:Long):Article{
        val old=Article.parse(call(path(d)+"/revisions/"+rev),site,d.local)
        // Keep current route, id and conflict token. Viewing history never changes the website.
        return d.copy(text=old.text,title=old.title,meta=old.meta)
    }
    suspend fun submit(d:Article,publish:Boolean):Article{
        require(d.title.isNotBlank() && (d.site.isEmpty() || d.site==site))
        val obj=d.toDocument().put("action",if(publish)"publish" else "save")
        val result=if(d.id.isBlank())call("/documents","POST",obj) else call(path(d),"PUT",obj)
        return Article.parse(result,site,d.local)
    }
}
