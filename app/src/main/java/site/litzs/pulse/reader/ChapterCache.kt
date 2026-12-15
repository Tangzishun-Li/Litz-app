package site.litzs.pulse.reader

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.*
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.*
import site.litzs.pulse.data.*

internal enum class CacheState(val label:String) {
    WAITING("等待连接"), ACTIVE("缓存中"), PAUSED("已暂停"), FAILED("未完成"), COMPLETE("可离线阅读")
}
internal enum class CacheMode { FILL, REFRESH, EXISTING }
internal data class CacheEntry(val id:String,val start:Int,val end:Int,val wifi:Boolean,val signature:String,
    val token:String=UUID.randomUUID().toString(),val next:Int=start,
    val state:CacheState=CacheState.WAITING,val notice:String="",val at:Long=System.currentTimeMillis(),val mode:CacheMode=CacheMode.FILL) {
    val count get()=end-start
    val finished get()=(next-start).coerceIn(0,count)
    val pending get()=state==CacheState.ACTIVE || state==CacheState.WAITING
    fun json()=JSONObject().put("id",id).put("start",start).put("end",end).put("wifi",wifi)
        .put("signature",signature).put("token",token).put("next",next).put("phase",state.name)
        .put("note",notice).put("at",at).put("mode",mode.name).toString()
    companion object {
        fun read(s:String):CacheEntry {
            val o=JSONObject(s)
            return CacheEntry(o.getString("id"),o.getInt("start"),o.getInt("end"),o.getBoolean("wifi"),
                o.getString("signature"),o.getString("token"),o.getInt("next"),CacheState.valueOf(o.getString("phase")),
                o.optString("note"),o.getLong("at"),CacheMode.valueOf(o.optString("mode","FILL"))).also {
                require(it.id.matches(Regex("[a-f0-9]{32}")) && it.start>=0 && it.count>0 &&
                    it.end<=30000 && it.next in it.start..it.end)
            }
        }
    }
}

internal data class CacheRange(val request:CacheEntry,val chapters:Int,val cached:Int,val disk:Long,val estimate:Long)

/** The queue is private to this installation. Ranges use chapter indices, never expanded
 * comic page numbers. No cookies, titles, signed URLs or credentials enter WorkManager. */
internal object ChapterCache {
    val revision=MutableStateFlow(0L)
    private val payload=Regex("web-[a-f0-9]{32}")
    private val runLock=Mutex()
    private fun prefs(c:Context)=c.getSharedPreferences("chapter-queue-v1",0)
    fun wifi(c:Context):Boolean {
        val net=c.getSystemService(ConnectivityManager::class.java)?:return false
        val caps=net.getNetworkCapabilities(net.activeNetwork)?:return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
    private fun entries(info:JSONObject)=info.getJSONArray("chapters").objects()
    private fun files(record:JSONObject,comic:Boolean):List<String> {
        val row=Editions.effective(record)
        if(!comic)return listOf(Editions.fileKey(row))
        val images=row.optJSONArray("images")?:return emptyList()
        return List(images.length()){i->"web-"+digest(images.getString(i))}
    }
    private fun signature(info:JSONObject,items:List<JSONObject>,start:Int,end:Int)=digest(buildString {
        append(info.field("site"));append('|');append(info.field("book"))
        for(i in start until end){append('|');append(Editions.fileKey(Editions.effective(items[i])))}
    })
    suspend fun range(c:Context,v:Volume,first:Int?,until:Int?,wifi:Boolean):CacheRange=withContext(Dispatchers.IO) {
        val info=Serials.exclusive(v.id){Serials.exportIndex(c,v)}
        val items=entries(info)
        val begin=first?:Serials.indexOf(info,v.pages[v.page].src)
        val end=until?.coerceAtMost(items.size)?:items.size
        require(begin>=0 && end in begin+1..items.size){"请选择有效章节区间"}
        val dir=ReaderStore.folder(c,v.id)
        var cached=0
        var stored=0L
        for(i in begin until end) {
            ensureActive()
            val names=files(items[i],v.comic)
            var all=names.isNotEmpty()
            for(name in names){
                val length=File(dir,name).length()
                if(length<=0)all=false
                stored+=length
            }
            if(all)cached++
        }
        val average=if(cached>0)stored/cached else if(v.comic)6L shl 20 else 12288L
        val request=CacheEntry(v.id,begin,end,wifi,signature(info,items,begin,end))
        CacheRange(request,items.size,cached,stored,average*(request.count-cached))
    }

    @Synchronized fun list(c:Context)=prefs(c).all.values.mapNotNull {s->
        runCatching {CacheEntry.read(s as String)}.getOrNull()
    }.sortedByDescending {it.at}
    private fun read(c:Context,id:String)=prefs(c).getString(id,null)?.let {CacheEntry.read(it)}
    private fun notifyChange(){revision.update {it+1}}
    @Synchronized private fun persist(c:Context,items:List<CacheEntry>){
        if(items.isEmpty())return
        val editor=prefs(c).edit()
        items.forEach {editor.putString(it.id,it.json())}
        check(editor.commit()){"无法保存缓存任务"}
        notifyChange()
    }
    @Synchronized private fun change(c:Context,task:CacheEntry,condition:(CacheEntry)->Boolean={true}):Boolean {
        val found=read(c,task.id)?:return false
        if(found.token!=task.token || !condition(found))return false
        persist(c,listOf(task))
        return true
    }
    @Synchronized fun forget(c:Context,id:String) {
        if(prefs(c).contains(id)){prefs(c).edit().remove(id).apply();notifyChange()}
    }
    @Synchronized fun pauseAll(c:Context){
        persist(c,list(c).filter {it.pending}.map {it.copy(state=CacheState.PAUSED,notice="已暂停，保留已完成的章节")})
    }
    suspend fun toggle(c:Context,task:CacheEntry,resume:Boolean)=withContext(Dispatchers.IO) {
        if(resume) {
            if(change(c,task.copy(state=CacheState.WAITING,notice="",token=task.token)){!it.pending})schedule(c,task.wifi)
        }else {
            val current=read(c,task.id)
            if(current!=null && current.token==task.token)
                change(c,current.copy(state=CacheState.PAUSED,notice="当前请求结束后暂停")){it.pending}
        }
    }
    suspend fun enqueue(c:Context,items:List<CacheEntry>,schedule:Boolean=true)=withContext(Dispatchers.IO) {
        require(Part.READER.enabled(c) && items.isNotEmpty())
        val unique=items.distinctBy {it.id}
        for(t in unique) {
            val book=ReaderStore.load(c,t.id)
            require(book.online && !book.secret && !book.archived){"仅普通在架连载可加入后台队列"}
        }
        persist(c,unique)
        if(schedule)unique.map {it.wifi}.distinct().forEach {ChapterCache.schedule(c,it)}
    }
    private fun schedule(c:Context,wifi:Boolean) {
        val job=OneTimeWorkRequestBuilder<CacheDownload>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if(wifi)NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresStorageNotLow(true).build())
            .setInputData(workDataOf("wifi" to wifi)).addTag("part-READER")
            .setBackoffCriteria(BackoffPolicy.LINEAR,30,TimeUnit.SECONDS).build()
        WorkManager.getInstance(c).enqueueUniqueWork("book-cache-"+wifi,ExistingWorkPolicy.APPEND_OR_REPLACE,job)
    }
    suspend fun clear(c:Context,books:List<Volume>):Long=withContext(Dispatchers.IO) {
        var total=0L
        for(v in books.distinctBy {it.id}.filter {it.online}) {
            ensureActive()
            Serials.exclusive(v.id) {
                forget(c,v.id)
                val folder=ReaderStore.folder(c,v.id)
                folder.listFiles().orEmpty().filter {it.isFile && payload.matches(it.name)}.forEach {f->
                    val size=f.length()
                    if(f.delete())total+=size
                }
            }
        }
        ReaderStore.rev.update {it+1}
        total
    }

    private fun valid(c:Context,task:CacheEntry):Boolean {
        if(!Part.READER.enabled(c))return false
        val latest=read(c,task.id)?:return false
        return latest.token==task.token && latest.pending
    }
    /** Keep network waits outside the per-book write lock. Recheck the snapshot
     * before writing, so a concurrent change of edition never attaches stale text. */
    private suspend fun execute(c:Context,task:CacheEntry,deadline:Long,
                                fetch:suspend (ReadingSource,WebChapter,Set<String>)->Segment) {
        val book=ReaderStore.load(c,task.id)
        require(book.online && !book.secret && !book.archived){"本书已移出可缓存范围"}
        val dir=ReaderStore.folder(c,task.id)
        val index=File(dir,"serial.json")
        var stamp=0L
        var size=0L
        val info=Serials.exclusive(task.id){
            val json=Serials.exportIndex(c,book)
            stamp=index.lastModified();size=index.length()
            json
        }
        val rows=entries(info)
        require(task.end<=rows.size && task.signature==signature(info,rows,task.start,task.end)){"目录或版本有变化，请重新选择范围"}
        val urls=rows.mapTo(hashSetOf()) {it.field("url")}
        suspend fun safe():Boolean {
            currentCoroutineContext().ensureActive()
            if(!valid(c,task))return false
            if(task.wifi && !wifi(c))throw WaitForNetwork()
            if(android.os.SystemClock.elapsedRealtime()>=deadline)throw YieldTask()
            require(!ShelfFolders.isPrivate(c,task.id) && !ReaderStore.prefs(c).getBoolean(task.id+"archived",false)){"本书已移出可缓存范围"}
            require(index.isFile && index.lastModified()==stamp && index.length()==size){"目录已变化，请重新选择范围"}
            require(dir.usableSpace>32L*1024*1024){"手机空间不足，请先清理离线副本"}
            return true
        }
        if(!change(c,task.copy(state=CacheState.ACTIVE,notice="")){it.pending})return
        var updated=0
        val start=if(task.mode==CacheMode.FILL)task.start else task.next
        for(i in start until task.end) {
            if(!safe())return
            val row=rows[i]
            val active=Editions.effective(row)
            val names=files(row,book.comic)
            val ready=names.isNotEmpty() && names.all {File(dir,it).length()>0}
            val wanted=when(task.mode){
                CacheMode.FILL -> !ready
                CacheMode.EXISTING -> ready
                CacheMode.REFRESH -> true
            }
            if(wanted){
                val sourceId=if(active===row)info.field("site") else active.field("site")
                val site=Sources.list(c).firstOrNull {it.id==sourceId && it.enabled}
                    ?:error("书源已停用或移除")
                if(!book.comic || names.isEmpty()){
                    val segment=fetch(site,WebChapter(active.field("title"),active.field("url")),urls)
                    Serials.exclusive(task.id) {
                        if(safe()) {
                            if(!book.comic){
                                require(segment.body.isNotBlank()){"未取得正文，请检查规则"}
                                BookFiles.atomic(File(dir,Editions.fileKey(active)),segment.body.toByteArray())
                            }else{
                                require(segment.images.isNotEmpty()){"未取得漫画图片"}
                                active.put("images",JSONArray(segment.images))
                                Serials.storeImages(c,task.id,info)
                                stamp=index.lastModified();size=index.length()
                            }
                        }
                    }
                }
                if(book.comic) {
                    val images=active.getJSONArray("images")
                    for(j in 0 until images.length()){
                        if(!safe())return
                        val url=images.getString(j)
                        val target=File(dir,"web-"+digest(url))
                        if(task.mode==CacheMode.FILL && target.length()>0)continue
                        val temp=File.createTempFile("comic-",".part",c.cacheDir)
                        try {
                            BookNet.download(c,site,url,temp,true)
                            Serials.exclusive(task.id){
                                if(safe() && (task.mode!=CacheMode.FILL || !target.exists()))check(temp.renameTo(target))
                            }
                        }finally{temp.delete()}
                        delay(280)
                    }
                }
                updated++
            }
            val done=i+1==task.end
            if(done || wanted || i%32==0) {
                if(!change(c,task.copy(next=i+1,state=if(done)CacheState.COMPLETE else CacheState.ACTIVE,
                        notice=if(done)when(task.mode){CacheMode.EXISTING->"已刷新完整缓存章节";CacheMode.REFRESH->"已刷新所选章节";CacheMode.FILL->"已核对全部章节"} else "")){it.pending})return
            }
            if(wanted && !done)delay(430)
        }
        if(updated>0)ReaderStore.rev.update {it+1}
    }
    private class WaitForNetwork:Exception()
    private class YieldTask:Exception()
    suspend fun drain(c:Context,wireless:Boolean,
                      fetch:(suspend (ReadingSource,WebChapter,Set<String>)->Segment)?=null):Boolean =
        withContext(Dispatchers.IO) {
            val until=android.os.SystemClock.elapsedRealtime()+7*60_000L
            runLock.withLock {
                for(task in list(c).filter {it.pending && it.wifi==wireless}.sortedBy {it.at}) {
                    if(!valid(c,task))continue
                    try {execute(c,task,until,fetch?:{s,ch,urls->WebRules.read(c,s,ch,urls,task.id)})}
                    catch(e:CancellationException){throw e}
                    catch(e:Exception){
                        val cur=read(c,task.id)?:continue
                        if(cur.token!=task.token)continue
                        val retry=e is WaitForNetwork || e is YieldTask ||
                            e is java.net.UnknownHostException || e is java.net.SocketTimeoutException
                        val message=when(e){
                            is WaitForNetwork->"等待 Wi-Fi 或有线连接"
                            is YieldTask->"等待系统继续下载"
                            is ExtraOrigin,is StepApproval->"请先在书源管理中核对授权"
                            is IllegalArgumentException,is IllegalStateException->e.message?.takeUnless {it.contains("://")}?.take(72).orEmpty().ifBlank {"请核对目录与书源"}
                            else->if(retry)"等待网络恢复" else "无法读取，请检查连接或来源"
                        }
                        change(c,cur.copy(state=if(retry)CacheState.WAITING else CacheState.FAILED,notice=message)){it.pending}
                        if(retry)return@withLock false
                    }
                }
                true
            }
        }
}

class CacheDownload(c:Context,p:WorkerParameters):CoroutineWorker(c,p) {
    override suspend fun doWork():Result {
        if(!Part.READER.enabled(applicationContext))return Result.success()
        return if(ChapterCache.drain(applicationContext,inputData.getBoolean("wifi",true)))Result.success()
            else Result.retry()
    }
}
