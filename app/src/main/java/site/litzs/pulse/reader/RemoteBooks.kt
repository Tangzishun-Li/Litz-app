package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import android.util.Xml
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import org.xmlpull.v1.XmlPullParser
import site.litzs.pulse.data.LocalSecret
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.ReaderStore
import site.litzs.pulse.reader.BookFiles.readLimited

internal data class DavFile(val name:String,val url:HttpUrl,val folder:Boolean,val bytes:Long,val modified:Long)
internal class DavLibrary(val name:String,url:String,val user:String,private val password:String,
                          val id:String=UUID.randomUUID().toString()) {
    val base:HttpUrl
    val protected get()=password.isNotEmpty()
    init {
        val u=url.trim().toHttpUrlOrNull()
        require(u!=null && u.isHttps && u.username.isEmpty() && u.password.isEmpty() &&
            u.query==null && u.fragment==null && validPath(u)){"请填不带账号、参数和片段的 HTTPS 书库目录"}
        require(name.trim().length in 1..72 && user.length<=160 && ':' !in user && password.length<=2048 &&
            user.isEmpty()==password.isEmpty()){"请填写连接名称，以及完整的账号和应用密码，或同时留空"}
        base=if(u.encodedPath.endsWith('/'))u else u.newBuilder().addPathSegment("").build()
    }
    fun edit(name:String,address:String,account:String,secret:String,keep:Boolean):DavLibrary {
        if(keep)require(base.toString()==address.trim() && user==account){"地址或账号改变时必须重新输入密码"}
        return DavLibrary(name,address,account,if(keep)password else secret,id)
    }
    fun encode()=JSONObject().put("id",id).put("name",name).put("url",base.toString())
        .put("user",user).put("password",password)
    fun allowed(u:HttpUrl)=u.isHttps && u.host==base.host && u.port==base.port &&
        u.username.isEmpty() && u.password.isEmpty() && u.query==null && u.fragment==null &&
        u.encodedPath.startsWith(base.encodedPath) && validPath(u)
    private fun request(u:HttpUrl):Request.Builder {
        require(allowed(u)){"请在所选书库的根目录内操作"}
        return Request.Builder().url(u).header("Cache-Control","no-store").apply {
            if(protected)header("Authorization",Credentials.basic(user,password,Charsets.UTF_8))
        }
    }
    fun listRequest(u:HttpUrl):Request=request(u).header("Depth","1").method("PROPFIND",
        xml.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()
    fun writeRequest(dir:HttpUrl,fileName:String,source:File):Request {
        require(allowed(dir) && dir.encodedPath.endsWith("/") && fileName.isNotBlank() &&
            fileName !in listOf(".","..") && fileName.none {it=='/' || it=='\\' || it.isISOControl()})
        val url=dir.newBuilder().addPathSegment(fileName).build()
        return request(url).header("If-None-Match","*")
            .put(source.asRequestBody("application/octet-stream".toMediaType())).build()
    }
    fun parse(dir:HttpUrl,input:String,all:Boolean=false):List<DavFile> {
        require(allowed(dir) && dir.encodedPath.endsWith("/") && input.length<=8*1024*1024 &&
            !input.contains("<!DOCTYPE",true) && !input.contains("<!ENTITY",true)){"远端目录格式不受支持"}
        val parser=Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES,true)
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL,false)
        parser.setInput(input.reader())
        var path="";var folder=false;var size=-1L;var modified=0L
        var current=false;var multi=false
        val files=linkedMapOf<String,DavFile>()
        while(parser.next()!=XmlPullParser.END_DOCUMENT) {
            require(parser.depth<=24 && files.size<=10000){"目录过大，请缩小范围"}
            if(parser.namespace!="DAV:")continue
            if(parser.eventType==XmlPullParser.START_TAG)when(parser.name) {
                "multistatus"->multi=true
                "response"->{current=true;path="";folder=false;size=-1;modified=0}
                "href"->if(current && path.isEmpty() && parser.depth==3)path=parser.nextText().trim()
                "collection"->if(current)folder=true
                "getcontentlength"->size=parser.nextText().trim().toLongOrNull()?:-1L
                "getlastmodified"->modified=runCatching {
                    java.time.ZonedDateTime.parse(parser.nextText().trim(),java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli()
                }.getOrDefault(0L)
            }
            if(parser.eventType==XmlPullParser.END_TAG && parser.name=="response"){
                current=false
                if(path.isEmpty())continue
                val resolved=dir.resolve(path)?:continue
                if(!allowed(resolved) || !resolved.encodedPath.startsWith(dir.encodedPath))continue
                val leaf=resolved.encodedPath.removePrefix(dir.encodedPath).trimEnd('/')
                if(leaf.isBlank() || '/' in leaf)continue
                val fname=resolved.pathSegments.lastOrNull {it.isNotEmpty()}?:continue
                val isFolder=folder || resolved.encodedPath.endsWith("/")
                if(!all && !isFolder && fname.substringAfterLast('.',"").lowercase() !in BookFiles.formats)continue
                val url=if(isFolder && !resolved.encodedPath.endsWith("/"))resolved.newBuilder().addPathSegment("").build() else resolved
                files[url.toString()]=DavFile(fname,url,isFolder,size,modified)
            }
        }
        require(multi){"没有收到 WebDAV 目录，请检查服务地址"}
        return files.values.toList()
    }
    private suspend fun <T> exchange(c:Context,req:Request,action:suspend(Response)->T):T=withContext(Dispatchers.IO) {
        require(Part.READER.enabled(c)){"阅读模块已关闭"}
        val call=http.newCall(req)
        active.add(call)
        val watcher=launch(start=CoroutineStart.UNDISPATCHED) {
            try{awaitCancellation()}finally{call.cancel()}
        }
        try {
            call.execute().use {response->
                ensureActive()
                when(response.code){
                    401,403->error("书库没有授予权限，请核对专用密码和目录权限")
                    409,412->error("目标已存在或目录已变化，请改名后再试")
                    in 300..399->error("请填写最终 HTTPS 目录，账号不会随跳转发送")
                    404->error("书库目录或文件不存在，请刷新")
                    405->error("此地址不接受 WebDAV 操作")
                    507->error("远程书库空间不足")
                }
                require(response.isSuccessful){"书库暂时无法处理请求"}
                action(response)
            }
        }finally {watcher.cancel();active.remove(call)}
    }
    suspend fun list(c:Context,dir:HttpUrl=base):List<DavFile> = exchange(c,listRequest(dir)){response->
        parse(dir,response.body.byteStream().readLimited(8 shl 20).decodeToString())
    }
    suspend fun download(c:Context,entry:DavFile):String {
        require(!entry.folder && entry.bytes<=LIMIT)
        val tmp=File.createTempFile("dav-",".part",c.cacheDir)
        try {
            exchange(c,request(entry.url).get().build()) {response->
                val length=response.body.contentLength()
                require(length<=LIMIT && response.code==200){"文件过大或未收到完整文件"}
                var count=0L
                response.body.byteStream().use {input->tmp.outputStream().use {out->
                    val chunk=ByteArray(65536)
                    while(true){
                        currentCoroutineContext().ensureActive()
                        val size=input.read(chunk)
                        if(size<0)break
                        count+=size
                        require(count<=LIMIT){"单本限 640 MB"}
                        out.write(chunk,0,size)
                    }
                }}
                require(count>0 && (length<0 || count==length) && (entry.bytes<0 || count==entry.bytes)){"文件长度已变化，请刷新"}
            }
            return ReaderStore.importBook(c,Uri.fromFile(tmp),entry.name)
        }finally{tmp.delete()}
    }
    suspend fun create(c:Context,dir:HttpUrl,name:String,file:File) {
        require(file.isFile && file.length()>0)
        val siblings=exchange(c,listRequest(dir)){response->
            parse(dir,response.body.byteStream().readLimited(8 shl 20).decodeToString(),true)
        }
        require(siblings.none {it.name.equals(name,true)}){"已有同名文件，请修改文件名"}
        exchange(c,writeRequest(dir,name,file)){res->require(res.code in listOf(200,201,204)){"保存未得到确认，请刷新书库"}}
    }
    companion object {
        private const val LIMIT=640L shl 20
        private const val xml="""<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
        private val http by lazy {OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(12,TimeUnit.SECONDS).readTimeout(40,TimeUnit.SECONDS)
            .writeTimeout(40,TimeUnit.SECONDS).callTimeout(12,TimeUnit.MINUTES).build()}
        private val active=ConcurrentHashMap.newKeySet<Call>()
        fun stop(){active.forEach {it.cancel()}}
        private fun validPath(url:HttpUrl)=url.pathSegments.none {s->
            s=="." || s==".." || s.any {it=='/' || it=='\\' || it.isISOControl()} ||
            Regex("%(?:2e|2f|5c|25)",RegexOption.IGNORE_CASE).containsMatchIn(s)
        }
        private fun vault(c:Context)=LocalSecret(c,"dav-libraries")
        @Synchronized fun saved(c:Context)=JSONArray(vault(c).load()?:"[]").objects().map {
            DavLibrary(it.getString("name"),it.getString("url"),it.getString("user"),it.getString("password"),it.getString("id"))
        }
        @Synchronized fun store(c:Context,d:DavLibrary,drop:Boolean=false) {
            val current=saved(c).filterNot {it.id==d.id}
            val next=if(drop)current else listOf(d)+current
            require(next.size<=12){"最多可保存 12 个远程书库"}
            vault(c).save(if(next.isEmpty())null else JSONArray(next.map {it.encode()}).toString())
        }
    }
}
