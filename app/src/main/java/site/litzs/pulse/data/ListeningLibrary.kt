package site.litzs.pulse.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

internal data class Mix(val id:String,val title:String,val version:Long,val size:Int,val pinned:Boolean)
internal data class CollectionEntry(val track:Track,val liked:Boolean,val added:Long,val played:Long,
                                    val millis:Long,val offline:Boolean=false)
internal enum class MusicView(val title:String) {
    RECENT("最近听过"),FAVORITES("旧版手机记录"),LOCAL("手机文件"),COPIED("离线副本"),
    NEW("最近添加"),FREQUENT("最近常听"),ALL("已收录")
}
internal class MixConflict:IllegalStateException("歌单已被修改，可另存副本或重新打开")
internal data class IndexSummary(val added:Int,val existing:Int,val conflict:Int)
internal data class TrackHistory(val millis:Long,val week:Long,val month:Long,val last:Long,val hours:List<Long>)
internal enum class ListeningReportSpan(val title:String) { MONTH("月报"), YEAR("年报") }
internal data class ListeningLedgerRow(val uid:String, val day:LocalDate, val ms:Long, val track:Track?)
internal data class ListeningReportTrack(val uid:String, val track:Track?, val millis:Long)
internal data class ListeningReportBucket(val label:String, val millis:Long)
internal data class ListeningReport(
    val span:ListeningReportSpan, val from:LocalDate, val to:LocalDate,
    val total:Long, val activeDays:Int, val tracks:List<ListeningReportTrack>,
    val buckets:List<ListeningReportBucket>,
)

/** Pure rollup of locally recorded slices; never invents days without rows or merges tracks by name. */
internal fun aggregateListening(
    span:ListeningReportSpan, from:LocalDate, to:LocalDate, rows:List<ListeningLedgerRow>,
):ListeningReport {
    require(!to.isBefore(from))
    val valid=rows.filter { !it.day.isBefore(from) && !it.day.isAfter(to) && it.ms>0 }
    val byDay=valid.groupBy {it.day}.mapValues { entry->entry.value.sumOf {it.ms} }
    val total=valid.sumOf {it.ms}
    val tracks=valid.groupBy {it.uid}.map { (uid,list)->
        ListeningReportTrack(uid,list.firstNotNullOfOrNull {it.track},list.sumOf {it.ms})
    }.sortedWith(compareByDescending<ListeningReportTrack> {it.millis}.thenBy {it.uid})
    val buckets=when(span) {
        ListeningReportSpan.MONTH -> generateSequence(from) { if(it<to)it.plusDays(1) else null }
            .map {ListeningReportBucket(it.dayOfMonth.toString()+"日",byDay[it] ?: 0L)}.toList()
        ListeningReportSpan.YEAR -> (1..12).map { month->
            val start=from.withMonth(month).withDayOfMonth(1)
            val end=start.plusMonths(1).minusDays(1)
            val sum=byDay.filterKeys {!it.isBefore(start) && !it.isAfter(end)}.values.sum()
            ListeningReportBucket(month.toString()+"月",sum)
        }
    }
    return ListeningReport(span,from,to,total,byDay.size,tracks,buckets)
}

/** The phone's index is separate from the active queue, remote catalog and NAS acknowledgements. */
internal object ListeningLibrary {
    private class Store(c:Context):SQLiteOpenHelper(c.applicationContext,"listening.db",null,3) {
        override fun onConfigure(db:SQLiteDatabase) {db.setForeignKeyConstraintsEnabled(true)}
        override fun onCreate(db:SQLiteDatabase) {
            db.execSQL("""CREATE TABLE songs(uid TEXT PRIMARY KEY,meta TEXT NOT NULL,
                name TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL,phone INTEGER,
                liked INTEGER DEFAULT 0, added INTEGER DEFAULT 0, played INTEGER DEFAULT 0,
                heard INTEGER DEFAULT 0,copy INTEGER DEFAULT 0,lyrics TEXT)""")
            db.execSQL("CREATE INDEX by_played ON songs(played DESC)")
            db.execSQL("CREATE INDEX by_added ON songs(added DESC)")
            db.execSQL("CREATE TABLE mixes(uid TEXT PRIMARY KEY,title TEXT NOT NULL,rev INTEGER,pinned INTEGER,changed INTEGER)")
            db.execSQL("""CREATE TABLE members(mix TEXT REFERENCES mixes(uid) ON DELETE CASCADE,
                ord INTEGER, song TEXT REFERENCES songs(uid),PRIMARY KEY(mix,ord))""")
            db.execSQL("""CREATE TABLE listening(uid TEXT REFERENCES songs(uid),day TEXT,h INTEGER,ms INTEGER,
                PRIMARY KEY(uid,day,h))""")
            db.execSQL("CREATE INDEX by_day ON listening(day)")
            db.execSQL("CREATE TABLE folders(uri TEXT PRIMARY KEY,label TEXT,updated INTEGER)")
            addCatalog(db)
            addLabels(db)
        }
        private fun addLabels(db:SQLiteDatabase) {
            db.execSQL("""CREATE TABLE label_notes(uid TEXT PRIMARY KEY REFERENCES songs(uid),
                locks TEXT NOT NULL, source TEXT NOT NULL, changed INTEGER NOT NULL)""")
            db.execSQL("CREATE TABLE label_batches(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, source TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE label_undo(batch INTEGER REFERENCES label_batches(id) ON DELETE CASCADE,
                uid TEXT REFERENCES songs(uid), oldmeta TEXT NOT NULL, locks TEXT NOT NULL, source TEXT NOT NULL,
                changed INTEGER NOT NULL, PRIMARY KEY(batch,uid))""")
        }
        private fun addCatalog(db:SQLiteDatabase) {
            db.execSQL("""CREATE TABLE tags(uid TEXT PRIMARY KEY REFERENCES songs(uid) ON DELETE CASCADE,
                genre TEXT NOT NULL,folder TEXT NOT NULL,parent TEXT NOT NULL)""")
            db.execSQL("""CREATE TABLE bookmarks(kind TEXT NOT NULL,name TEXT NOT NULL,credit TEXT NOT NULL,
                cover TEXT NOT NULL REFERENCES songs(uid),pinned INTEGER DEFAULT 0,changed INTEGER,
                PRIMARY KEY(kind,name,credit))""")
            db.execSQL("CREATE INDEX by_album ON songs(album,artist)")
            db.execSQL("CREATE INDEX by_artist ON songs(artist)")
            db.execSQL("CREATE INDEX by_likes ON songs(liked,added DESC)")
        }
        override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
            // Additive schema migrations only. Never rebuild a user's playlists.
            if(oldVersion<2)addCatalog(db)
            if(oldVersion<3)addLabels(db)
        }
    }
    private var open:Store?=null
    @Synchronized private fun db(c:Context)=(open?:Store(c).also {open=it}).writableDatabase
    val revision=MutableStateFlow(0L)
    val catalogRevision=MutableStateFlow(0L)
    private val io=CoroutineScope(SupervisorJob()+Dispatchers.IO.limitedParallelism(1))
    private suspend fun <T> read(c:Context,body:(SQLiteDatabase)->T):T=withContext(Dispatchers.IO){body(db(c))}
    private suspend fun <T> change(c:Context,refreshIndex:Boolean=true,body:(SQLiteDatabase)->T):T=withContext(Dispatchers.IO) {
        val db=db(c)
        db.beginTransaction()
        val result=try {body(db).also {db.setTransactionSuccessful()}}finally{db.endTransaction()}
        if(refreshIndex)catalogRevision.update {it+1}
        revision.update {it+1}
        result
    }
    private fun <T> Cursor.rows(read:(Cursor)->T):List<T> = use {cursor->buildList {while(cursor.moveToNext())add(read(cursor))}}
    private fun encode(t:Track) = JSONObject().put("key",t.key).put("name",t.name).put("artist",t.artist).put("album",t.album)
            .put("source",t.source).put("duration",t.duration).put("cover",t.cover).put("nasCover",t.nasCover)
            .put("document",t.document).put("size",t.bytes)
            .also { if(t.pressing!=Pressing.Empty)it.put("pressing",t.pressing.json()) }.toString()
    private fun store(db:SQLiteDatabase,t:Track,added:Boolean=false) {
        require(t.song && t.key.isNotBlank())
        val meta=encode(t)
        val time=if(added)System.currentTimeMillis() else 0L
        db.execSQL("INSERT OR IGNORE INTO songs(uid,meta,name,artist,album,phone,added) VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(t.key,meta,t.name.musicKey(),t.artist.musicKey(),t.album.musicKey(),if(t.document.startsWith("content://"))1 else 0,time))
        // A stale play queue must never reinstate a reverted edit or overwrite a correction.
        if (added) db.execSQL("UPDATE songs SET added=? WHERE uid=? AND added=0",arrayOf<Any>(time,t.key))
        if (t.pressing.original==null) db.execSQL("""UPDATE songs SET meta=?,name=?,artist=?,album=? WHERE uid=?
            AND NOT EXISTS(SELECT 1 FROM label_notes WHERE uid=?)""",
            arrayOf<Any>(meta,t.name.musicKey(),t.artist.musicKey(),t.album.musicKey(),t.key,t.key))
    }
    private fun parse(raw:String):Track {
        val j=JSONObject(raw)
        return Track(j.getString("key"),j.optString("name"),j.optString("artist"),j.optString("album"),
            j.optString("source"),j.optInt("duration"),"song","","",j.optLong("size"),j.optString("cover"),
            j.optString("document"),j.optString("nasCover"),Pressing.read(j.optJSONObject("pressing")))
    }
    private fun item(it:Cursor)=CollectionEntry(parse(it.getString(0)),it.getInt(1)==1,it.getLong(2),
        it.getLong(3),it.getLong(4),it.getInt(5)==1)
    suspend fun lookup(c:Context,id:String)=read(c){db->
        db.rawQuery("SELECT meta,liked,added,played,heard,copy FROM songs WHERE uid=?",arrayOf(id)).rows(::item).firstOrNull()
    }
    suspend fun entries(c:Context,category:MusicView,query:String="",limit:Int=20000):List<CollectionEntry> = read(c){db->
        val filter=when(category) {
            MusicView.RECENT->"played>0"
            MusicView.FAVORITES->"liked=1"
            MusicView.LOCAL->"phone=1"
            MusicView.COPIED->"copy=1"
            MusicView.NEW->"added>0"
            MusicView.FREQUENT->"heard>0"
            else->"1=1"
        }
        val by=when(category) {
            MusicView.LOCAL->"artist,name"
            MusicView.FREQUENT->"ms30 DESC,played DESC"
            MusicView.RECENT->"played DESC"
            else->"added DESC,rowid DESC"
        }
        val needle=query.musicKey()
        val sql=if(category==MusicView.FREQUENT)
            """WITH summary AS (SELECT uid,SUM(ms) AS ms30 FROM listening WHERE day>=? GROUP BY uid)
                SELECT meta,liked,added,played,ms30,copy FROM songs JOIN summary USING(uid)""" else
            "SELECT meta,liked,added,played,heard,copy FROM songs"
        val args=buildList {
            if(category==MusicView.FREQUENT)add(LocalDate.now().minusDays(29).toString())
            add(needle);add(needle);add(needle)
        }
        db.rawQuery("$sql WHERE $filter AND (instr(name,?) OR instr(artist,?) OR instr(album,?)) ORDER BY $by LIMIT "+
            limit.coerceIn(1,QueueIds.LIMIT),args.toTypedArray()).rows(::item)
    }
    /** A user-approved metadata import, not an offline copy. No deletion on a partial or
     * stale remote catalog. Keep edits and skip any ID that now identifies a different take. */
    suspend fun collectNas(c:Context,profile:NasProfile,tracks:List<Track>)=change(c){db->
        check(Part.MUSIC.enabled(c) && NasAccess.accepts(c,profile))
        val generation=NasAccess.changes.value
        val paired=NasAccess.library(c).firstOrNull {it.identity!=profile.identity}
        val existing=db.rawQuery("SELECT meta FROM songs WHERE phone=0",null).rows {parse(it.getString(0))}
            .filter {it.onNas}.associateBy {it.document}
        val prefix="litz-nas:"+profile.identity+":"
        val selected=tracks.distinctBy {it.key}
        require(selected.size in 1..QueueIds.LIMIT)
        var fresh=0
        var conflict=0
        var known=0
        for(song in selected) {
            require(song.document.startsWith(prefix) && song.key=="nas-"+site.litzs.pulse.reader.digest(song.document))
            val current=existing[song.document]
            val linked=paired?.let {existing["litz-nas:"+it.identity+":"+song.document.removePrefix(prefix)]}
            when {
                current!=null && !current.sameRecording(song,false)->conflict++
                current!=null -> {store(db,song,true);known++}
                linked!=null && linked.sameRecording(song)->known++
                linked!=null -> conflict++
                else->{store(db,song,true);fresh++}
            }
        }
        check(Part.MUSIC.enabled(c) && generation==NasAccess.changes.value && NasAccess.accepts(c,profile))
        IndexSummary(fresh,known,conflict)
    }

    suspend fun register(c:Context,tracks:List<Track>,lyrics:Map<String,String> = emptyMap())=
        registerIndexed(c,tracks,lyrics,emptyMap())
    suspend fun registerIndexed(c:Context,tracks:List<Track>,lyrics:Map<String,String>,tags:Map<String,SongTags>)=change(c){db->
        tracks.forEach {t->
            store(db,t,true)
            tags[t.key]?.let {
                db.execSQL("INSERT OR REPLACE INTO tags(uid,genre,folder,parent) VALUES(?,?,?,?)",
                    arrayOf(t.key,it.genre,it.folder,it.folderKey))
            }
            lyrics[t.key]?.let {uri->db.execSQL("UPDATE songs SET lyrics=? WHERE uid=?",arrayOf(uri,t.key))}
        }
    }
    suspend fun lyric(c:Context,id:String)=read(c){db->db.rawQuery("SELECT lyrics FROM songs WHERE uid=?",arrayOf(id))
        .use {if(it.moveToFirst() && !it.isNull(0))it.getString(0)else null}}
    suspend fun local(c:Context,t:Track,exists:Boolean)=change(c){db->
        store(db,t,true)
        db.execSQL("UPDATE songs SET copy=? WHERE uid=?",arrayOf<Any>(if(exists)1 else 0,t.key))
    }
    /** Fixture cleanup through the library's own transaction lock and revision signals. */
    suspend fun purge(c:Context,keys:List<String>) {
        if (keys.isEmpty()) return
        change(c){db->
            for(chunk in keys.distinct().chunked(400)) {
                val marks=chunk.joinToString(","){"?"}
                val args=chunk.toTypedArray()
                db.delete("listening","uid IN ($marks)",args)
                db.delete("members","song IN ($marks)",args)
                db.delete("bookmarks","cover IN ($marks)",args)
                db.delete("tags","uid IN ($marks)",args)
                db.delete("label_undo","uid IN ($marks)",args)
                db.delete("label_notes","uid IN ($marks)",args)
                db.delete("songs","uid IN ($marks)",args)
            }
        }
    }
    suspend fun rememberFolder(c:Context,uri:String,label:String)=change(c){db->
        db.execSQL("INSERT OR REPLACE INTO folders(uri,label,updated) VALUES(?,?,?)",arrayOf<Any>(uri,label,System.currentTimeMillis()))
    }
    suspend fun folders(c:Context)=read(c){db->db.rawQuery("SELECT uri,label FROM folders ORDER BY updated DESC",null)
        .rows {it.getString(0) to it.getString(1)}}
    suspend fun forgetFolder(c:Context,uri:String)=change(c){it.execSQL("DELETE FROM folders WHERE uri=?",arrayOf(uri))}
    suspend fun like(c:Context,t:Track,on:Boolean)=change(c){db->
        store(db,t,on)
        db.execSQL("UPDATE songs SET liked=? WHERE uid=?",arrayOf<Any>(if(on)1 else 0,t.key))
        edited(db, "favorites")
    }

    fun heard(c:Context,t:Track,ms:Long) {
        if(ms !in 1..30000 || !MusicRoutes.prefs(c).getBoolean("record",true))return
        val now=System.currentTimeMillis()
        val app=c.applicationContext
        io.launch {runCatching {record(app,t,ms,now)}}
    }
    suspend fun record(c:Context,t:Track,ms:Long,now:Long) {
        if(ms !in 1..30000 || !MusicRoutes.prefs(c).getBoolean("record",true))return
        var inserted=false
        change(c,refreshIndex=false){db->
            inserted=db.rawQuery("SELECT 1 FROM songs WHERE uid=?",arrayOf(t.key)).use {!it.moveToFirst()}
            store(db,t)
            db.execSQL("UPDATE songs SET played=max(played,?),heard=heard+? WHERE uid=?",arrayOf<Any>(now,ms,t.key))
            for(slice in timeSlices(now,ms,ZoneId.systemDefault())) {
                val day=slice.day.toString()
                db.execSQL("INSERT OR IGNORE INTO listening(uid,day,h,ms) VALUES(?,?,?,0)",arrayOf<Any>(t.key,day,slice.hour))
                db.execSQL("UPDATE listening SET ms=ms+? WHERE uid=? AND day=? AND h=?",arrayOf<Any>(slice.millis,t.key,day,slice.hour))
            }
        }
        if(inserted)catalogRevision.update {it+1}
    }
    suspend fun history(c:Context,t:Track):TrackHistory=read(c){db->
        val today=LocalDate.now()
        val week=today.minusDays(today.dayOfWeek.value.toLong()-1)
        val month=today.withDayOfMonth(1)
        val hours=MutableList(24){0L}
        var all=0L;var w=0L;var m=0L
        db.rawQuery("SELECT day,h,ms FROM listening WHERE uid=?",arrayOf(t.key)).use {cursor->
            while(cursor.moveToNext()){
                val date=LocalDate.parse(cursor.getString(0))
                val ms=cursor.getLong(2)
                all+=ms
                if(!date.isBefore(week))w+=ms
                if(!date.isBefore(month))m+=ms
                if(date==today)hours[cursor.getInt(1)]+=ms
            }
        }
        val last=db.rawQuery("SELECT played FROM songs WHERE uid=?",arrayOf(t.key)).use {if(it.moveToFirst())it.getLong(0) else 0L}
        TrackHistory(all,w,m,last,hours)
    }

    /** Monthly/annual report from the existing local listening table only. */
    suspend fun report(c:Context,span:ListeningReportSpan,anchor:LocalDate=LocalDate.now()):ListeningReport=read(c){db->
        val from=when(span) {
            ListeningReportSpan.MONTH -> anchor.withDayOfMonth(1)
            ListeningReportSpan.YEAR -> anchor.withDayOfYear(1)
        }
        val to=when(span) {
            ListeningReportSpan.MONTH -> from.plusMonths(1).minusDays(1)
            ListeningReportSpan.YEAR -> from.plusYears(1).minusDays(1)
        }
        val rows=db.rawQuery("""SELECT n.uid,n.day,SUM(n.ms),s.meta FROM listening n
            LEFT JOIN songs s ON s.uid=n.uid WHERE n.day>=? AND n.day<=?
            GROUP BY n.uid,n.day,s.meta""",arrayOf(from.toString(),to.toString())).rows {cursor->
            val day=runCatching {LocalDate.parse(cursor.getString(1))}.getOrNull() ?: return@rows null
            val meta=if(cursor.isNull(3))null else runCatching {parse(cursor.getString(3))}.getOrNull()
            ListeningLedgerRow(cursor.getString(0),day,cursor.getLong(2),meta)
        }.filterNotNull()
        aggregateListening(span,from,to,rows)
    }

    /** Exact full credit and the same source bucket only; never split multi-artist credits or merge homonyms. */
    suspend fun artistTracks(c:Context,artist:String,originKey:String):List<Track> {
        val credit=artist.musicKey()
        if(credit.isEmpty())return emptyList()
        return read(c){db->
            db.rawQuery("SELECT meta FROM songs WHERE artist=? ORDER BY name,uid LIMIT ${QueueIds.LIMIT}",
                arrayOf(credit)).rows {parse(it.getString(0))}
                .filter {it.artistOriginKey()==originKey}
        }
    }

    suspend fun mixes(c:Context):List<Mix> = read(c){db->
        db.rawQuery("""SELECT uid,title,rev,(SELECT count(*) FROM members WHERE mix=mixes.uid),pinned
            FROM mixes ORDER BY pinned DESC,changed DESC""",null).rows {
            Mix(it.getString(0),it.getString(1),it.getLong(2),it.getInt(3),it.getInt(4)==1)
        }
    }
    suspend fun catalog(c:Context) = read(c){db->
        db.rawQuery("""SELECT meta,copy,genre,folder,parent FROM songs LEFT JOIN tags USING(uid)
            ORDER BY songs.rowid LIMIT ${QueueIds.LIMIT}""",null).rows {cursor->
            val t=parse(cursor.getString(0))
            val tags=when {
                !cursor.isNull(2)->SongTags(cursor.getString(2),cursor.getString(3),cursor.getString(4))
                t.phoneAudio->SongTags.from(android.net.Uri.parse(t.document))
                else->SongTags()
            }
            CatalogSong(t,cursor.getInt(1)==1,tags)
        }
    }

    private fun readBookmarks(db:SQLiteDatabase) = db.rawQuery("""
        SELECT b.kind,b.name,b.credit,s.meta,b.pinned FROM bookmarks b JOIN songs s ON s.uid=b.cover
        ORDER BY b.pinned DESC,b.changed DESC,b.rowid DESC""",null).rows {
        val key=LibraryKey(LibraryFacet.valueOf(it.getString(0)),it.getString(1),it.getString(2))
        MusicBookmark(key,parse(it.getString(3)),it.getInt(4)==1)
    }
    suspend fun bookmarks(c:Context) = read(c,::readBookmarks)
    suspend fun bookmark(c:Context,t:Track,kind:LibraryFacet,on:Boolean)=change(c){db->
        val key=requireNotNull(t.collectionKey(kind))
        if(on) {
            store(db,t,true)
            db.execSQL("INSERT OR IGNORE INTO bookmarks(kind,name,credit,cover,changed) VALUES(?,?,?,?,?)",
                arrayOf<Any>(kind.name,key.name,key.credit,t.key,System.currentTimeMillis()))
        } else db.execSQL("DELETE FROM bookmarks WHERE kind=? AND name=? AND credit=?",
            arrayOf(kind.name,key.name,key.credit))
    }
    suspend fun pinBookmark(c:Context,b:MusicBookmark)=change(c){db->
        db.execSQL("UPDATE bookmarks SET pinned=1-pinned WHERE kind=? AND name=? AND credit=?",
            arrayOf(b.id.facet.name,b.id.name,b.id.credit))
    }
    suspend fun group(c:Context,key:LibraryKey)=read(c){db->
        require(key.name.isNotBlank())
        val (match,args)=when(key.facet){
            LibraryFacet.ARTIST->"artist=?" to arrayOf(key.name)
            LibraryFacet.ALBUM->"album=? AND artist=?" to arrayOf(key.name,key.credit)
            else->error("只有专辑或歌手可以收藏")
        }
        db.rawQuery("SELECT meta FROM songs WHERE $match ORDER BY rowid LIMIT ${QueueIds.LIMIT}",args)
            .rows {parse(it.getString(0))}
    }

    // The first screen never parses a whole playlist or scans a folder.
    suspend fun home(c:Context)=read(c){db->
        val likes=db.rawQuery("SELECT count(*) FROM songs WHERE liked=1",null).use {it.moveToFirst();it.getInt(0)}
        fun covers(where:String,sort:String,limit:Int) = db.rawQuery(
            "SELECT meta FROM songs WHERE $where ORDER BY $sort DESC,rowid DESC LIMIT $limit",null)
            .rows {parse(it.getString(0))}
        val mixes=db.rawQuery("""SELECT uid,title,rev,(SELECT count(*) FROM members WHERE mix=m.uid),pinned,
            (SELECT s.meta FROM members r JOIN songs s ON s.uid=r.song WHERE r.mix=m.uid AND r.ord=0)
            FROM mixes m ORDER BY pinned DESC,changed DESC""",null).rows {
            CoverMix(Mix(it.getString(0),it.getString(1),it.getLong(2),it.getInt(3),it.getInt(4)==1),
                if(it.isNull(5))null else parse(it.getString(5)))
        }
        MusicHomeSnapshot(likes,covers("liked=1","added",1).firstOrNull(),mixes,readBookmarks(db),
            covers("played>0","played",12),covers("added>0","added",12))
    }
    private fun checkVersion(db:SQLiteDatabase,m:Mix) {
        val current=db.rawQuery("SELECT rev FROM mixes WHERE uid=?",arrayOf(m.id)).use {if(it.moveToFirst())it.getLong(0) else -1L}
        if(m.version!=current)throw MixConflict()
    }
    suspend fun tracks(c:Context,m:Mix)=read(c){db->
        checkVersion(db,m)
        val tracks=db.rawQuery("SELECT songs.meta FROM members JOIN songs ON songs.uid=members.song WHERE mix=? ORDER BY ord",
            arrayOf(m.id)).rows {parse(it.getString(0))}
        checkVersion(db,m)
        tracks
    }
    suspend fun save(c:Context,name:String,songs:List<Track>,edit:Mix?=null):Mix = change(c){db->
        val title=name.trim().take(80)
        require(title.isNotBlank() && songs.size<=QueueIds.LIMIT && songs.all {it.song}){"请输入歌单名，最多 20,000 项"}
        if(edit!=null)checkVersion(db,edit)
        val id=edit?.id?:UUID.randomUUID().toString()
        val revision=(edit?.version?:0)+1
        val pinned=edit?.pinned==true
        db.execSQL("INSERT OR REPLACE INTO mixes(uid,title,rev,pinned,changed) VALUES(?,?,?,?,?)",
            arrayOf<Any>(id,title,revision,if(pinned)1 else 0,System.currentTimeMillis()))
        db.execSQL("DELETE FROM members WHERE mix=?",arrayOf(id))
        songs.distinctBy {it.key}.forEach {store(db,it,true)}
        db.compileStatement("INSERT INTO members(mix,ord,song) VALUES(?,?,?)").use {statement->
            songs.forEachIndexed {i,t->
                statement.bindString(1,id);statement.bindLong(2,i.toLong());statement.bindString(3,t.key)
                statement.executeInsert()
            }
        }
        Mix(id,title,revision,songs.size,pinned)
    }
    suspend fun pin(c:Context,m:Mix)=change(c){db->
        checkVersion(db,m)
        db.execSQL("UPDATE mixes SET pinned=?,rev=rev+1 WHERE uid=?",arrayOf<Any>(if(m.pinned)0 else 1,m.id))
    }
    suspend fun remove(c:Context,m:Mix)=change(c){db->
        checkVersion(db,m)
        db.execSQL("DELETE FROM mixes WHERE uid=?",arrayOf(m.id))
        if (m.id !in AudioBooks.ids(c)) edited(db, m.id)
    }.also {AudioBooks.mark(c,m.id,false)}

    // Optional additive metadata. Older installations can continue reading all
    // existing tables. Only explicit removals, never partial scans, yield deletes.
    private fun edited(db: SQLiteDatabase, key: String) {
        db.execSQL("CREATE TABLE IF NOT EXISTS personal_edits(uid TEXT PRIMARY KEY,changed INTEGER NOT NULL)")
        db.execSQL("INSERT OR REPLACE INTO personal_edits(uid,changed) VALUES(?,?)",
            arrayOf<Any>(key, System.currentTimeMillis()))
    }

    internal class PersonalMix(val id: String, val title: String, val changed: Long, val songs: List<Track>)

    /** One local snapshot for identity matching, compare-and-set and ordered
     * membership. This API accepts only already cataloged recording keys. */
    internal class PersonalLibrary(private val db: SQLiteDatabase) {
        fun songs(key: String? = null, played: Boolean = false, liked: Boolean = false): List<CollectionEntry> {
            val filter = when {
                key != null -> " WHERE uid=?"
                played -> " WHERE played>0"
                liked -> " WHERE liked=1"
                else -> ""
            }
            return with(ListeningLibrary) {
                db.rawQuery("SELECT meta,liked,added,played,heard,copy FROM songs" + filter +
                    " ORDER BY added DESC,rowid DESC", key?.let { arrayOf(it) }).rows(::item)
            }
        }

        fun edits(): Map<String, Long> {
            val present = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='personal_edits'",
                null).use { it.moveToFirst() }
            if (!present) return emptyMap()
            return with(ListeningLibrary) {
                db.rawQuery("SELECT uid,changed FROM personal_edits", null).rows {
                    it.getString(0) to it.getLong(1)
                }.toMap()
            }
        }

        fun mixes(id: String? = null): List<PersonalMix> = with(ListeningLibrary) {
            val where = if (id == null) "" else " WHERE uid=?"
            db.rawQuery("SELECT uid,title,changed FROM mixes" + where,
                id?.let { arrayOf(it) }).rows { cursor ->
                val key = cursor.getString(0)
                val songs = db.rawQuery("""SELECT songs.meta FROM members JOIN songs ON songs.uid=members.song
                    WHERE mix=? ORDER BY ord""", arrayOf(key)).rows { parse(it.getString(0)) }
                PersonalMix(key, cursor.getString(1), cursor.getLong(2), songs)
            }
        }

        fun replaceMix(id: String, title: String, keys: List<String>, at: Long) {
            db.execSQL("INSERT OR IGNORE INTO mixes(uid,title,rev,pinned,changed) VALUES(?,?,0,0,?)",
                arrayOf<Any>(id, title, at))
            db.execSQL("UPDATE mixes SET rev=rev+1,title=?,changed=? WHERE uid=?", arrayOf<Any>(title, at, id))
            db.execSQL("DELETE FROM members WHERE mix=?", arrayOf(id))
            db.compileStatement("INSERT INTO members(mix,ord,song) VALUES(?,?,?)").use { stmt ->
                keys.forEachIndexed { i, key ->
                    stmt.bindString(1, id)
                    stmt.bindLong(2, i.toLong())
                    stmt.bindString(3, key)
                    stmt.executeInsert()
                }
            }
        }

        fun removeMix(id: String) {
            db.execSQL("DELETE FROM mixes WHERE uid=?", arrayOf(id))
            ListeningLibrary.edited(db, id)
        }

        fun replaceLikes(keys: Set<String>) {
            db.execSQL("UPDATE songs SET liked=0 WHERE liked=1")
            keys.forEach { db.execSQL("UPDATE songs SET liked=1 WHERE uid=?", arrayOf(it)) }
            ListeningLibrary.edited(db, "favorites")
        }

        fun lastPlayed(key: String, at: Long) {
            // Remote listening never fabricates heard milliseconds or local statistics.
            db.execSQL("UPDATE songs SET played=? WHERE uid=?", arrayOf<Any>(at, key))
        }
    }

    suspend fun <T> personal(c: Context, write: Boolean, active: () -> Boolean, catalogChange: Boolean = true,
                             body: PersonalLibrary.() -> T?): T? =
        withContext(Dispatchers.IO) {
            val db = db(c)
            val job = currentCoroutineContext()
            db.beginTransactionNonExclusive()
            try {
                check(active())
                val result = PersonalLibrary(db).body() ?: return@withContext null
                if (write) {
                    synchronized(RssRequests) {
                        synchronized(NasAccess) {
                            job.ensureActive()
                            check(active())
                            db.setTransactionSuccessful()
                            db.endTransaction()
                        }
                    }
                    if (catalogChange) catalogRevision.update { it + 1 }
                    revision.update { it + 1 }
                }
                result
            } finally {
                if (db.inTransaction()) db.endTransaction()
            }
        }

    private const val details="""SELECT s.meta,n.locks,s.lyrics,n.source,n.changed
        FROM songs s LEFT JOIN label_notes n USING(uid)"""
    private fun Cursor.label():LabelRow {
        val values=getString(1).orEmpty().split(',')
        return LabelRow(parse(getString(0)),LabelField.entries.filter { it.name in values }.toSet(),
            !getString(2).isNullOrBlank(),getString(3).orEmpty(),getLong(4))
    }
    private fun row(db: SQLiteDatabase,uid:String)=db.rawQuery("$details WHERE s.uid=?",arrayOf(uid)).use {
        if(it.moveToFirst())it.label() else null
    }
    suspend fun label(c:Context,t:Track)=read(c){db->row(db,t.key) ?: LabelRow(t)}
    suspend fun labels(c:Context)=read(c) { db ->
        db.rawQuery("$details ORDER BY s.rowid DESC LIMIT ${QueueIds.LIMIT}",null).rows {it.label()}
    }
    suspend fun batches(c:Context)=read(c) { db->
        db.rawQuery("""SELECT b.id,b.at,b.source,count(*) FROM label_batches b JOIN label_undo u ON u.batch=b.id
            GROUP BY b.id ORDER BY b.id DESC""",null).rows {LabelBatch(it.getLong(0),it.getLong(1),it.getString(2),it.getInt(3))}
    }
    private fun flags(set:Set<LabelField>)=set.sortedBy { it.ordinal }.joinToString(",") {it.name}
    private fun updateLabel(db:SQLiteDatabase,old:Track,t:Track,locks:String,source:String,at:Long) {
        require(t.key==old.key && t.document==old.document && t.source==old.source && t.originalLabel==old.originalLabel)
        db.execSQL("UPDATE songs SET meta=?,name=?,artist=?,album=? WHERE uid=?",
            arrayOf(encode(t),t.name.musicKey(),t.artist.musicKey(),t.album.musicKey(),t.key))
        if (at==0L) db.execSQL("DELETE FROM label_notes WHERE uid=?",arrayOf(t.key))
        else db.execSQL("INSERT OR REPLACE INTO label_notes(uid,locks,source,changed) VALUES(?,?,?,?)",
            arrayOf<Any>(t.key,locks,source,at))
        // A bookmark follows its selected cover when its display labels change.
        for (kind in listOf(LibraryFacet.ALBUM,LibraryFacet.ARTIST)) {
            val a=old.collectionKey(kind) ?: continue
            val b=t.collectionKey(kind) ?: continue
            if (a==b)continue
            db.execSQL("""UPDATE OR IGNORE bookmarks SET name=?,credit=?
                WHERE cover=? AND kind=? AND name=? AND credit=?""",
                arrayOf(b.name,b.credit,t.key,kind.name,a.name,a.credit))
        }
    }

    private fun applyLabels(db:SQLiteDatabase,edits:List<LabelChange>):Long {
        require(edits.isNotEmpty() && edits.size<=QueueIds.LIMIT && edits.distinctBy {it.after.key}.size==edits.size)
        val now=System.currentTimeMillis()
        db.execSQL("INSERT INTO label_batches(at,source) VALUES(?,?)",arrayOf<Any>(now,edits.first().source))
        val batch=db.rawQuery("SELECT last_insert_rowid()",null).use {it.moveToFirst();it.getLong(0)}
        for (edit in edits) {
            val t=edit.before.track
            var current=row(db,t.key)
            if(current==null && edit.before.changed==0L) {
                store(db,t,true)
                current=row(db,t.key)
            }
            if(current==null || current.changed!=edit.before.changed || current.locked!=edit.before.locked ||
                current.track.copy(state=t.state,detail=t.detail)!=t) throw LabelConflict()
            db.execSQL("INSERT INTO label_undo(batch,uid,oldmeta,locks,source,changed) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(batch,t.key,encode(current.track),flags(current.locked),current.source,current.changed))
            updateLabel(db,current.track,edit.after,flags(edit.locks),edit.source,now)
        }
        db.execSQL("DELETE FROM label_batches WHERE id NOT IN(SELECT id FROM label_batches ORDER BY id DESC LIMIT 50)")
        return batch
    }
    /** Read mixes, their ordered membership, favorites and catalog in one SQLite snapshot. */
    suspend fun forVault(c:Context)=read(c) { db ->
        db.beginTransactionNonExclusive()
        try {
            val stamp=catalogRevision.value
            val songs=db.rawQuery("$details ORDER BY s.rowid",null).rows { it.label() }
            val likes=db.rawQuery("SELECT uid FROM songs WHERE liked=1",null).rows { it.getString(0) }.toSet()
            val members=mutableMapOf<String,MutableList<String>>()
            db.rawQuery("SELECT mix,song FROM members ORDER BY mix,ord",null).use {cursor->
                while(cursor.moveToNext())members.getOrPut(cursor.getString(0)){arrayListOf()}.add(cursor.getString(1))
            }
            val mixes=db.rawQuery("SELECT uid,title,pinned FROM mixes ORDER BY changed,rowid",null).rows {
                VaultMix(it.getString(1),it.getInt(2)==1,members[it.getString(0)].orEmpty())
            }
            VaultLibrary(stamp,songs,likes,mixes,readBookmarks(db))
        } finally {db.endTransaction()}
    }

    /** Only additions. Existing mixes, edits and playback history never get replaced. */
    suspend fun recover(c:Context,plan:VaultPlan,finish:()->Unit)=change(c) { db->
        if(catalogRevision.value!=plan.stamp)throw LabelConflict()
        val now=System.currentTimeMillis()
        if(plan.edits.isNotEmpty()) applyLabels(db,plan.edits)
        plan.likes.forEach { key->db.execSQL("UPDATE songs SET liked=1 WHERE uid=?",arrayOf(key)) }
        for (b in plan.marks) {
            db.execSQL("INSERT OR IGNORE INTO bookmarks(kind,name,credit,cover,pinned,changed) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(b.id.facet.name,b.id.name,b.id.credit,b.cover.key,if(b.pinned)1 else 0,now))
        }
        db.compileStatement("INSERT INTO members(mix,ord,song) VALUES(?,?,?)").use {stmt->
            plan.mixes.forEach { mix->
                val id=UUID.randomUUID().toString()
                db.execSQL("INSERT INTO mixes(uid,title,rev,pinned,changed) VALUES(?,?,1,?,?)",
                    arrayOf<Any>(id,mix.title,if(mix.pinned)1 else 0,now))
                mix.keys.forEachIndexed {i,key->
                    stmt.bindString(1,id);stmt.bindLong(2,i.toLong());stmt.bindString(3,key)
                    stmt.executeInsert()
                }
            }
        }
        finish()
    }

    suspend fun applyLabels(c:Context,edits:List<LabelChange>)=change(c) {db -> applyLabels(db,edits)}
    suspend fun undoLabels(c:Context,batch:Long)=change(c) { db->
        val newest=db.rawQuery("SELECT max(id) FROM label_batches",null).use {it.moveToFirst();it.getLong(0)}
        if(newest!=batch || batch<=0L)throw LabelConflict()
        db.rawQuery("SELECT oldmeta,locks,source,changed FROM label_undo WHERE batch=?",arrayOf(batch.toString())).use { rows->
            while(rows.moveToNext()) {
                val old=parse(rows.getString(0))
                val current=row(db,old.key) ?: throw LabelConflict()
                updateLabel(db,current.track,old,rows.getString(1),rows.getString(2),rows.getLong(3))
            }
        }
        db.execSQL("DELETE FROM label_batches WHERE id=?",arrayOf<Any>(batch))
    }
}
