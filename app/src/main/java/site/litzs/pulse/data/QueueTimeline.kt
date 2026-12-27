package site.litzs.pulse.data

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

internal enum class QueueMode(val label: String) {
    ORDERED("顺序"), ALL("列表循环"), ONE("单曲循环"), RANDOM("随机")
}
internal enum class QueueChange(val hint:String) {
    NEXT("已加入下一首"), ADDED("已添加至队尾"), REPEATED("已添加另一播放位置"), PLAY("已加入播放队列"),
    DISABLED("音乐模块已关闭"), EMPTY("没有可播放的歌曲"), FULL("队列最多 20,000 项，原队列未更改"),
    INVALID("这项已不在队列中"), RESTRICTED("当前网络不允许播放，请在音乐设置中更改"),
    FAILED("请在前台点播放重试");
    val accepted get()=this in setOf(NEXT,ADDED,REPEATED,PLAY)
}

internal object QueueIds {
    const val LIMIT=20000
    private val counter=AtomicLong(System.currentTimeMillis()*1000L)
    fun create(n:Int)=List(n){counter.incrementAndGet()}
    fun restore(read:List<Long>):List<Long> {
        if(read.any {it<=0 || it>Long.MAX_VALUE/2} || read.distinct().size!=read.size)return create(read.size)
        val last=read.maxOrNull()?:0L
        counter.updateAndGet { maxOf(last,it) }
        return read
    }
}

internal enum class PlaybackIssue { NONE, NETWORK, ACCOUNT, TRACK, LOCAL, LIMITED, POSITION, OTHER }

/** An occurrence identifies a position in this queue, not a file, service or user. */
internal data class Deck(
    val songs:List<Track>,val index:Int,val position:Long,val duration:Long,val buffered:Long,
    val playing:Boolean,val loading:Boolean,val mode:QueueMode,val stopAt:Long,val error:String,val ended:Boolean,
    val ids:List<Long>,val stopAfter:Boolean=false,val seekable:Boolean=true,val failure:PlaybackIssue=PlaybackIssue.NONE,
    val bookMix:BookMix?=null,
    val shuffled:List<Long> = emptyList(),
    // Closing the player keeps a resumable queue. Collapsing just the strip is window-local.
    val dismissed:Boolean=false,
) {
    // Preserve the 5.1 constructor as well as the old queue file format on direct updates.
    constructor(songs: List<Track> = emptyList(), index: Int = 0, position: Long = 0,
                duration: Long = 0, buffered: Long = 0, playing: Boolean = false,
                loading: Boolean = false, mode: QueueMode = QueueMode.ORDERED,
                stopAt: Long = 0, error: String = "", ended: Boolean = false) :
        this(songs,index,position,duration,buffered,playing,loading,mode,stopAt,error,ended,QueueIds.create(songs.size))
    init {require(ids.size==songs.size)}
    val track get() = songs.getOrNull(index)
    val currentId get() = ids.getOrNull(index)
    fun at(i:Int,offset:Long=0L)=copy(index=i,position=offset,buffered=0,
        duration=songs[i].duration.coerceAtLeast(0)*1000L, ended=false,error="",failure=PlaybackIssue.NONE,seekable=true)
    fun withNext(t:Track):List<Track> {
        val selected=track?:return listOf(t)
        if(selected.key==t.key)return songs
        val existing=songs.indices.firstOrNull {songs[it].key==t.key}
        return if(existing==null) insert(listOf(t),true)?.songs?:songs
        else move(existing,index+if(existing<index)0 else 1).songs
    }
    fun insert(more:List<Track>,next:Boolean):Deck? {
        if(more.isEmpty() || more.size>QueueIds.LIMIT-songs.size || more.any {!it.song})return null
        if(songs.isEmpty())return Deck(more,mode=mode).at(0).prepared()
        val slot=if(next)index+1 else songs.size
        val fresh=QueueIds.create(more.size)
        val path=if(shuffled.isEmpty())emptyList() else shuffled.toMutableList().apply {
            addAll(if(next)indexOf(ids[index])+1 else size,fresh)
        }
        return copy(bookMix=null,songs=songs.toMutableList().apply {addAll(slot,more)},
            ids=ids.toMutableList().apply {addAll(slot,fresh)},shuffled=path)
    }
    fun move(from:Int,to:Int):Deck {
        if(from !in songs.indices || to !in songs.indices || from==to)return this
        val order=ids.toMutableList().apply {add(to,removeAt(from))}
        return copy(bookMix=null,songs=songs.toMutableList().apply {add(to,removeAt(from))},
            ids=order,index=order.indexOf(ids[index]))
    }
    fun without(i:Int):Deck {
        if(i !in ids.indices)return this
        if(ids.size==1)return Deck(mode=mode)
        val order=ids.toMutableList().apply {removeAt(i)}
        val path=shuffled-ids[i]
        val keep=if(i==index && path.isNotEmpty())path[shuffled.indexOf(ids[index])%path.size] else ids[index]
        val next=order.indexOf(keep).takeIf {it>=0}?:min(i,order.lastIndex)
        val list=copy(bookMix=null,ids=order,index=next,songs=songs.toMutableList().apply {removeAt(i)},shuffled=path)
        return if(i==index)list.at(next) else list
    }
    fun substitute(t:Track,offset:Long):Deck {
        require(index in songs.indices)
        val fresh=QueueIds.create(1).first()
        return copy(bookMix=null,ids=ids.toMutableList().also {it[index]=fresh},
            shuffled=shuffled.map {if(it==currentId)fresh else it},
            songs=songs.toMutableList().also {it[index]=t}).at(index,offset)
    }
    fun undoAgainst(newer:Deck):Deck {
        val live=newer.currentId?.let {ids.indexOf(it)}?:-1
        if(live>=0)return newer.copy(ids=ids,songs=songs,index=live,bookMix=bookMix,shuffled=shuffled).prepared()
        return copy(playing=newer.playing,loading=false,mode=newer.mode,stopAt=newer.stopAt,stopAfter=newer.stopAfter).prepared()
    }
}

/** Bound the number of actual media sources, even for a 20,000-item list.
 * Repeat and shuffle apply to the entire queue, not just a loaded page. */
internal class PlaybackWindow(val count:Int,val mode:QueueMode,val start:Int,
    private val order:List<Int> = if(mode==QueueMode.RANDOM)resolvePlayerSequentialShuffleOrder(count,start) else (0 until count).toList(),
    val shuffled:List<Long> = emptyList()) {
    constructor(d:Deck):this(d.ids.size,d.mode,d.index,d.playbackIndices(),d.shuffled)
    private val inverse=IntArray(count).also {slots->order.forEachIndexed {i,k->slots[k]=i}}
    private val loop=mode==QueueMode.ALL || mode==QueueMode.RANDOM
    fun around(index:Int):List<Int> {
        require(index in order.indices)
        if(count<=SIZE)return order
        val pivot=inverse[index]
        val from=if(loop)pivot-LEFT else (pivot-LEFT).coerceIn(0,count-SIZE)
        return List(SIZE){i->order[Math.floorMod(from+i,count)]}
    }
    fun shouldExtend(shown:List<Int>,at:Int):Boolean {
        if(count<=SIZE || at !in shown.indices)return false
        return at<=3 && (loop || shown.first()!=0) || at>=shown.lastIndex-4 && (loop || shown.last()!=count-1)
    }
    fun skip(index:Int,by:Int)=order[Math.floorMod(inverse[index]+by,count)]

    /** Keep an automatic two-source choice out of Media3's speculative queue. The next real
     * play creates its own source instead of racing an already buffered NAS representation.
     * Retain the original page for shouldExtend, including long and shuffled lists. */
    fun frame(index: Int, matched: (Int) -> Boolean): PlaybackFrame {
        val page = around(index)
        val slot = page.indexOf(index)
        if (mode == QueueMode.ONE && matched(index))
            return PlaybackFrame(page, page.take(slot + 1), index)
        val boundary = (slot + 1..page.lastIndex).firstOrNull { matched(page[it]) }
        if (boundary != null) return PlaybackFrame(page, page.take(boundary), page[boundary])
        // A short repeating queue might otherwise preload a previous matched item on wrap.
        val wrap = if (loop && page.size == count && page.any(matched)) page.first() else null
        return PlaybackFrame(page, page, wrap)
    }
    companion object {
        const val SIZE=48
        private const val LEFT=14
    }
}

internal class PlaybackFrame(val original: List<Int>, val visible: List<Int>, val continuation: Int?)
