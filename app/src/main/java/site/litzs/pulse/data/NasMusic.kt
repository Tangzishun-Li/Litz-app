package site.litzs.pulse.data

import android.content.Context
import android.graphics.BitmapFactory
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import site.litzs.pulse.reader.digest
import site.litzs.pulse.reader.objects

internal enum class NasRoute(val label: String) { HOME("家庭直连"), RELAY("服务器中转") }
internal class NasError(val hint: String): IOException(hint)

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

    fun token() = if (useKey) "API 密钥" else "音乐账号"
    internal fun external() = JSONObject().put("address",url.toString()).put("mode",mode.name).put("account",account)
        .put("credential",secret).put("gate",gate).put("lan",allowLan).put("identity",identity).toString()

    fun request(name: String, fields: Map<String,String> = emptyMap()): Request {
        require(name in setOf("ping","getAlbumList2","getAlbum","search3","getPlaylists","getPlaylist",
            "getStarred2","getCoverArt","getLyricsBySongId","getLyrics","stream"))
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
    private fun state(c: Context) = c.getSharedPreferences("nas-playback",0)
    fun route(c: Context) = if (state(c).getBoolean("relay",false)) NasRoute.RELAY else NasRoute.HOME
    private fun vault(c: Context, route: NasRoute) = LocalSecret(c,"playback-"+route.name.lowercase())
    fun read(c: Context, route: NasRoute = NasAccess.route(c)): NasProfile? = vault(c,route).load()?.let(NasProfile::decode)
    fun select(c: Context, p: NasProfile) {
        vault(c,p.mode).save(p.external())
        state(c).edit().putBoolean("relay",p.mode==NasRoute.RELAY).apply()
    }
    fun forget(c: Context, route: NasRoute) = vault(c,route).save(null)
    fun resolve(c: Context, t: Track): NasMusic {
        check(Part.MUSIC.enabled(c))
        val p = NasRoute.entries.firstNotNullOfOrNull { mode ->
            read(c,mode)?.takeIf { profile -> t.document.startsWith("litz-nas:"+profile.identity+":") }
        } ?: throw NasError("请重新选择飞牛连接")
        return NasMusic(p)
    }
}

internal val Track.onNas get() = document.startsWith("litz-nas:")
internal data class NasGroup(val id:String,val title:String,val by:String,val count:Int,val album:Boolean)
internal data class NasPage(val groups:List<NasGroup> = emptyList(), val tracks:List<Track> = emptyList(),
    val more:Boolean = false, val total:Int = tracks.size)
internal enum class NasList(val title: String) {
    RECENT("最近入库"), PLAYLISTS("歌单"), FAVORITES("喜欢"), SEARCH("找歌")
}

internal class NasMusic(val profile: NasProfile, private val client: OkHttpClient = http) {
    private fun id(s: String) = s.also { require(it.isNotBlank() && it.length<=240 && it.none(Char::isISOControl)) }
    private fun song(row: JSONObject): Track {
        val uuid = id(row.getString("id"))
        val item = "litz-nas:"+profile.identity+":"+uuid
        return Track("nas-"+digest(item),row.optString("title").ifBlank { "无标题" }.take(200),
            row.optString("artist").take(160),row.optString("album").take(160),"飞牛",
            row.optInt("duration").coerceAtLeast(0),"song","","",row.optLong("size"),
            "",item,row.optString("coverArt").take(240))
    }
    private fun identifier(t: Track): String {
        val prefix = "litz-nas:"+profile.identity+":"
        require(t.document.startsWith(prefix) && t.key=="nas-"+digest(t.document))
        return id(t.document.removePrefix(prefix))
    }
    fun stream(t: Track) = profile.request("stream",mapOf("id" to identifier(t),"format" to "raw"))
    private suspend fun bytes(req: Request, cap: Int = 6 shl 20): ByteArray = withContext(Dispatchers.IO) {
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw NasError(when (res.code) {
                401,403 -> "访问被拒绝，请检查音乐账号或中转访问码"
                404 -> "找不到播放接口，请填写 Navidrome 根地址并检查中转访问码"
                502,503,504 -> "中转尚未连到飞牛，请检查家庭侧服务"
                else -> "音乐服务暂不可用，请核对连接"
            })
            val raw = res.peekBody(cap+1L).bytes()
            if (raw.size !in 1..cap) throw NasError("结果过大或为空，试试更具体的关键词")
            raw
        }
    }
    private suspend fun query(name: String, vararg args: Pair<String,String>): JSONObject =
        withContext(Dispatchers.IO) {
            val data = bytes(profile.request(name,args.toMap()))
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
    suspend fun browse(kind: NasList, page: Int, text: String = "", group: NasGroup? = null): NasPage =
        withContext(Dispatchers.IO) {
            require(page in 0..999)
            fun groups(obj: JSONObject?, key: String, album: Boolean) = obj?.optJSONArray(key)?.objects()
                .orEmpty().map { row ->
                    NasGroup(id(row.getString("id")),row.optString("name").take(200),
                        row.optString(if (album) "artist" else "owner").take(150),row.optInt("songCount"),album)
                }
            fun songs(obj: JSONObject?, key: String) = obj?.optJSONArray(key)?.objects().orEmpty()
                .filter { !it.optBoolean("isDir") && !it.optBoolean("isVideo") }.map { song(it) }
            fun tracks(list: List<Track>): NasPage {
                // Navidrome returns the full playlist. Keep its order and duplicate occurrences.
            // The player limits the active media-source window independently from the LazyColumn.
            return NasPage(tracks=list,total=list.size)
            }
            when {
                group != null -> {
                    val record = if(group.album) query("getAlbum","id" to id(group.id)).optJSONObject("album")
                        else query("getPlaylist","id" to id(group.id)).optJSONObject("playlist")
                    tracks(songs(record,if(group.album)"song" else "entry"))
                }
                kind==NasList.PLAYLISTS -> NasPage(groups=groups(query("getPlaylists")
                    .optJSONObject("playlists"),"playlist",false))
                kind==NasList.FAVORITES -> tracks(songs(query("getStarred2").optJSONObject("starred2"),"song"))
                kind==NasList.SEARCH -> {
                    require(text.isNotBlank())
                    val response = query("search3","query" to text.trim(),"songCount" to "81",
                        "songOffset" to (page*80).toString(),"albumCount" to "0","artistCount" to "0")
                    val rows = songs(response.optJSONObject("searchResult3"),"song")
                    NasPage(tracks=rows.take(80),more=rows.size>80)
                }
                else -> {
                    val albums = groups(query("getAlbumList2","type" to "newest",
                        "size" to "41","offset" to (page*40).toString()).optJSONObject("albumList2"),"album",true)
                    NasPage(groups=albums.take(40),more=albums.size>40)
                }
            }
        }

    suspend fun cover(t: Track) = withContext(Dispatchers.IO) {
        identifier(t)
        val data = bytes(profile.request("getCoverArt",mapOf("id" to id(t.nasCover),"size" to "560")),2 shl 20)
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(data,0,data.size,opt)
        check(opt.outWidth in 1..1536 && opt.outHeight in 1..1536)
        BitmapFactory.decodeByteArray(data,0,data.size)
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
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(8,TimeUnit.SECONDS)
            .callTimeout(21,TimeUnit.SECONDS).build()
    }
}
