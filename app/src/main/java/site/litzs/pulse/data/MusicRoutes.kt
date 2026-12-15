package site.litzs.pulse.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.util.Locale
import kotlin.math.abs
import site.litzs.pulse.reader.digest

internal enum class RoutePreference(val label:String) {
    ORIGINAL("保持原连接"), HOME("只用家庭直连"), RELAY("只用服务器中转"), AUTO("自动切换")
}
internal enum class StreamPolicy(val label:String){ANY("允许移动数据"),WIFI("仅 Wi-Fi 或有线")}
internal val NasRoute.other get()=if(this==NasRoute.HOME)NasRoute.RELAY else NasRoute.HOME
internal fun String.musicKey()=java.text.Normalizer.normalize(trim(),java.text.Normalizer.Form.NFKC)
    .lowercase(Locale.ROOT).replace(Regex("\\s+")," ")
internal fun Track.sameRecording(t:Track,strict:Boolean=true):Boolean {
    val a=originalLabel
    val b=t.originalLabel
    if(a.title.musicKey()!=b.title.musicKey() || a.artist.musicKey()!=b.artist.musicKey())return false
    if(!CreditRules.sameEdition(a.album,b.album) && a.album.isNotBlank() && b.album.isNotBlank())return false
    if(strict && (a.artist.isBlank() || duration<=0 || t.duration<=0))return false
    return duration<=0 || t.duration<=0 || abs(duration.toLong()-t.duration.toLong())<=maxOf(4L,duration/50L)
}
internal class StreamRestricted:java.io.IOException("当前仅限 Wi-Fi 或有线网络")
internal class RecordingConflict:java.io.IOException("中转曲库与原歌曲不一致")

/** The grant refers to an exact pair of independently stored profile identities.
 * Replacing or deleting a profile invalidates the grant without exposing either credential. */
internal object MusicRoutes {
    fun prefs(c:Context)=c.getSharedPreferences("music-controls",0)
    private fun stamp(home:NasProfile?,relay:NasProfile?)=if(home!=null && relay!=null)
        digest(home.identity+"|"+relay.identity) else ""
    fun paired(c:Context):Boolean {
        val saved=prefs(c).getString("same-library",null).orEmpty()
        if(saved.isEmpty())return false
        return saved==stamp(NasAccess.read(c,NasRoute.HOME),NasAccess.read(c,NasRoute.RELAY))
    }
    fun pair(c:Context,on:Boolean) {
        val proof=if(on)stamp(NasAccess.read(c,NasRoute.HOME),NasAccess.read(c,NasRoute.RELAY)) else ""
        require(!on || proof.isNotEmpty()){"请先分别保存直连与中转"}
        prefs(c).edit().putString("same-library",proof).putString("path",RoutePreference.ORIGINAL.name).apply()
        verified.clear()
        NasAccess.notifyRoutes()
    }
    fun preference(c:Context)=RoutePreference.entries.firstOrNull {it.name==prefs(c).getString("path","")}?:RoutePreference.ORIGINAL
    fun change(c:Context,p:RoutePreference) {
        require(p==RoutePreference.ORIGINAL || paired(c)){"请先确认两条连接是同一曲库"}
        prefs(c).edit().putString("path",p.name).apply()
        NasAccess.notifyRoutes()
    }
    fun wifi(c:Context):Boolean {
        val cm=c.getSystemService(ConnectivityManager::class.java)?:return false
        val caps=cm.getNetworkCapabilities(cm.activeNetwork)?:return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
    fun onlyWifi(c:Context)=prefs(c).getBoolean("wifiOnly",false)
    fun ensureNetwork(c:Context) {
        if(onlyWifi(c) && !wifi(c))throw StreamRestricted()
    }
    fun chosen(c:Context,original:NasProfile,prefer:NasRoute?):NasProfile {
        val policy=preference(c)
        if(policy==RoutePreference.ORIGINAL || !paired(c))return original
        val target=when(policy) {
            RoutePreference.AUTO->prefer?:if(PlaybackTransport.home(wifi(c)))NasRoute.HOME else NasRoute.RELAY
            RoutePreference.HOME->NasRoute.HOME
            RoutePreference.RELAY->NasRoute.RELAY
            else->original.mode
        }
        return if(target==original.mode)original else NasAccess.read(c,target)?:throw NasError("请重新连接飞牛")
    }
    val verified=java.util.concurrent.ConcurrentHashMap<String,Long>()
    fun verifiedKey(t:Track,destination:NasProfile)=t.key+"@"+destination.identity
    fun editAllowed(c:Context,profile:NasProfile)=profile.mode==NasRoute.HOME &&
        prefs(c).getString("write",null)==profile.identity
    fun allowEdits(c:Context,profile:NasProfile,on:Boolean) {
        require(profile.mode==NasRoute.HOME)
        prefs(c).edit().putString("write",if(on)profile.identity else "").apply()
    }
}
