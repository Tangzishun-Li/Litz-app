package site.litzs.pulse.reader

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Every website has a different WebView data profile. Never reuse the default profile.
 * We consult that profile for an explicitly approved HTTPS request, not for redirects,
 * imported subscription links, thumbnails fetched by another service, or a new rule revision.
 */
internal object SourceSession {
    private fun prefs(c:Context)=c.getSharedPreferences("book_web_sessions",0)
    private fun key(s:ReadingSource)="books_"+digest(s.id+"\n"+s.ruleVersion+"\n"+s.raw.field("loginUrl"))
    fun sameSite(s:ReadingSource, url:String):Boolean {
        if(s.mode!="legado") return false
        val home=s.url.toHttpUrlOrNull() ?: return false
        val target=url.toHttpUrlOrNull() ?: return false
        return home.isHttps && target.isHttps && home.host==target.host && home.port==target.port &&
            target.username.isEmpty() && target.password.isEmpty() && home.username.isEmpty() && home.password.isEmpty()
    }
    fun startUrl(s:ReadingSource):String {
        val path=s.raw.field("loginUrl")
        if(path.isBlank() || path.contains("{{") || path.contains("@js:",true) ||
            path.contains("<js>",true) || path.trimStart().startsWith("{")) return s.url
        return absolute(s.url,path.substringBefore(",{")).takeIf { sameSite(s,it) } ?: s.url
    }
    fun supported()=runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
    fun connected(c:Context,s:ReadingSource)=prefs(c).getString(s.id,null)==key(s)
    fun attach(view:WebView,s:ReadingSource) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        WebViewCompat.setProfile(view,key(s))
        WebViewCompat.getProfile(view).cookieManager.setAcceptThirdPartyCookies(view,false)
    }
    fun enable(c:Context,s:ReadingSource) {
        require(sameSite(s,s.url))
        prefs(c).edit().putString(s.id,key(s)).apply()
    }
    fun revoke(c:Context,id:String) {
        prefs(c).edit().remove(id).apply()
    }
    /** Only the login screen can create a profile. Forgetting the source invalidates the grant immediately. */
    fun clear(c:Context,s:ReadingSource) {
        revoke(c,s.id)
        if(!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val store=ProfileStore.getInstance()
        val profile=store.getProfile(key(s)) ?: return
        profile.cookieManager.removeAllCookies(null)
        profile.webStorage.deleteAllData()
        runCatching { store.deleteProfile(key(s)) }
    }
    private suspend fun manager(c: Context,s:ReadingSource,url:String): CookieManager? {
        if (!sameSite(s,url) || !connected(c,s)) return null
        return withContext(Dispatchers.Main.immediate) {
            if(!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) || !connected(c,s)) null
            else ProfileStore.getInstance().getProfile(key(s))?.cookieManager
        }
    }
    suspend fun header(c:Context,s:ReadingSource,url:String):String? =
        manager(c,s,url)?.getCookie(url)?.takeIf { it.isNotEmpty() && it.length<=16384 && it.all { ch -> ch.code in 32..126 } }

    suspend fun update(c:Context,s:ReadingSource,url:String,values:List<String>) {
        if(values.isEmpty()) return
        val jar=manager(c,s,url) ?: return
        values.take(32).filter { it.length<=8192 }.forEach { jar.setCookie(url,it) }
    }
}
