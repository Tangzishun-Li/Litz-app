package site.litzs.pulse.data

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.digest

internal data class WordsVersion(val label: String, val raw: String, val lines: List<LyricLine>)
internal data class WordsPage(val versions: List<WordsVersion> = emptyList(), val failed: Boolean = false,
    val custom: Boolean = false, val instrumental: Boolean = false)

internal object SongLyrics {
    private val gates = Array(8) { Mutex() }
    private data class Snapshot(val tag: String, val page: WordsPage)
    @Volatile private var recent: Snapshot? = null
    val revision = MutableStateFlow(0L)
    val embedded = MutableStateFlow<Pair<String,String>?>(null)
    fun invalidate() { recent = null; revision.update { it+1 } }
    fun prefs(c: Context) = c.getSharedPreferences("lyric-offsets",0)
    fun preferred(c:Context,t:Track,variants:List<WordsVersion>):Int {
        val pref=prefs(c)
        val saved=pref.getString("version-name:"+t.key,null)
        if(saved!=null)return variants.indexOfFirst {it.label==saved}.coerceAtLeast(0)
        return pref.getInt("version:"+t.key,0).takeIf {it in variants.indices} ?: 0
    }
    fun select(c:Context,t:Track,version:WordsVersion) {
        prefs(c).edit().putString("version-name:"+t.key,version.label).remove("version:"+t.key)
            .remove("sub:"+t.key).apply()
    }
    fun secondary(c:Context,t:Track,variants:List<WordsVersion>):Int {
        val value=prefs(c).getString("sub:"+t.key,null) ?: return -1
        return value.toIntOrNull()?.takeIf {it in -4..-1} ?: variants.indexOfFirst {it.label==value}
    }
    fun instrumental(c: Context, t: Track, on: Boolean) {
        prefs(c).edit().putBoolean("no-words:"+t.key,on).apply()
        invalidate()
    }
    fun references(list: List<Pair<String,String>>) =
        JSONArray().apply { list.forEach { (label,uri) -> put(JSONArray().put(label).put(uri)) } }.toString()

    private fun readText(c: Context, uri: Uri): String {
        require(uri.scheme=="content")
        val bytes = requireNotNull(c.contentResolver.openInputStream(uri)).use { input ->
            val buffer=ByteArray(LyricTimeline.LIMIT+1)
            var count=0
            while (count<buffer.size) {
                val n=input.read(buffer,count,buffer.size-count)
                if (n<=0) break
                count+=n
            }
            require(count in 1..LyricTimeline.LIMIT)
            buffer.copyOf(count)
        }
        val utf=bytes.decodeToString().removePrefix("\uFEFF")
        return when {
            utf.startsWith("\uFFFD\uFFFD") && bytes.size>=2 && bytes[0].toInt() in -2..-1 -> bytes.toString(Charsets.UTF_16)
            '\uFFFD' in utf -> bytes.toString(charset("GB18030"))
            else -> utf
        }.trim()
    }
    suspend fun sidecars(c: Context, t: Track): List<Pair<String,String>> = withContext(Dispatchers.IO) {
        val raw=ListeningLibrary.lyric(c,t.key) ?: return@withContext emptyList()
        val files=if (raw.startsWith("[")) {
            val arr=JSONArray(raw)
            List(arr.length().coerceAtMost(10)) { index ->
                val pair=arr.getJSONArray(index)
                pair.getString(0) to pair.getString(1)
            }
        } else listOf("本机 LRC" to raw)
        files.mapNotNull { (name, uri) ->
            ensureActive()
            runCatching { name to readText(c,Uri.parse(uri)) }.getOrNull()
        }
    }

    internal fun personal(c: Context,t: Track) = File(c.noBackupFilesDir,"music-words/"+digest(t.key))
    private val writes=Mutex()
    internal suspend fun <T> writing(action:suspend ()->T):T = writes.withLock { action() }
    internal fun validate(value:String) {
        require(value.isNotBlank() && '\u0000' !in value && value.toByteArray().size<=LyricTimeline.LIMIT)
        if (value.startsWith("<") || value.startsWith("[") && Regex("""^\[\d+,""").containsMatchIn(value))
            require(LyricTimeline.parse(value).isNotEmpty())
    }
    suspend fun replace(c: Context, t: Track, uri: Uri?) = withContext(Dispatchers.IO) { writing {
        val target=personal(c,t)
        if (uri==null) { check(!target.exists() || target.delete()) }
        else {
            val value=readText(c,uri)
            validate(value)
            target.parentFile?.mkdirs()
            BookFiles.atomic(target,value.toByteArray())
            prefs(c).edit().remove("no-words:"+t.key).apply()
        }
        prefs(c).edit().remove("version:"+t.key).remove("version-name:"+t.key).remove("sub:"+t.key).apply()
        invalidate()
    } }

    suspend fun page(c:Context,t:Track,p:Pairing?=null,force:Boolean=false,allowNetwork:Boolean=true): WordsPage = withContext(Dispatchers.IO) {
        if (!Part.MUSIC.enabled(c)) return@withContext WordsPage()
        if (prefs(c).getBoolean("no-words:"+t.key,false)) return@withContext WordsPage(instrumental=true)
        val inside=embedded.value?.takeIf { it.first==t.key }?.second
        val rev=revision.value
        val binding = ServiceProfile.bindingRevision.value
        val nas = NasAccess.changes.value
        fun current() = binding == ServiceProfile.bindingRevision.value &&
            nas == NasAccess.changes.value && rev == revision.value && Part.MUSIC.enabled(c)
        val tag=t.key+"|"+rev+"|"+inside?.hashCode()+"|"+MusicRoutes.onlyWifi(c)+"|"+nas+"|"+PhoneIdentity.EDGE+"|"+binding
        gates[t.key.hashCode() and 7].withLock {
            if (!current()) return@withLock WordsPage()
            if (!force) recent?.takeIf { it.tag==tag }?.let { return@withLock it.page }
            val variants=mutableListOf<Pair<String,String>>()
            val manual=personal(c,t)
            var failed=false
            if(manual.isFile) runCatching { variants+="我的歌词" to manual.readText() }.onFailure { failed=true }
            if(!inside.isNullOrBlank()) variants+="内嵌" to inside
            if (t.phoneAudio) variants+=sidecars(c,t)
            if (allowNetwork && variants.isEmpty() && (t.document.isEmpty() || t.onNas)) {
                try {
                    MusicRoutes.ensureNetwork(c)
                    if (t.onNas) {
                        val connected=NasAccess.resolve(c,t,LitzPlayer.route.value.takeIf { LitzPlayer.state.value.track?.key==t.key })
                        connected.verifyRecording(t)
                        variants+=connected.lyricVersions(t)
                    } else {
                        val pairing=p ?: SettingsRepository(c).current().pairing
                        if (pairing!=null) {
                            val body=Station.call(pairing,"/music/lyric/"+t.key)
                            listOf("原词" to "lyric","译词" to "translation","音译" to "romanization").forEach { (label,key) ->
                                body.optString(key).trim().takeIf { it.isNotBlank() }?.let {variants+=label to it}
                            }
                        }
                    }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { failed=true }
            }
            ensureActive()
            val rows=variants.distinctBy { it.second }.mapNotNull { (label,raw) ->
                ensureActive()
                if (raw.isBlank() || raw.length>LyricTimeline.LIMIT) return@mapNotNull null
                val lines=LyricTimeline.parse(raw)
                if (lines.isEmpty() && raw.trimStart().startsWith("<") && raw.contains("<tt")) {
                    failed=true
                    null
                } else WordsVersion(label,raw,lines)
            }
            val result=WordsPage(rows,failed && rows.isEmpty(),manual.isFile)
            if (!current()) return@withLock WordsPage()
            if (allowNetwork || rows.isNotEmpty()) recent=Snapshot(tag,result)
            result
        }
    }
}
