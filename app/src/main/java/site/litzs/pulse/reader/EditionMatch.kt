package site.litzs.pulse.reader

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import site.litzs.pulse.data.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

/** Ignore a publisher's chapter numbering, never use a bare chapter number as a fuzzy match. */
internal class TocAlignment(private val before:List<String>,private val after:List<String>) {
    companion object {
        private val number=Regex("""^(?:第[0-9一二三四五六七八九十百千万零〇两]+[章话回节卷篇集]|[0-9]+[.、:：)）-])[\s.:：、-]*""")
        private val separators=Regex("""[\s\p{P}]+""")
        private fun key(title:String):String {
            val value=title.trim().take(300)
            return separators.replace(number.replaceFirst(value,"").searchText(),"")
                .ifEmpty {value.searchText()}
        }
    }
    private val a=before.map {key(it)}
    private val b=after.map {key(it)}
    private val indices=b.indices.groupBy {b[it]}
    private val oldIndices=a.indices.groupBy {a[it]}
    private val memo=mutableMapOf<Int,Int>()
    fun target(i:Int):Int? = memo.getOrPut(i) { find(i) ?: -1 }.takeIf {it>=0}
    private fun find(i:Int):Int? {
        val name=a.getOrNull(i)?.takeIf {it.isNotBlank()} ?:return null
        val candidates=indices[name] ?: return null
        if (candidates.size==1 && oldIndices[name]?.size==1) return candidates.first()
        if (candidates.size>200) return null
        fun score(at:Int)=listOf(-1,1,-2,2).sumOf { d->
            val neighbour=a.getOrNull(i+d)
            if (!neighbour.isNullOrBlank() && neighbour!=name && neighbour==b.getOrNull(at+d)) 3-abs(d) else 0
        }
        val scores=candidates.associateWith {score(it)}
        val best=scores.values.maxOrNull()?:0
        if (best==0) return null
        return scores.filterValues {it==best}.keys.singleOrNull()
    }
    /** A proportional estimate is only used to scroll the chooser and is never auto-submitted. */
    fun near(i:Int)=((i.toLong()*after.size/max(before.size,1)).toInt()).coerceIn(0,max(after.lastIndex,0))
    fun alignOffset(old:String,new:String,position:Int):Int? {
        if(position==0)return 0
        if(old==new)return position.coerceIn(0,new.length)
        val pivot=position.coerceIn(0,old.length)
        for (radius in listOf(36,18,9,5)) {
            val start=max(0,pivot-radius)
            val anchor=old.substring(start,min(old.length,pivot+radius))
            if(anchor.trim().length<4)continue
            val at=new.indexOf(anchor)
            if(at>=0 && new.indexOf(anchor,at+1)<0)return at+pivot-start
        }
        val lineStart=old.lastIndexOf('\n',pivot-1)+1
        val lineEnd=old.indexOf('\n',pivot).takeIf {it>=0}?:old.length
        val line=old.substring(lineStart,lineEnd)
        if(line.trim().length>=4) {
            val at=new.indexOf(line)
            if(at>=0 && new.indexOf(line,at+1)<0)return at+pivot-lineStart
        }
        for(anchor in listOf(old.substring(pivot,min(old.length,pivot+28)),old.substring(max(0,pivot-28),pivot))) {
            if(anchor.trim().length<5)continue
            val at=new.indexOf(anchor)
            if(at>=0 && new.indexOf(anchor,at+1)<0)return if(old.startsWith(anchor,pivot))at else at+anchor.length
        }
        return null
    }
}

internal data class OriginalWork(
    val book:Volume,val title:String,val author:String,val site:String,val url:String,
    val names:List<String>,val chapter:Int,val page:Int,val stamp:String,val overrideName:String,
    val undoable:Boolean, val chapterSite:String=site,
) {
    private val normalizedTitle=title.searchText()
    private val normalizedAuthor=author.searchAuthor()
    fun compatible(option:SearchEdition)=option.name.isNotBlank() && option.name==normalizedTitle &&
        (normalizedAuthor.isBlank() || option.author.isBlank() || option.author==normalizedAuthor) &&
        option.site.mode=="legado" && option.site.comic==book.comic && !option.hit.sub &&
        option.hit.file.isBlank() && option.hit.url.isNotBlank() && (option.site.id!=site || option.hit.url!=url)
    fun matches(option:SearchEdition)=compatible(option) && normalizedAuthor.isNotBlank() && option.author.isNotBlank()
}

internal data class EditionPreview(
    val old:OriginalWork,val edition:SearchEdition,val toc:List<WebChapter>,val suggested:Int?,
    val fromSearch:Boolean=false,
) {
    val exact get()=suggested!=null && old.matches(edition)
}

internal object Editions {
    fun spacing(c:Context)=ReaderStore.prefs(c).getInt("edition-spacing-ms",0).coerceIn(0,30000)
    fun setSpacing(c:Context,millis:Int) {
        require(millis in 0..30000)
        ReaderStore.prefs(c).edit().putInt("edition-spacing-ms",millis).apply()
    }
    suspend fun verify(c:Context,site:ReadingSource)=withContext(Dispatchers.IO){
        check(Part.READER.enabled(c)){"阅读已停用"}
        val active=Sources.list(c).firstOrNull {it.id==site.id && it.enabled}
        require(active!=null && active.ruleVersion==site.ruleVersion){"书源已变动，请重新搜索"}
    }
    private fun undo(c:Context,id:String)=java.io.File(ReaderStore.folder(c,id),"previous-edition.json")
    fun entry(info:JSONObject,i:Int)=info.getJSONArray("chapters").getJSONObject(i)
    fun effective(record:JSONObject):JSONObject=record.optJSONObject("using")?:record
    fun fileKey(entry:JSONObject):String="web-"+digest(entry.field("variant")+entry.field("url"))
    fun details(c:Context,v:Volume,index:Int=v.page):OriginalWork {
        val info=Serials.exportIndex(c,v)
        val i=Serials.indexOf(info,v.pages[index].src)
        require(i>=0){"目录已变化，请重新打开"}
        val p=ReaderStore.prefs(c)
        val replacement=entry(info,i).obj("using")
        return OriginalWork(v,p.getString(v.id+"searchName",null).orEmpty().ifBlank {v.title},
            p.getString(v.id+"searchAuthor",null).orEmpty().ifBlank {v.author},
            info.field("site"),info.field("book"),info.getJSONArray("chapters").objects().map {it.field("title")},
            i,index,digest(info.toString()),replacement.field("name"),undo(c,v.id).isFile,
            replacement.field("site").ifBlank { info.field("site") })
    }
    fun available(c:Context,old:OriginalWork):List<ReadingSource> = Sources.list(c).filter { s ->
        s.mode=="legado" && s.comic==old.book.comic && s.participation(c)==Participation.READY &&
            ReadingStep.TOC.problem(s).isBlank() && ReadingStep.BODY.problem(s).isBlank()
    }

    suspend fun candidates(c:Context,old:OriginalWork,sites:List<ReadingSource>,keyword:String=old.title,
                           previous:Map<String,SearchPage> = emptyMap(),
                           matchingOnly:Boolean=false,
                           each:(List<SearchEdition>,SearchPage)->Unit) = coroutineScope {
        val next=AtomicInteger()
        val delivery=Mutex()
        val pace=Mutex()
        val gap=spacing(c)
        val query=keyword.searchText()
        val version=Sources.revision.value
        fun allowed()=Part.READER.enabled(c) && (!old.book.secret || PrivateShelf.unlocked.value) &&
            (!matchingOnly || version==Sources.revision.value)
        var last=0L
        repeat(min(3,sites.size)) {
            launch {
                while(isActive) {
                    if(!allowed())break
                    val source=sites.getOrNull(next.getAndIncrement())?:break
                    if(gap>0)pace.withLock {
                        val wait=if(last==0L)0L else gap-(android.os.SystemClock.elapsedRealtime()-last)
                        if(wait>0)delay(wait)
                        last=android.os.SystemClock.elapsedRealtime()
                    }
                    ensureActive()
                    if(!allowed())break
                    val prior=previous[source.id]?:SearchPage(source)
                    val start=android.os.SystemClock.elapsedRealtime()
                    fun elapsed()=android.os.SystemClock.elapsedRealtime()-start
                    val result=try {
                        withTimeoutOrNull(22000) {
                            withContext(Dispatchers.IO) {
                                verify(c,source)
                                ReadingStep.SEARCH.requireReady(c,source)
                                val found=Catalog.find(c,source,keyword,num=prior.number+1)
                                ensureActive()
                                verify(c,source)
                                ReadingStep.SEARCH.requireReady(c,source)
                                val urls=prior.listing?.items.orEmpty().mapTo(hashSetOf()){it.url}
                                val items=found.items.asSequence()
                                    .filter { it.url.isNotBlank() && !it.sub && (source.id!=old.site || it.url!=old.url) && urls.add(it.url) }
                                    .map {SearchEdition(source,it)}.filter {!matchingOnly || old.compatible(it)}
                                    .sortedBy {it.rank(query)}.toList()
                                val page=prior.append(found,elapsed())
                                // Only matching titles need to survive dismissal of the reader sheet.
                                items to if(!matchingOnly)page else page.copy(listing=page.listing?.copy(
                                    items=prior.listing?.items.orEmpty()+items.map {it.hit}))
                            }
                        }?: (emptyList<SearchEdition>() to prior.copy(problem="连接超时",millis=elapsed()))
                    } catch(e:CancellationException){throw e}
                      catch(e:Exception){emptyList<SearchEdition>() to prior.copy(problem=Outcome.from(e).display,
                          millis=elapsed(),origin=(e as? ExtraOrigin)?.origin.orEmpty())}
                    ensureActive()
                    delivery.withLock {each(result.first,result.second)}
                }
            }
        }
    }

    private fun align(old:OriginalWork,edition:SearchEdition,toc:List<WebChapter>,fromSearch:Boolean=false):EditionPreview {
        require(toc.size in 1..30000){"目录为空或章节超过 3 万"}
        require(old.compatible(edition)){"书名、作者或类型不一致，不能替换原书"}
        val match=if(old.matches(edition))TocAlignment(old.names,toc.map {it.name}).target(old.chapter) else null
        return EditionPreview(old,edition,toc,match,fromSearch)
    }

    suspend fun preview(c:Context,old:OriginalWork,edition:SearchEdition):EditionPreview =
        withContext(Dispatchers.IO) {
            require(old.compatible(edition)){"书名、作者或类型不一致，不能替换原书"}
            verify(c,edition.site)
            val toc=WebRules.chapters(c,edition.site,edition.hit.url)
            verify(c,edition.site)
            align(old,edition,toc)
        }

    /** Reuse the directory the user is looking at. Do not start another cross-source search. */
    suspend fun compare(c:Context,id:String,edition:SearchEdition,toc:List<WebChapter>):EditionPreview =
        withContext(Dispatchers.IO) {
            val v=ReaderStore.load(c,id)
            check(!v.archived && !v.secret && !v.quiet && v.online) {"请重新选择书架中的书"}
            val old=details(c,v)
            verify(c,edition.site)
            require(edition.site.mode=="legado" && v.comic==edition.site.comic &&
                !edition.hit.sub && edition.hit.file.isBlank() && old.matches(edition)) {"书名、作者或类型不一致，请从书籍详情手动换源"}
            require(old.site!=edition.site.id || old.url!=edition.hit.url) {"已是这个版本"}
            ReadingStep.TOC.requireReady(c,edition.site)
            ReadingStep.BODY.requireReady(c,edition.site)
            align(old,edition,toc,fromSearch=true)
        }

    private fun checkPosition(c:Context,plan:EditionPreview,current:Volume) {
        val expected=plan.old.book
        check(Part.READER.enabled(c) && !current.archived && current.id==expected.id &&
            current.secret==expected.secret && (!current.secret || PrivateShelf.unlocked.value) &&
            (!plan.fromSearch || (!current.secret && !current.quiet)) &&
            current.page==expected.page && current.offset==expected.offset && current.location==expected.location &&
            current.percent==expected.percent && current.finished==expected.finished) {"书架或进度已变化，请重新核对换源"}
        val id=EditionJournal.resolve(c,Serials.id(plan.edition.site,plan.edition.hit))
        require(id==current.id || !ReaderStore.meta(c,id).isFile) {"此版本已在书架，请从书架打开"}
    }

    suspend fun sample(c:Context,preview:EditionPreview,i:Int):Segment =
        withContext(Dispatchers.IO) {
            verify(c,preview.edition.site)
            WebRules.read(c,preview.edition.site,preview.toc[i],preview.toc.mapTo(hashSetOf()){it.url})
        }

    suspend fun replace(c:Context,plan:EditionPreview,to:Int,onlyChapter:Boolean):Volume = withContext(Dispatchers.IO) {
        val old=plan.old
        require(to in plan.toc.indices)
        val v=old.book
        val edition=plan.edition
        val site=edition.site
        val hit=edition.hit
        require(old.compatible(edition) && (!plan.fromSearch || old.matches(edition))){"书名、作者或类型不一致，不能替换原书"}
        checkPosition(c,plan,ReaderStore.load(c,v.id))
        val active=Sources.list(c).firstOrNull {it.id==site.id && it.enabled}
        require(active!=null && active.ruleVersion==site.ruleVersion){"书源已变动，请重新搜索"}
        val segment=sample(c,plan,to)
        val part=plan.toc[to]
        val new=JSONObject().put("site",site.id).put("name",site.name).put("book",hit.url)
        fun chapter(ch:WebChapter)=JSONObject().put("title",ch.name).put("url",ch.url).put("variant",site.id+"|")
        val now=chapter(part)
        if(v.comic) {
            require(segment.images.isNotEmpty()){"此章没有图片，已保留原版"}
            now.put("images",org.json.JSONArray(segment.images))
        } else require(segment.body.isNotBlank() && segment.body.toByteArray().size<=2_000_000){"新章节为空或过长，已保留原版"}
        Serials.exclusive(v.id) {
            val before=verified(c,old)
            val existing=ReaderStore.load(c,v.id)
            checkPosition(c,plan,existing)
            verify(c,site)
            val dir=ReaderStore.folder(c,v.id)
            if(v.comic) {
                val image=segment.images.first()
                val path=java.io.File(dir,"web-"+digest(image))
                if(!path.isFile) BookNet.download(c,site,image,path,true)
            } else BookFiles.atomic(java.io.File(dir,fileKey(now)),segment.body.toByteArray())
            val after=if(onlyChapter) {
                val copy=JSONObject(before.toString())
                entry(copy,old.chapter).put("using",now.put("site",site.id).put("name",site.name).put("book",hit.url))
                copy
            } else new
                .put("originSite",before.field("originSite").ifBlank {before.field("site")})
                .put("originBook",before.field("originBook").ifBlank {before.field("book")})
                .put("chapters",org.json.JSONArray().apply {
                    plan.toc.forEachIndexed {i,item->put(if(i==to)now else chapter(item))}
                })
            val operation=currentCoroutineContext()
            operation.ensureActive()
            val revision=Sources.revision.value
            verify(c,site)
            ReadingStep.TOC.requireReady(c,site)
            ReadingStep.BODY.requireReady(c,site)
            checkPosition(c,plan,ReaderStore.progress(c,existing))
            EditionJournal.install(c,existing,before,after,old.page,if(onlyChapter)old.chapter else to,
                preserveSections=onlyChapter,undoFile=if(onlyChapter)null else undo(c,v.id)) {
                operation.ensureActive()
                check(revision==Sources.revision.value){"书源已变动，请重新搜索"}
                ReadingStep.INFO.requireReady(c,site)
                ReadingStep.TOC.requireReady(c,site)
                ReadingStep.BODY.requireReady(c,site)
                checkPosition(c,plan,ReaderStore.progress(c,existing))
            }
        }
    }
    private fun verified(c:Context,old:OriginalWork):JSONObject {
        val v=ReaderStore.load(c,old.book.id)
        require(Part.READER.enabled(c) && !v.archived && (!v.secret || PrivateShelf.unlocked.value)){"请先打开书架并解锁"}
        val info=Serials.exportIndex(c,v)
        check(digest(info.toString())==old.stamp && v.pages==old.book.pages){"目录已有变化，请刷新后重试"}
        return info
    }
    suspend fun revert(c:Context,old:OriginalWork,chapter:Boolean):Volume=withContext(Dispatchers.IO) {
        Serials.exclusive(old.book.id) {
            val v=ReaderStore.load(c,old.book.id)
            val before=verified(c,old)
            if(chapter) {
                val after=JSONObject(before.toString())
                require(entry(after,old.chapter).remove("using")!=null){"本章没有替换记录"}
                EditionJournal.install(c,v,before,after,old.page,old.chapter,preserveSections=true)
            } else {
                val file=undo(c,v.id)
                val saved=JSONObject(android.util.AtomicFile(file).readFully().decodeToString())
                val result=EditionJournal.restore(c,v,before,saved)
                file.delete()
                result
            }
        }
    }
}
