package site.litzs.pulse.reader

import android.content.Context
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import site.litzs.pulse.data.*

internal val shelfSorts=listOf("最近阅读","书名","作者","阅读进度","阅读时长","新增章节","更新时间","综合","手动排序")
internal const val FOLDER="架 · "
internal const val SERIES="系列 · "

/** Temporary, local refinements. They never create a group or change its manual order. */
internal data class ShelfFilter(
    val state:String="", val kind:String="", val flag:String="", val tag:String="", val source:String="",
) {
    val choices get()=listOf(state,kind,flag,tag,source).filter { it.isNotEmpty() }
    val active get()=state.isNotEmpty() || kind.isNotEmpty() || flag.isNotEmpty() ||
        tag.isNotEmpty() || source.isNotEmpty()

    fun matches(v:Volume):Boolean =
        (state.isEmpty() || ShelfLogic.matches(v,state)) &&
            (kind.isEmpty() || ShelfLogic.matches(v,kind)) &&
            (flag.isEmpty() || ShelfLogic.matches(v,flag)) &&
            (source.isEmpty() || source==v.sourceName) &&
            (tag.isEmpty() || tag in tags(v))

    companion object {
        val states=listOf("未读","在读","读完")
        val kinds=listOf("连载","本地","漫画","文档")
        val flags=listOf("收藏","置顶","追更","更新失败","暂停查更","未归档")
        private val separators=Regex("[,，、;；\\s]+")
        fun tags(v:Volume)=if(v.tags.isBlank())emptyList() else
            v.tags.split(separators).filter(String::isNotBlank).distinct()
    }
}

internal object ShelfLogic {
    val updating=MutableStateFlow<Set<String>>(emptySet())
    val builtin=listOf("全部","在读","收藏","追更","更新失败","未读","读完","连载","本地","漫画","文档","未归档","本地未分组","网络未分组")
    fun matches(v:Volume,group:String):Boolean = when(group) {
        "全部" -> true
        "在读" -> !v.finished && (v.opened>0 || v.progress>0)
        "收藏" -> v.favorite
        "置顶" -> v.pinned
        "暂停查更" -> v.online && !v.watch
        "追更" -> v.online && v.newChapters>0
        "更新失败" -> v.online && v.failed
        "未读" -> v.opened==0L && v.progress==0 && !v.finished
        "读完" -> v.finished
        "连载" -> v.online
        "本地" -> !v.online
        "漫画" -> v.comic
        "文档" -> v.kind in setOf("PDF","MD","HTML")
        "未归档" -> v.groups.isEmpty()
        "本地未分组" -> !v.online && v.groups.isEmpty()
        "网络未分组" -> v.online && v.groups.isEmpty()
        "已下架" -> v.archived
        "私密" -> v.secret
        else -> when {
            group.startsWith(FOLDER) -> group.removePrefix(FOLDER) in v.groups
            group.startsWith(SERIES) -> group.removePrefix(SERIES)==v.series
            else -> false
        }
    }
    fun key(category:String)=if(category.startsWith(FOLDER))category.removePrefix(FOLDER)
        else "\u0001"+category
    fun order(list:List<Volume>,category:String,sort:Int,reverse:Boolean,local:FolderStyle):List<Volume> {
        val books=list.filter { matches(it,category) }
        val order=if(local.sort<0)sort else local.sort
        val result=when {
            category.startsWith(SERIES) && local.sort<0 -> books.sortedBy {it.volume}
            order==1 || order==2 -> {
                val collator=Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
                val pairs=books.map { v ->
                    val key=if(order==1) v.title else v.author.ifBlank { "\uffff" }
                    collator.getCollationKey(ReaderStore.natural(key)) to v
                }
                pairs.sortedBy { it.first }.map {it.second}
            }
            order==3 -> books.sortedByDescending { it.progress }
            order==4 -> books.sortedByDescending { it.seconds }
            order==5 -> books.sortedByDescending { it.newChapters }
            order==6 -> books.sortedByDescending { it.updatedAt }
            order==7 -> books.sortedWith(compareByDescending<Volume> {it.newChapters>0}
                .thenByDescending {it.favorite}.thenByDescending {maxOf(it.opened,it.updatedAt)}.thenBy {it.title})
            order==8 -> {
                val ranks=local.ids.withIndex().associate { it.value to it.index }
                books.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
            }
            else -> books.sortedByDescending { it.opened }
        }
        val sorted=if(if(local.sort<0)reverse else local.reverse)result.asReversed() else result
        // Keep hand-sorted groups and the order of installments invariant.
        return if(order==8 || category.startsWith(SERIES) || sorted.none {it.pinned})sorted
            else sorted.sortedByDescending {it.pinned}
    }
    fun search(books:List<Volume>,q:String,filter:ShelfFilter=ShelfFilter()):List<Volume> {
        val anyText=q.isBlank()
        if(anyText && !filter.active)return books
        return books.filter { v ->
            filter.matches(v) && (anyText || v.title.contains(q,true) || v.author.contains(q,true) ||
                v.groups.any {it.contains(q,true)} || v.kind.contains(q,true) || v.tags.contains(q,true) ||
                v.series.contains(q,true) || v.sourceName.contains(q,true))
        }
    }
    /** Keep earlier picks in selection order, including those outside the current search. */
    fun selectVisible(selected:List<String>,visible:List<String>,invert:Boolean=false):List<String> {
        val result=selected.toCollection(linkedSetOf())
        for(id in visible)if(!result.add(id) && invert)result.remove(id)
        return result.toList()
    }
    fun range(ids:List<String>,a:Int,b:Int):Set<String> {
        if(a !in ids.indices || b !in ids.indices)return emptySet()
        return ids.subList(minOf(a,b),maxOf(a,b)+1).toSet()
    }
    fun move(ids:List<String>,from:Int,to:Int):List<String> {
        if(from !in ids.indices || to !in ids.indices || from==to)return ids
        return ids.toMutableList().apply {add(to,removeAt(from))}
    }

    fun auto(c:Context,books:List<Volume>)=books.distinctBy { it.id }.filter { v ->
        v.online && !v.finished && v.watch && !v.secret && !v.archived &&
            (v.groups.isEmpty() || v.groups.any { styleFor(c,it).watch })
    }
    private fun styleFor(c:Context,name:String)=ShelfFolders.style(c,name)

    suspend fun check(c:Context,books:List<Volume>,scheduled:Boolean=false,onProgress:(String)->Unit={}):String {
        val queue=if(scheduled)auto(c,books) else books.filter {it.online && !it.archived}.distinctBy {it.id}
        if(queue.isEmpty())return "当前范围没有可检查的连载"
        var fresh=0
        var failed=0
        var checked=0
        for((i,v)in queue.withIndex()) {
            currentCoroutineContext().ensureActive()
            if(!Part.READER.enabled(c) || (scheduled && !Serials.monitoring(c))) break
            if(v.secret && !PrivateShelf.unlocked.value)continue
            if(scheduled && withContext(Dispatchers.IO) {auto(c,listOf(ReaderStore.progress(c,v))).isEmpty()})continue
            val before=updating.value
            if(v.id in before || !updating.compareAndSet(before,before+v.id))continue
            try {
                onProgress("查更  "+(i+1)+" / "+queue.size+"  ·  "+v.title)
                fresh+=Serials.update(c,v.id)
                checked++
            } catch(ce:CancellationException){throw ce}
            catch(_:Exception){failed++}
            finally {updating.update { it-v.id }}
            if(i<queue.lastIndex)delay(if(scheduled)900L else 300L)
        }
        return "完成 "+checked+" 本  ·  新增 "+fresh+" 章"+if(failed>0)"  ·  失败 "+failed+" 本" else ""
    }
}
