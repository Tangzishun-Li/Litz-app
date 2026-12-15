package site.litzs.pulse.reader

import android.os.SystemClock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only active inside a user-requested diagnostic coroutine. Never persist the response,
 * expose it to other requests or include it in exported events. */
internal class ResponseWindow(private val sourceId:String):AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<ResponseWindow>
    internal class Sample(val size:Int,val text:String,val code:Int)
    private val data=mutableListOf<Sample>()
    @Synchronized fun take(site:ReadingSource?,text:String,code:Int){
        if(site==null || site.id!=sourceId || data.size>=4)return
        data.add(Sample(text.length,text.take(24*1024),code))
    }
    @Synchronized fun samples()=data.toList()
    @Synchronized fun clear(){data.clear()}
}

internal enum class Outcome(val display:String){
    OK("已完成"),ABORT("已取消"),SLOW("连接超时"),DNS("无法解析地址"),TLS("安全连接失败"),
    LOGIN("需要登录或验证"),ACCESS("待授权"),HOST("待确认新地址"),RESPONSE("站点拒绝或不可用"),
    NET("网络读取失败"),RULE("规则不匹配或未启用");
    companion object {
        fun from(e:Exception):Outcome=when(e){
            is TimeoutCancellationException,is java.net.SocketTimeoutException->SLOW
            is CancellationException->ABORT
            is StepApproval->ACCESS
            is ExtraOrigin->HOST
            is java.net.UnknownHostException->DNS
            is javax.net.ssl.SSLException->TLS
            is java.io.IOException->NET
            else->when{
                listOf("HTTP 401","HTTP 403","需要登录").any {e.message.orEmpty().contains(it)}->LOGIN
                Regex("HTTP [45][0-9][0-9]").containsMatchIn(e.message.orEmpty())->RESPONSE
                else->RULE
            }
        }
    }
}

internal enum class LibraryOperation(val label:String) { DAV("远程书库"), EXPORT("导出书籍") }

/** An in-memory ring with no host, request, body, book title or exception strings. */
internal class ReadEvent(
    val time:Long,val duration:Long,val action:ReadingStep?,val outcome:Outcome,
    val count:Int?,private val site:String,private val book:String,operation:LibraryOperation?=null
){
    val heading=action?.label?:requireNotNull(operation).label
    fun belongs(siteId:String?,bookId:String?,publicIds:Set<String>?):Boolean {
        if(bookId!=null)return book==bookId
        if(siteId!=null && site!=siteId)return false
        return book.isEmpty() || publicIds?.contains(book)==true
    }
    fun line()=listOfNotNull(heading,outcome.display,duration.toString()+" ms",
        count?.let {it.toString()+when(action){
            ReadingStep.TOC->" 章"
            ReadingStep.BODY->" 字或图"
            else->" 项"
        }}).joinToString("  ·  ")
}

internal object ReadingJournal {
    private val recent=MutableStateFlow<List<ReadEvent>>(emptyList())
    val events=recent.asStateFlow()
    @Synchronized fun clear(rows:List<ReadEvent>){
        val set=rows.toSet()
        recent.value=recent.value.filterNot {it in set}
    }
    @Synchronized private fun push(row:ReadEvent) {
        recent.value=listOf(row)+recent.value.take(199)
    }
    suspend fun <T> measure(action:ReadingStep,source:ReadingSource,book:String="",run:suspend ()->T):T =
        record(action,source,book,null,run)
    suspend fun <T> files(operation:LibraryOperation,book:String="",run:suspend ()->T):T =
        record(null,null,book,operation,run)
    private suspend fun <T> record(action:ReadingStep?,source:ReadingSource?,book:String,operation:LibraryOperation?,run:suspend ()->T):T {
        val start=SystemClock.elapsedRealtime()
        var outcome=Outcome.OK
        var count:Int?=null
        try {
            val result=run()
            count=when(result){
                is Listing->result.items.size
                is List<*>->result.size
                is BookProfile->1
                is Segment->if(source?.comic==true)result.images.size else result.body.length
                else->null
            }
            return result
        }catch(e:Exception){
            outcome=Outcome.from(e)
            throw e
        }finally{
            push(ReadEvent(System.currentTimeMillis(),SystemClock.elapsedRealtime()-start,action,outcome,count,source?.id.orEmpty(),book,operation))
        }
    }
}
