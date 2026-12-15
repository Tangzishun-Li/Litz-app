package site.litzs.pulse.reader

import android.content.Context
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import site.litzs.pulse.data.Part
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest

internal class ExtraOrigin(val site: ReadingSource, val origin: String) :
    IllegalArgumentException("需要你确认书源访问的其他地址")

/** Local runtime consent is deliberately absent from JSON exports and backup manifests.
 * A copied pulseId, a renamed host or an edited rule cannot transfer runtime consent.
 */
internal object RuleAccess {
    private const val FILE = "reading_permissions_v1"
    private fun prefs(c: Context) = c.getSharedPreferences(FILE,0)

    private val code = Regex("(?i)@js:|<js>|java\\.|\\{\\{(?!key\\}\\}|page\\}\\}|baseUrl\\}\\})")
    // URLs may execute expressions. Only extraction fields support declarative
    // inner selectors, and they never pass their resolved text to the JS engine.
    private val staticParameter=Regex("\\{\\{\\s*(?:key|page|baseUrl|(?:@|\\$[.\\[]|//)[^{}]+)\\s*\\}\\}")
    private fun dynamic(site:ReadingSource,key:String):Boolean {
        val value=site.raw.opt(key) ?: return false
        if(!key.startsWith("rule")) return code.containsMatchIn(value.toString())
        fun inspect(text:String)=text.contains("@js:",true) || text.contains("<js>",true) ||
            code.containsMatchIn(if("{{" in text) staticParameter.replace(text,"") else text)
        val fields=site.raw.obj(key)
        return if(fields.length()==0) inspect(value.toString())
        else fields.keys().asSequence().any { inspect(fields.field(it)) }
    }
    private val inputs = listOf("bookSourceUrl", "bookSourceType", "searchUrl", "exploreUrl",
        "ruleBookInfo", "ruleSearch", "ruleExplore", "ruleToc", "ruleContent", "header", "jsLib")
    fun needsScript(site: ReadingSource) = site.mode == "legado" &&
        (site.raw.field("jsLib").isNotBlank() || inputs.any { key -> dynamic(site,key) })

    fun steps(s: ReadingSource): Set<ReadingStep> {
        if (!s.needsScript) return emptySet()
        fun uses(vararg keys:String) = keys.any { dynamic(s,it) }
        if (uses("bookSourceUrl","header")) return ReadingStep.entries.toSet()
        // jsLib contains definitions only. Never load it for a purely static stage.
        return buildSet {
            if (uses("searchUrl","ruleSearch")) add(ReadingStep.SEARCH)
            if (uses("exploreUrl",if(s.raw.obj("ruleExplore").length()==0)"ruleSearch" else "ruleExplore"))
                add(ReadingStep.DISCOVER)
            if (uses("ruleBookInfo")) add(ReadingStep.INFO)
            if (uses("ruleToc")) add(ReadingStep.TOC)
            if (uses("ruleContent")) add(ReadingStep.BODY)
        }
    }
    fun version(site: ReadingSource): String {
        val complete = JSONObject().put("mode",site.mode)
        inputs.forEach { if (site.raw.has(it)) complete.put(it,site.raw.get(it)) }
        val bytes = MessageDigest.getInstance("SHA-256").digest(complete.toString().toByteArray())
        return android.util.Base64.encodeToString(bytes,android.util.Base64.NO_WRAP)
    }

    fun granted(c: Context, site: ReadingSource) =
        site.needsScript && prefs(c).getString("js-"+site.id,null)==site.ruleVersion

    fun ready(c: Context?, site: ReadingSource) = site.structuralProblem.isEmpty() &&
        (!site.needsScript || (c!=null && granted(c,site)))

    fun origin(url: HttpUrl): String = url.newBuilder().encodedPath("/").query(null)
        .fragment(null).username("").password("").build().toString().removeSuffix("/")

    fun address(input: String): String? {
        val u=input.trim().toHttpUrlOrNull() ?: return null
        if (u.username.isNotEmpty() || u.password.isNotEmpty() || u.query!=null ||
            u.fragment!=null || u.encodedPath!="/") return null
        return origin(u)
    }

    fun extras(c: Context, site: ReadingSource): Set<String> {
        val p=prefs(c)
        if (p.getString("web-"+site.id,null)!=site.ruleVersion) return emptySet()
        return p.getStringSet("origins-"+site.id,emptySet()).orEmpty().toSet()
    }

    fun save(c: Context, site: ReadingSource, run: Boolean, extras: Set<String>) {
        require(extras.size<=24 && extras.all { it==address(it) }) { "请填写完整的地址和端口" }
        require(!run || site.needsScript)
        prefs(c).edit().apply {
            if (run) putString("js-"+site.id,site.ruleVersion) else remove("js-"+site.id)
            if (extras.isEmpty()) {
                remove("web-"+site.id)
                remove("origins-"+site.id)
            } else {
                putString("web-"+site.id,site.ruleVersion)
                putStringSet("origins-"+site.id,extras.toSet())
            }
        }.apply()
    }

    fun revoke(c: Context, id: String) {
        prefs(c).edit().remove("js-"+id).remove("web-"+id).remove("origins-"+id).apply()
    }

    fun requireScript(c: Context, site: ReadingSource) {
        require(Part.READER.enabled(c) && site.enabled && granted(c,site)) {
            "请到书源管理，点这条书源的「授权脚本」。规则变更后需再次授权。"
        }
    }

    /** Additional hosts must resolve to public addresses through our actual connection's
     * DNS, not an earlier check. Local OPDS is still usable at its own configured origin. */
    private fun publicIp(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val b=ip.address.map { it.toInt() and 255 }
        return when(b.size) {
            4 -> b[0] in 1..223 && !(b[0]==100 && b[1] in 64..127) &&
                !(b[0]==192 && b[1]==0) && !(b[0]==198 && b[1] in 18..19)
            16 -> b[0] in 0x20..0x3f && !(b[0]==0x20 && b[1]==2)
            else -> false
        }
    }

    val publicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            Dns.SYSTEM.lookup(hostname).filter(::publicIp).ifEmpty {
                throw UnknownHostException("此书源的其他地址必须指向公网")
            }
    }

    fun check(c: Context, site: ReadingSource?, href: String): Boolean {
        val dest=href.toHttpUrlOrNull() ?: error("请检查书源网址")
        require(dest.username.isEmpty() && dest.password.isEmpty()) { "请移除网址里的账号信息" }
        val base=site?.url?.toHttpUrlOrNull()
        if (base!=null && origin(base)==origin(dest)) return false
        if (dest.isHttps && (site?.mode!="legado" || site.search.isBlank() && site.ruleToc.length()==0 && site.ruleContent.length()==0 && site.discover.isBlank() && !site.needsScript ||
            base!=null && base.host==dest.host && dest.port==443)) return true
        require(site!=null && base!=null && site.mode in setOf("legado","opds")) {
            "请在书源设置中确认网址"
        }
        val address=origin(dest)
        if (address !in extras(c,site)) throw ExtraOrigin(site,address)
        return true
    }
}
