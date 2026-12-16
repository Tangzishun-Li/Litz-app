package site.litzs.pulse.reader

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import site.litzs.pulse.data.Part

/** Local preference only. Rating a source never edits its rule or invalidates a running lookup. */
internal object SourceRatings {
    private val idPattern=Regex("[0-9a-f]{32}")
    private fun prefs(c:Context)=c.getSharedPreferences("reading_source_ratings",Context.MODE_PRIVATE)
    fun valid(id:String)=idPattern.matches(id)
    fun read(c:Context):Map<String,Int> = buildMap {
        for((id,value) in prefs(c).all)if(value is Int && (value==1 || value==-1) && valid(id))put(id,value)
    }
    fun set(c:Context,id:String,score:Int) {
        require(valid(id) && score in -1..1)
        if(!Part.READER.enabled(c))return
        val editor=prefs(c).edit()
        if(score==0)editor.remove(id) else editor.putInt(id,score)
        editor.apply()
    }
    fun rank(old:OriginalWork?,order:Map<String,Int>,scores:Map<String,Int>) =
        compareByDescending<SearchEdition> { old?.matches(it)==true }
            .thenByDescending { scores[it.site.id] ?: 0 }
            .thenBy { order[it.site.id] ?: Int.MAX_VALUE }
}

/** Short-lived failures are specific to one rule revision. Never change the user's source order. */
internal class EditionHealth(private val clock:()->Long={SystemClock.elapsedRealtime()}) {
    private data class Failure(val version:String,val count:Int,val until:Long)
    private val failures=mutableMapOf<String,Failure>()
    private val transient=setOf(Outcome.NET,Outcome.RESPONSE,Outcome.SLOW,Outcome.TLS,Outcome.DNS).map {it.display}
    private fun recent(s:ReadingSource)=failures[s.id]?.takeIf {it.version==s.ruleVersion}

    fun report(page:SearchPage) {
        val site=page.site
        if(page.problem !in transient) {
            if(page.problem.isEmpty())failures.remove(site.id)
            return
        }
        val count=((recent(site)?.count?:0)+1).coerceAtMost(5)
        val pause=if(count==1)0L else 60_000L shl (count-2)
        failures[site.id]=Failure(site.ruleVersion,count,clock()+pause)
    }

    fun order(input:List<ReadingSource>):Pair<List<ReadingSource>,List<ReadingSource>> {
        val now=clock()
        val (deferred,active)=input.partition {(recent(it)?.until?:0)>now}
        return active.sortedBy {recent(it)?.count?:0} to deferred
    }
}

/** Only discovery outlives the sheet. Chapter selection, trials and writes are always foreground work. */
internal class EditionLookup(private val context:Context,private val scope:CoroutineScope,private val bookId:String) {
    private data class Identity(val site:String,val url:String,val name:String,val author:String,val comic:Boolean)
    private var identity:Identity?=null
    private var revision=-1L
    private var generation=0L
    private var job by mutableStateOf<Job?>(null)
    private val health=EditionHealth()
    val choices=mutableStateListOf<SearchEdition>()
    val pages=mutableStateMapOf<String,SearchPage>()
    var started by mutableStateOf(emptyList<ReadingSource>())
        private set
    var deferred by mutableStateOf(emptyList<ReadingSource>())
        private set
    var searched by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
    var total by mutableIntStateOf(0)
        private set
    var completed by mutableIntStateOf(0)
        private set
    val running get()=job!=null
    val status get()=when {
        running->"正在搜索  $completed / $total  ·  已找到 "+choices.size+" 个版本"
        choices.isNotEmpty()->"已找到 "+choices.size+" 个版本"
        else->notice
    }
    val group=mutableStateOf("")
    val filter=mutableStateOf("")
    val sameAuthor=mutableStateOf(true)

    private fun key(old:OriginalWork)=Identity(old.site,old.url,old.title.searchText(),old.author.searchAuthor(),old.book.comic)

    fun bind(old:OriginalWork) {
        require(old.book.id==bookId)
        val key=key(old)
        val version=Sources.revision.value
        if(key!=identity || version!=revision) {
            clear()
            identity=key
            revision=version
        }
    }

    fun stop(message:String="已停止，可查看已找到的版本或继续搜索") {
        generation++
        job?.cancel()
        job=null
        notice=message
    }

    fun clear() {
        stop("")
        choices.clear()
        pages.clear()
        started=emptyList()
        deferred=emptyList()
        searched=""
        completed=0
        total=0
        group.value=""
        filter.value=""
        sameAuthor.value=true
        identity=null
    }

    fun find(old:OriginalWork,input:List<ReadingSource>,term:String,reset:Boolean) {
        require(old.book.id==bookId && term.isNotBlank())
        if(revision!=Sources.revision.value || identity!=key(old)) {
            clear()
            notice="书源已变化，请重新打开换源"
            return
        }
        stop("")
        val sources=input.distinctBy {it.id}
        val queue:List<ReadingSource>
        if(reset) {
            choices.clear()
            pages.clear()
            filter.value=""
            searched=term.trim()
            val scores=SourceRatings.read(context)
            val planned=health.order(sources.sortedByDescending {scores[it.id] ?: 0})
            queue=planned.first
            started=queue
            deferred=planned.second
        } else {
            if(term.trim()!=searched) {notice="关键词已变化，请重新找版本";return}
            queue=sources
            val now=queue.mapTo(hashSetOf()){it.id}
            deferred=deferred.filterNot {it.id in now}
            started=(started+queue).distinctBy {it.id}
        }
        total=queue.size
        completed=0
        if(total==0) {
            notice=if(deferred.isEmpty())"当前没有可搜索的书源" else "连续连接失败，已暂缓。可手动重试。"
            return
        }
        val ticket=generation
        val version=revision
        val previous=pages.toMap()
        val query=searched
        fun invalid()=version!=Sources.revision.value || !Part.READER.enabled(context) ||
            (old.book.secret && !PrivateShelf.unlocked.value)
        fun discard() {
            if(ticket!=generation)return
            clear()
            notice="书源或阅读状态已变，请重新打开换源"
        }
        val task=scope.launch(start=CoroutineStart.LAZY) {
            // Wake a rate-limited search even if no worker has another result to deliver.
            val changes=launch {
                combine(Sources.revision,Part.revision,PrivateShelf.unlocked) {_,_,_->invalid()}.first {it}
                discard()
            }
            try {
                Editions.candidates(context,old,queue,query,previous,matchingOnly=true) {items,page->
                    if(ticket!=generation)return@candidates
                    if(invalid()) {
                        discard()
                        return@candidates
                    }
                    health.report(page)
                    pages[page.site.id]=page
                    if(items.isNotEmpty())choices.addAll(items)
                    completed++
                }
                if(invalid())discard()
                else if(ticket==generation && choices.isEmpty())notice="未找到同名版本，可换组或调整关键词后再试"
            } catch(e:CancellationException) {throw e}
            catch(_:Exception) {if(ticket==generation)notice="未完成搜索，可继续剩余来源"}
            finally {
                changes.cancel()
                if(ticket==generation)job=null
            }
        }
        job=task
        task.start()
    }
}
