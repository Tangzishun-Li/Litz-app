package site.litzs.pulse.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

internal class StudioError(message:String, val status: Int? = null):Exception(message)
internal class TopicPermission(val denied: Boolean)

/** Per-origin, memory-only session. Never send a password or session through the monitoring service. */
internal class BlogStudio private constructor(val site:String,private val client:OkHttpClient){
    private val permission = MutableStateFlow(TopicPermission(false))
    val topicPermission = permission.asStateFlow()
    private fun forbidden() = StudioError("当前会话没有选题权限。请检查站点授权后重新读取。", 403)
    @Volatile private var signed=false
    val usingPhone get()=signed
    companion object{
        private val sessions = MutableStateFlow<BlogStudio?>(null)
        val session = sessions.asStateFlow()
        val active get() = sessions.value
        fun create(raw:String,client: OkHttpClient = OkHttpClient()):BlogStudio{
            val url=ServiceRoutes.endpoint(raw).toHttpUrl()
            require(url.encodedPath=="/"){"只需填网站首页的 HTTPS 地址"}
            return BlogStudio(url.toString().trimEnd('/'),client.newBuilder().retryOnConnectionFailure(false)
                .dispatcher(Dispatcher())
                .followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
                .callTimeout(22,TimeUnit.SECONDS).build())
        }
        fun phoneSite():String? {
            val routes=ServiceProfile.routes
            if(!routes.ready) return null
            val origin=routes.hub.toHttpUrl().newBuilder().encodedPath("/").build().toString().trimEnd('/')
            return ServiceProfile.previous("blog").trimEnd('/').takeIf { it==origin }
        }
        suspend fun connectPhone(c:Context, client:OkHttpClient=OkHttpClient()):List<Article> =
            connectPhoneDocuments(c, client).second

        // Keep the response tied to its originating session if another window signs in before UI dispatch.
        suspend fun connectPhoneDocuments(c:Context, client:OkHttpClient=OkHttpClient()):
            Pair<BlogStudio, List<Article>> = withContext(Dispatchers.IO) {
            val repo=SettingsRepository(c)
            check(Part.BLOG.enabled(c) && repo.registered() && repo.current().pairing?.url==PhoneIdentity.HUB)
            val studio=create(phoneSite() ?: throw StudioError("原服务器没有提供博客地址"),client)
            studio.signed=true
            val result=studio.articles()
            currentCoroutineContext().ensureActive()
            if(!Part.BLOG.enabled(c) || !repo.registered() || studio.site != phoneSite())
                throw StudioError("手机连接已更改")
            activate(studio)
            studio to result
        }
        @Synchronized private fun activate(next: BlogStudio?) {
            active?.takeIf { it !== next }?.let {
                it.cookie = null
                it.signed = false
                it.client.dispatcher.cancelAll()
            }
            sessions.value = next
        }
        fun forget() = activate(null)
    }
    @Volatile private var cookie:String?=null
    private fun expire(): Unit = synchronized(Companion) {
        cookie = null
        signed = false
        if (active === this) forget()
    }

    private suspend fun call(path:String,method:String="GET",payload:JSONObject?=null,
                             topicContext: Context? = null):JSONObject=withContext(Dispatchers.IO){
        val base=site+"/api/studio"
        val login=path=="/login"
        val device=signed
        if (topicContext != null) {
            require(topicRoute(method, path))
            checkTopicSession(topicContext)
        }
        val request=Request.Builder().url(base+if(device)"/device-documents" else path)
            .header("Origin",site).header("X-Studio","1").header("Accept","application/json")
            .header("Cache-Control","no-store")
        if(device) {
            check(site==phoneSite() && !login && (path.startsWith("/documents") || topicContext != null))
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
        if (topicContext != null) {
            val body = readTopic(topicContext, client.newCall(req))
            checkTopicSession(topicContext)
            return@withContext body
        }
        client.newCall(req).execute().use{ res->
            currentCoroutineContext().ensureActive()
            when(res.code){
                401 -> {expire();throw StudioError(if(device)"站点未授权这台手机，原草稿仍在本机" else if(login)"密码或动态码不正确" else "登录已过期，草稿保留在手机")}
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
        activate(this)
    }
    suspend fun logout() {
        synchronized(Companion) {
            if (active === this) sessions.value = null
            client.dispatcher.cancelAll()
        }
        try { if (!signed) call("/logout","POST",JSONObject()) } finally { expire() }
    }

    private suspend fun checkTopicSession(c: Context) {
        currentCoroutineContext().ensureActive()
        if (signed) {
            val repo = SettingsRepository(c)
            if (site != phoneSite() || !repo.registered() || repo.current().pairing?.url != PhoneIdentity.HUB) {
                expire()
                throw StudioError("手机连接已更改，请重新连接博客工作室。")
            }
        }
        if (active !== this || !Part.BLOG.enabled(c)) throw StudioError("博客工作室会话已更改。")
    }

    private suspend fun readTopic(c: Context, call: Call): JSONObject = suspendCancellableCoroutine { wait ->
        wait.invokeOnCancellation { call.cancel() }
        synchronized(Companion) {
            if (active !== this || !Part.BLOG.enabled(c) || (signed && site != phoneSite())) {
                wait.resumeWithException(StudioError("博客工作室会话已更改。"))
                return@synchronized
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = wait.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            when (it.code) {
                                401 -> {
                                    expire()
                                    throw StudioError("登录已过期，请重新连接博客工作室。", 401)
                                }
                                403 -> {
                                    permission.value = TopicPermission(true)
                                    throw forbidden()
                                }
                                404, 405 -> throw StudioError("站点未提供此选题接口，请更新站点或重新读取。", it.code)
                                409 -> throw StudioError("仓库已存在或选题有新版本。本机副本已保留，请刷新后对照。", 409)
                                400, 422 -> throw StudioError("站点不接受此选题，请核对仓库、字段和站点版本。", it.code)
                                429 -> throw StudioError("操作过于频繁，请稍后再试。", 429)
                            }
                            if (!it.isSuccessful) throw StudioError("选题暂时不可用（HTTP ${it.code}）。", it.code)
                            val source = it.body.source()
                            require(!source.request(16_000_001))
                            JSONObject(source.readUtf8())
                        }
                        wait.resume(result)
                    } catch (e: Exception) {
                        wait.resumeWithException(e)
                    }
                }
            })
        }
    }

    suspend fun topics(c: Context): List<RepoTopic> = withContext(Dispatchers.IO) {
        val access = permission.value
        val list = RepoTopic.list(call(TOPIC_PATH, topicContext = c), site)
        checkTopicSession(c)
        // A late read cannot clear a more recent denial from another window.
        if (!permission.compareAndSet(access, if (access.denied) TopicPermission(false) else access))
            throw forbidden()
        list
    }

    suspend fun saveTopic(c: Context, draft: TopicDraft): RepoTopic = withContext(Dispatchers.IO) {
        val access = permission.value
        if (access.denied) throw forbidden()
        val body = draft.request(site)
        val result = try {
            if (draft.id.isEmpty()) call(TOPIC_PATH, "POST", body, c)
            else call("$TOPIC_PATH/${draft.id}", "PUT", body, c)
        } catch (_: JSONException) {
            throw StudioError("站点回执不完整，本机副本已保留。请重新读取站点。")
        }
        val saved = RepoTopic.receipt(result, draft)
        checkTopicSession(c)
        if (permission.value !== access) throw forbidden()
        saved
    }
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
