package site.litzs.pulse.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import site.litzs.pulse.reader.digest
import site.litzs.pulse.reader.objects

internal enum class NasRoute(val label: String) { HOME("家庭直连"), RELAY("服务器中转") }
internal class NasError(val hint: String,val code:Int=0): IOException(hint)

internal class NasProfile(
    val mode: NasRoute, val base: String, val account: String, private val secret: String,
    private val gate: String, val allowLan: Boolean, val identity: String = UUID.randomUUID().toString(),
) {
    val url = base.trim().trimEnd('/').toHttpUrl()
    val useKey get() = account.isBlank()

    init {
        require(url.username.isEmpty() && url.password.isEmpty() && url.query==null && url.fragment==null)
        require(base.length <= 512 && !base.contains('\\') && !base.contains('@') && !base.contains(".."))
        require(identity.matches(Regex("[a-f0-9-]{36}")))
        require(account.length <= 160 && secret.length in 1..1024)
        require((account+secret).none(Char::isISOControl))
        if (!url.isHttps) {
            val bytes = url.host.split('.').mapNotNull { it.toIntOrNull() }
            val home = bytes.size==4 && bytes.joinToString(".")==url.host && bytes.all { it in 0..255 } &&
                (bytes[0]==10 || bytes[0]==192 && bytes[1]==168 || bytes[0]==172 && bytes[1] in 16..31)
            if (mode!=NasRoute.HOME || !home || !allowLan || useKey)
                throw NasError("HTTP 仅限已确认的家庭内网 IPv4，请使用普通音乐账号。中转和 API 密钥要求 HTTPS")
        }
        if (mode==NasRoute.RELAY && !gate.matches(Regex("[a-zA-Z0-9_-]{32,128}")))
            throw NasError("请填写中转服务器生成的访问码")
        if (mode==NasRoute.HOME) require(gate.isEmpty())
    }

    /** A verified password renewal must not invalidate all songs in the owner's
     * playlists. A different account, service, relay gate or unnamed key is new. */
    fun renew(previous:NasProfile?):NasProfile {
        if(previous==null || mode!=previous.mode || url!=previous.url || account!=previous.account ||
            gate!=previous.gate || useKey && secret!=previous.secret)return this
        return NasProfile(mode,base,account,secret,gate,allowLan,previous.identity)
    }
    fun token() = if (useKey) "API 密钥" else "音乐账号"
    internal fun external() = JSONObject().put("address",url.toString()).put("mode",mode.name).put("account",account)
        .put("credential",secret).put("gate",gate).put("lan",allowLan).put("identity",identity).toString()

    fun request(name: String, fields: Map<String,String> = emptyMap()): Request {
        require(name in setOf("ping","getAlbumList2","getAlbum","search3","getPlaylists","getPlaylist",
            "getStarred2","getSong","getArtist","getCoverArt","getLyricsBySongId","getLyrics","stream") ||
            mode==NasRoute.HOME && name in setOf("star","unstar","updatePlaylist"))
        val endpoint = url.newBuilder().addPathSegment("rest").addPathSegment(name+".view").build()
        val form = FormBody.Builder().add("v","1.16.1").add("c","Litz").add("f","json")
        if (useKey) form.add("apiKey",secret)
        else {
            val salt = ByteArray(16).also { entropy.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            // Legacy Subsonic's per-request t, never a password store or URL parameter.
            val t = MessageDigest.getInstance("MD5").digest((secret+salt).toByteArray())
                .joinToString("") { "%02x".format(it) }
            form.add("u",account).add("s",salt).add("t",t)
        }
        for ((k,v) in fields) {
            require(k !in setOf("u","s","t","p","apiKey") && v.length <= 512)
            form.add(k,v)
        }
        return Request.Builder().url(endpoint).post(form.build())
            .header("Cache-Control","no-store").apply {
                if (mode==NasRoute.RELAY) header("X-Litz-Gate",gate)
            }.build()
    }

    companion object {
        private val entropy = SecureRandom()
        fun decode(s: String): NasProfile {
            val j = JSONObject(s)
            return NasProfile(NasRoute.valueOf(j.getString("mode")), j.getString("address"),j.optString("account"),
                j.getString("credential"),j.optString("gate"),j.getBoolean("lan"),j.getString("identity"))
        }
    }
}

internal object NasAccess {
    private val profileRevision = MutableStateFlow(0L)
    val changes = profileRevision.asStateFlow()
    private fun state(c: Context) = c.getSharedPreferences("nas-playback",0)
    fun route(c: Context) = if (state(c).getBoolean("relay",false)) NasRoute.RELAY else NasRoute.HOME
    private fun vault(c: Context, route: NasRoute) = LocalSecret(c,"playback-"+route.name.lowercase())
    @Synchronized fun read(c: Context, route: NasRoute = NasAccess.route(c)): NasProfile? = vault(c,route).load()?.let(NasProfile::decode)
    @Synchronized fun select(c: Context, p: NasProfile) {
        val previous=runCatching {read(c,p.mode)}.getOrNull()
        if(previous!=null && previous.identity!=p.identity) {
            InboxMonitor.stop(c)
            MusicRoutes.pair(c,false)
            if(previous.mode==NasRoute.HOME)MusicRoutes.allowEdits(c,previous,false)
        }
        vault(c,p.mode).save(p.external())
        MusicRoutes.verified.clear()
        state(c).edit().putBoolean("relay",p.mode==NasRoute.RELAY).apply()
        profileRevision.update { it + 1L }
    }
    /** Called only after every requested endpoint has authenticated. Keep old
     * grants and route preferences intact until all sealed writes succeed. */
    @Synchronized
    fun installVerified(c:Context, inputs:List<NasProfile>, revision:Long):NasProfile {
        require(inputs.size in 1..2 && inputs.distinctBy { it.mode }.size==inputs.size)
        if (revision!=changes.value) throw NasError("连接已变动，请重新扫码")
        val previous=inputs.associate { it.mode to read(c,it.mode) }
        val next=inputs.map { it.renew(previous[it.mode]) }
        val written=mutableListOf<NasRoute>()
        try {
            for (p in next) {
                vault(c,p.mode).save(p.external())
                written.add(p.mode)
            }
        } catch (e:Exception) {
            for (route in written.asReversed()) {
                vault(c,route).save(previous[route]?.external())
            }
            throw e
        }
        val replaced=next.filter { p -> previous[p.mode]?.let { it.identity!=p.identity }==true }
        if(replaced.isNotEmpty()) {
            InboxMonitor.stop(c)
            MusicRoutes.pair(c,false)
            if(replaced.any { it.mode==NasRoute.HOME })
                MusicRoutes.prefs(c).edit().remove("write").apply()
        }
        val primary=next.first()
        state(c).edit().putBoolean("relay",primary.mode==NasRoute.RELAY).apply()
        MusicRoutes.verified.clear()
        if(next.size==2) {
            MusicRoutes.pair(c,true)
            MusicRoutes.change(c,RoutePreference.AUTO)
        }
        notifyRoutes()
        return browse(c) ?: primary
    }
    @Synchronized fun forget(c: Context, route: NasRoute) {
        InboxMonitor.stop(c)
        MusicRoutes.pair(c,false)
        if(route==NasRoute.HOME)MusicRoutes.prefs(c).edit().remove("write").apply()
        vault(c,route).save(null)
        profileRevision.update { it + 1L }
    }
    fun notifyRoutes(){profileRevision.update {it+1}}
    private class Working(val network:android.net.Network?,val changes:Long,val expires:Long,val mode:NasRoute)
    @Volatile private var working:Working?=null
    private fun network(c:Context)=c.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork
    private fun workingRoute(c:Context):NasRoute? {
        val item=working ?: return null
        return item.mode.takeIf {item.network==network(c) && item.changes==changes.value &&
            android.os.SystemClock.elapsedRealtime()<item.expires}
    }
    fun browse(c:Context):NasProfile?=read(c)?.let { MusicRoutes.chosen(c,it,workingRoute(c)) }

    /** A user may spend longer than the transient route hint reviewing an import.
     * Keep the selected connection valid only within the same confirmed account pair. */
    fun accepts(c:Context,p:NasProfile):Boolean {
        if(MusicRoutes.preference(c)==RoutePreference.AUTO && MusicRoutes.paired(c))
            return read(c,p.mode)?.identity==p.identity
        return browse(c)?.identity==p.identity
    }

    /** Wi-Fi is not necessarily the home network. Replay one read on a confirmed partner
     * for connectivity errors only. Never replay a write, auth error or TLS failure. */
    suspend fun page(c:Context,client:NasMusic,section:NasList,page:Int,text:String="",group:NasGroup?=null)
        :Pair<NasMusic,NasPage> = withContext(Dispatchers.IO) {
        check(Part.MUSIC.enabled(c))
        MusicRoutes.ensureNetwork(c)
        val before=changes.value
        if(!accepts(c,client.profile))
            throw NasError("当前音乐账号已更换，请重新打开曲库")
        val radio=network(c)
        val api=try {
            val result=client.browse(section,page,text,group)
            ensureActive()
            check(before==changes.value && Part.MUSIC.enabled(c))
            return@withContext client to result
        } catch(e:IOException) {
            ensureActive()
            val failed=e is java.net.SocketTimeoutException || e is java.net.ConnectException ||
                e is java.net.UnknownHostException || e is java.net.NoRouteToHostException ||
                (e is NasError && e.code in setOf(502,503,504))
            if(!failed || !Part.MUSIC.enabled(c) || before!=changes.value ||
                MusicRoutes.preference(c)!=RoutePreference.AUTO || !MusicRoutes.paired(c) ||
                read(c,client.profile.mode)?.identity!=client.profile.identity)throw e
            MusicRoutes.ensureNetwork(c)
            val partner=read(c,client.profile.mode.other) ?: throw e
            NasMusic(partner)
        }
        val result=api.browse(section,page,text,group)
        ensureActive()
        check(Part.MUSIC.enabled(c) && before==changes.value && MusicRoutes.paired(c) &&
            MusicRoutes.preference(c)==RoutePreference.AUTO && read(c,api.profile.mode)?.identity==api.profile.identity)
        if(network(c)==radio)working=Working(radio,before,android.os.SystemClock.elapsedRealtime()+120000,api.profile.mode)
        api to result
    }
    fun library(c:Context):List<NasProfile> {
        val selected=read(c) ?: return emptyList()
        if(!MusicRoutes.paired(c))return listOf(selected)
        return listOfNotNull(selected,read(c,selected.mode.other))
    }
    fun resolve(c: Context, t: Track,prefer:NasRoute?=null): NasMusic {
        check(Part.MUSIC.enabled(c))
        val p = NasRoute.entries.firstNotNullOfOrNull { mode ->
            read(c,mode)?.takeIf { profile -> t.document.startsWith("litz-nas:"+profile.identity+":") }
        } ?: throw NasError("请重新选择飞牛连接")
        val destination=MusicRoutes.chosen(c,p,prefer ?: workingRoute(c))
        return NasMusic(destination,original=p.identity)
    }
}

internal val Track.onNas get() = document.startsWith("litz-nas:")
// A Subsonic image ID is an opaque form field, never an image URL or a file path.
internal fun String.artToken() = trim().takeIf {
    it.length in 1..240 && !it.equals("null",true) && it.none(Char::isISOControl) &&
        "://" !in it && !it.startsWith('/') && !it.startsWith("data:",true)
}.orEmpty()
internal class MissingNasArt : IOException("曲库暂无封面")
internal data class NasGroup(val id:String,val title:String,val by:String,val count:Int,val album:Boolean,val performer:Boolean=false,val cover:String="")
internal data class NasPage(val groups:List<NasGroup> = emptyList(), val tracks:List<Track> = emptyList(),
    val more:Boolean = false, val total:Int = tracks.size, val songPage: Int = 0)
internal enum class NasList(val title: String) {
    TRACKS("歌曲"), PLAYLISTS("歌单"), FAVORITES("喜欢"), RECENT("专辑"), SEARCH("搜索")
}

internal class NasMusic(val profile: NasProfile, private val client: Call.Factory = PlaybackTransport.use(http),private val original:String=profile.identity) {
    internal fun withTransport(calls: Call.Factory) = NasMusic(profile, calls, original)
    private fun id(s: String) = s.also { require(it.isNotBlank() && it.length<=240 && it.none(Char::isISOControl)) }
    private fun song(row: JSONObject, parentArt:String = ""): Track {
        val uuid = id(row.getString("id"))
        val item = "litz-nas:"+profile.identity+":"+uuid
        val albumArt = parentArt.ifEmpty { row.optString("albumId").artToken() }
        val art = row.optString("coverArt").artToken().ifEmpty { albumArt }
        return Track("nas-"+digest(item),row.optString("title").ifBlank { "无标题" }.take(200),
            row.optString("artist").take(160),row.optString("album").take(160),"飞牛",
            row.optInt("duration").coerceAtLeast(0),"song","","",row.optLong("size"),
            "",item,art,Pressing(
                year=row.optString("year").takeIf { (it.toIntOrNull() ?: 0) in 1..9999 }.orEmpty(),
                credit=row.optString("albumArtist").take(180), number=row.optInt("track").takeIf { it>0 }?.toString().orEmpty(),
                disc=row.optInt("discNumber").takeIf { it>0 }?.toString().orEmpty(),
                releaseId=row.optString("musicBrainzAlbumId").take(36),recordingId=row.optString("musicBrainzId").take(36),
                sourceCodec=MusicProbe.catalog(row.optString("suffix"),row.optString("contentType")),
                nasAlbumArt=albumArt.takeUnless { it==art }.orEmpty()))
    }
    private fun identifier(t: Track): String {
        val prefix = "litz-nas:"+original+":"
        require(t.document.startsWith(prefix) && t.key=="nas-"+digest(t.document))
        return id(t.document.removePrefix(prefix))
    }
    suspend fun verifyRecording(t:Track, online: Track? = null) {
        val source=identifier(t)
        if(original==profile.identity && online == null)return
        val key=MusicRoutes.verifiedKey(t,profile)
        val now=android.os.SystemClock.elapsedRealtime()
        val previous=if (online == null) MusicRoutes.verified[key] else null
        if(previous!=null && now-previous<120000)return
        val other=try {
            song(query("getSong","id" to source).getJSONObject("song"))
        } catch(e:NasError) {
            if(!e.hint.startsWith("找不到播放接口"))throw e
            // Read-only relays from 5.1 can verify against a search result.
            browse(NasList.SEARCH,0,t.originalLabel.title).tracks.firstOrNull {
                it.document=="litz-nas:"+profile.identity+":"+source
            }?:throw RecordingConflict()
        }
        if(other.document!="litz-nas:"+profile.identity+":"+source || !t.sameRecording(other))
            throw RecordingConflict()
        // Duration tolerances and absent recording IDs are not transitive. Validate the live
        // copy against both endpoints, even if a different occurrence just checked the same NAS ID.
        if (online != null) {
            if (!online.sameAlbumRecording(t) || !t.sameAlbumRecording(other) ||
                !online.sameAlbumRecording(other)) throw RecordingConflict()
            return
        }
        if(MusicRoutes.verified.size>400)MusicRoutes.verified.clear()
        MusicRoutes.verified[key]=now
    }
    suspend fun star(c:Context,t:Track,on:Boolean) {
        require(original==profile.identity && MusicRoutes.editAllowed(c,profile)){"请在直连设置中允许飞牛写入"}
        query(if(on)"star" else "unstar","id" to identifier(t))
    }
    suspend fun addToOwnedPlaylist(c:Context,t:Track,list:NasGroup) {
        require(MusicRoutes.editAllowed(c,profile) && !list.album && profile.account.isNotBlank() &&
            profile.account==list.by && original==profile.identity){"仅可编辑当前账号自己的歌单"}
        val current=query("getPlaylist","id" to id(list.id)).getJSONObject("playlist")
        require(current.optString("owner")==profile.account && current.optInt("songCount")==list.count){
            "歌单已变动，请刷新后再试"
        }
        query("updatePlaylist","playlistId" to list.id,"songIdToAdd" to identifier(t))
    }
    fun stream(t: Track) = profile.request("stream",mapOf("id" to identifier(t),"format" to "raw"))
    /** A receiver receipt only confirms disk I/O. Check a bounded range of the
     * selected library recording before promoting that receipt to playable. */
    suspend fun confirmAudio(t:Track)=withContext(Dispatchers.IO) {
        verifyRecording(t)
        val req=stream(t).newBuilder().header("Range","bytes=0-511").build()
        client.newCall(req).execute().use {res->
            val mime=res.body.contentType()
            if(!res.isSuccessful || (mime?.type!="audio" && mime?.subtype!="octet-stream"))
                throw NasError("已找到曲目，但未取得音频，请检查播放权限与飞牛文件")
            if(res.code==206 && !res.header("Content-Range").orEmpty().startsWith("bytes 0-"))
                throw NasError("飞牛返回了不正确的音频范围，请稍后重试")
            val sample=res.peekBody(512L).bytes()
            if(sample.size<16 || sample.decodeToString().trimStart().firstOrNull() in listOf('<','{','['))
                throw NasError("没有收到可播放的音频，尚未关联")
        }
    }
    private fun bounded(res:Response,cap:Int):ByteArray {
        if (!res.isSuccessful) throw NasError(when (res.code) {
            401,403 -> "访问被拒绝，请检查音乐账号或中转访问码"
            404 -> "找不到播放接口，请填写 Navidrome 根地址并检查中转访问码"
            502,503,504 -> "中转尚未连到飞牛，请检查家庭侧服务"
            else -> "音乐服务暂不可用，请核对连接"
        },res.code)
        if(res.body.contentLength()>cap) throw NasError("结果过大，试试更具体的关键词")
        val raw = res.peekBody(cap+1L).bytes()
        if (raw.size !in 1..cap) throw NasError("结果过大或为空，试试更具体的关键词")
        return raw
    }
    private suspend fun bytes(req:Request):ByteArray = withContext(Dispatchers.IO) {
        client.newCall(req).execute().use { bounded(it,6 shl 20) }
    }
    // Scrolling away or cancelling a whole-library read must release the HTTP slot.
    // Do not change the separate write path or replay playlist changes.
    private suspend fun cancellableRead(req: Request, cap: Int, cover: ((String?) -> Unit)? = null): ByteArray = suspendCancellableCoroutine { wait ->
        val job=client.newCall(req)
        wait.invokeOnCancellation { job.cancel() }
        job.enqueue(object:Callback {
            override fun onFailure(call:Call,e:IOException) {
                wait.resumeWith(Result.failure(e))
            }
            override fun onResponse(call:Call,response:Response) {
                val value=try { Result.success(response.use {
                    // Navidrome may send a successful image response for a provisional
                    // placeholder. It must never become the permanent album artwork.
                    if (cover != null && (it.code == 404 || it.isSuccessful && it.cacheControl.noStore &&
                        it.header("ETag")==null && it.header("Last-Modified")==null)) throw MissingNasArt()
                    bounded(it,cap).also { _ -> cover?.invoke(Transfer.COVER.route(req, it)) }
                }) }
                    catch(e:Exception) { Result.failure(e) }
                wait.resumeWith(value)
            }
        })
    }
    private suspend fun query(name: String, vararg args: Pair<String,String>): JSONObject =
        withContext(Dispatchers.IO) {
            val req = profile.request(name, args.toMap())
            val data = if (name == "search3") cancellableRead(req, 6 shl 20) else bytes(req)
            val root = JSONObject(data.decodeToString()).getJSONObject("subsonic-response")
            if (root.optString("status")!="ok") throw NasError(when(root.optJSONObject("error")?.optInt("code")) {
                40,41,42,43,44 -> "音乐账号或 API 密钥未通过验证"
                50 -> "音乐账号缺少此曲库的权限"
                70 -> "专辑或歌单已变更，请刷新列表"
                else -> "音乐服务未能完成查询，检查 Navidrome 版本或账号权限"
            })
            root
        }

    suspend fun verify() = query("ping").optString("serverVersion").take(32)

    /** OpenSubsonic empty-query inventory. Explicit user action, read only.
     * Never hand a partial scan to the catalog when the remote page fails or repeats. */
    suspend fun inventory(c:Context,progress:suspend (Int)->Unit):List<Track> = withContext(Dispatchers.IO) {
        val result=linkedMapOf<String,Track>()
        val pageSize=200
        var offset=0
        val revision=NasAccess.changes.value
        while(true) {
            ensureActive()
            check(Part.MUSIC.enabled(c) && revision==NasAccess.changes.value && NasAccess.accepts(c,profile))
            MusicRoutes.ensureNetwork(c)
            val response=query("search3","query" to "\"\"","songCount" to pageSize.toString(),
                "songOffset" to offset.toString(),"albumCount" to "0","artistCount" to "0")
            val batch=requireNotNull(response.optJSONObject("searchResult3")).optJSONArray("song")?.objects().orEmpty()
            if(batch.isEmpty())break
            if(batch.size>pageSize || offset>QueueIds.LIMIT*2)throw NasError("曲库分页异常，可先收录当前专辑")
            val before=result.size
            var valid=0
            for(raw in batch) {
                if(raw.optBoolean("isDir") || raw.optBoolean("isVideo"))continue
                val entry=song(raw)
                valid++
                val other=result.put(entry.key,entry)
                if(other!=null && other!=entry)throw NasError("扫描期间曲目有变化，请重新读取")
            }
            if(result.size>QueueIds.LIMIT)throw NasError("超过 20,000 首，请从专辑或歌单分批收录")
            if(valid>0 && result.size==before)throw NasError("音乐服务返回了重复页，未修改手机曲库")
            progress(result.size)
            offset+=batch.size
            if(batch.size<pageSize)break
            delay(180L)
        }
        check(Part.MUSIC.enabled(c) && revision==NasAccess.changes.value && NasAccess.accepts(c,profile))
        result.values.toList()
    }
    suspend fun browse(kind: NasList, page: Int, text: String = "", group: NasGroup? = null): NasPage =
        withContext(Dispatchers.IO) {
            require(page in 0..999)
            fun groups(obj: JSONObject?, key: String, album: Boolean) = obj?.optJSONArray(key)?.objects()
                .orEmpty().map { row ->
                    val groupId=id(row.getString("id"))
                    NasGroup(groupId,row.optString("name").take(200),
                        row.optString(if (album) "artist" else "owner").take(150),row.optInt("songCount"),album,
                        cover=row.optString("coverArt").artToken().ifEmpty { if(album)groupId.artToken() else "" })
                }
            fun songs(obj: JSONObject?, key: String, albumArt:String="") = obj?.optJSONArray(key)?.objects().orEmpty()
                .filter { !it.optBoolean("isDir") && !it.optBoolean("isVideo") }.map { song(it,albumArt) }
            fun tracks(list: List<Track>): NasPage {
                // Navidrome returns the full playlist. Keep its order and duplicate occurrences.
            // The player limits the active media-source window independently from the LazyColumn.
            return NasPage(tracks=list,total=list.size)
            }
            when {
                group?.performer==true -> {
                val artist=query("getArtist","id" to id(group.id)).optJSONObject("artist")
                NasPage(groups=groups(artist,"album",true))
            }
            group != null -> {
                    val record = if(group.album) query("getAlbum","id" to id(group.id)).optJSONObject("album")
                        else query("getPlaylist","id" to id(group.id)).optJSONObject("playlist")
                    // A playlist cover is not an album cover, even for a one-song playlist.
                    val art=if(group.album)record?.optString("coverArt").orEmpty().artToken()
                        .ifEmpty { group.cover.artToken() }.ifEmpty { group.id.artToken() } else ""
                    tracks(songs(record,if(group.album)"song" else "entry",art))
                }
                kind == NasList.TRACKS -> {
                    val count = 120
                    // OpenSubsonic all-songs search on Navidrome. Do not walk albums:
                    // even a library with one album per song costs one request per page.
                    val root = query("search3", "query" to "\"\"", "songCount" to (count + 1).toString(),
                        "songOffset" to (page * count).toString(), "albumCount" to "0", "artistCount" to "0")
                        .optJSONObject("searchResult3") ?: throw NasError("当前服务未返回歌曲列表，可切换到专辑或歌单")
                    val raw = root.optJSONArray("song")?.objects().orEmpty()
                    if (raw.size > count + 1) throw NasError("当前服务不支持歌曲分页，可切换到专辑或歌单")
                    val batch = raw.take(count).filterNot { it.optBoolean("isVideo") || it.optBoolean("isDir") }.map { song(it) }
                    NasPage(tracks = batch.distinctBy { it.key }, more = raw.size > count, songPage = page)
                }
                kind==NasList.PLAYLISTS -> NasPage(groups=groups(query("getPlaylists")
                    .optJSONObject("playlists"),"playlist",false))
                kind==NasList.FAVORITES -> tracks(songs(query("getStarred2").optJSONObject("starred2"),"song"))
                kind==NasList.SEARCH -> {
                    require(text.isNotBlank())
                    val response = query("search3","query" to text.trim(),"songCount" to "81",
                        "songOffset" to (page*80).toString(),"albumCount" to (if(page==0)"20" else "0"),"artistCount" to (if(page==0)"20" else "0"))
                    val rows = songs(response.optJSONObject("searchResult3"),"song")
                    val result=response.optJSONObject("searchResult3")
                val artists=result?.optJSONArray("artist")?.objects().orEmpty().map {
                    NasGroup(id(it.getString("id")),it.optString("name").take(150),"歌手",it.optInt("albumCount"),false,true)
                }
                val albums=groups(result,"album",true)
                NasPage(groups=artists+albums,tracks=rows.take(80),more=rows.size>80)
                }
                else -> {
                    val albums = groups(query("getAlbumList2","type" to "newest",
                        "size" to "41","offset" to (page*40).toString()).optJSONObject("albumList2"),"album",true)
                    NasPage(groups=albums.take(40),more=albums.size>40)
                }
            }
        }

    suspend fun thumbnail(group:NasGroup) = withContext(Dispatchers.IO) { image(group.cover,164) }
    suspend fun image(art:String,edge:Int, received: (String?) -> Unit = {}):ByteArray {
        require(edge==164 || edge==560)
        val request = profile.request("getCoverArt",mapOf("id" to id(art.artToken()),"size" to edge.toString()))
        var route: String? = null
        val data = cancellableRead(request, 2 shl 20) { route = it }
        currentCoroutineContext().ensureActive()
        // Some Subsonic servers return a JSON error with HTTP 200 instead of image bytes.
        if (data.first()==123.toByte() && data.size<=8192) {
            val code=JSONObject(data.decodeToString()).optJSONObject("subsonic-response")
                ?.optJSONObject("error")?.optInt("code")
            if(code==70)throw MissingNasArt()
            throw NasError("音乐服务未返回封面")
        }
        val opt=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(data,0,data.size,opt)
        val w=opt.outWidth
        val h=opt.outHeight
        if(w<=0 || h<=0)throw MissingNasArt()
        // Some servers return the embedded original when their thumbnailer
        // cannot resize a large JPEG. Bound the compressed input and pixels,
        // sample at decode time, and cache only the requested size.
        check(opt.outMimeType in setOf("image/jpeg","image/png","image/webp") &&
            maxOf(w,h)<=12288 && w.toLong()*h<=100_000_000L)
        var sample=1
        while(maxOf(w,h)/sample>=2*edge)sample*=2
        val sampled=BitmapFactory.decodeByteArray(data,0,data.size,BitmapFactory.Options().apply {
            inSampleSize=sample
            inPreferredConfig=Bitmap.Config.RGB_565
        }) ?: throw MissingNasArt()
        try {
            currentCoroutineContext().ensureActive()
            received(route)
            if(maxOf(w,h)<=edge)return data
            val longEdge=maxOf(sampled.width,sampled.height)
            val result=Bitmap.createScaledBitmap(sampled,
                (sampled.width*edge/longEdge).coerceAtLeast(1),
                (sampled.height*edge/longEdge).coerceAtLeast(1),true)
            try {
                val sink=ByteArrayOutputStream()
                check(result.compress(Bitmap.CompressFormat.JPEG,90,sink))
                return sink.toByteArray()
            } finally { if(result!==sampled)result.recycle() }
        } finally { sampled.recycle() }
    }
    suspend fun lyrics(t:Track)=lyricVersions(t).firstOrNull()?.second.orEmpty()

    suspend fun lyricVersions(t:Track):List<Pair<String,String>> = withContext(Dispatchers.IO) {
        val row=try {query("getLyricsBySongId","id" to identifier(t))}
            catch(e:NasError) {if(e.hint.contains("账号") || e.hint.contains("权限"))throw e else JSONObject()}
        val variants=row.optJSONObject("lyricsList")?.optJSONArray("structuredLyrics")?.objects().orEmpty()
        val versions=variants.sortedByDescending {it.optBoolean("synced")}.take(12).mapIndexedNotNull {i,v->
            val lines=v.optJSONArray("line")?.objects().orEmpty()
            if(lines.isEmpty())return@mapIndexedNotNull null
            val offset=v.optInt("offset")
            val text=lines.take(1600).joinToString("\n") {line->
                val time=(line.optLong("start")-offset).coerceIn(0,59_999_999)
                val stamp=if(line.has("start") && v.optBoolean("synced"))
                    String.format(Locale.ROOT,"[%02d:%02d.%03d]",time/60000,time/1000%60,time%1000) else ""
                stamp+line.optString("value").take(512).replace('\n',' ')
            }
            val label=listOf(v.optString("lang"),v.optString("displayTitle")).filter {it.isNotBlank() && it!="und"}
                .joinToString(" · ").take(38).ifBlank {"版本 "+(i+1)}
            label to text
        }.distinctBy {it.second}
        if(versions.isNotEmpty())versions else {
            val raw=query("getLyrics","artist" to t.artist,"title" to t.name)
                .optJSONObject("lyrics")?.optString("value").orEmpty().trim()
            if(raw.isBlank())emptyList() else listOf("原词" to raw)
        }
    }
    companion object {
        // A shared pool alone is insufficient if the two TLS factories differ.
        internal val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(8,TimeUnit.SECONDS)
            .callTimeout(21,TimeUnit.SECONDS).build()
        // Retain the catalog's connections, but never time out an entire song at 21s.
        internal val playerHttp = http.newBuilder().callTimeout(0,TimeUnit.SECONDS)
            .readTimeout(35,TimeUnit.SECONDS).connectTimeout(10,TimeUnit.SECONDS).build()
    }
}
