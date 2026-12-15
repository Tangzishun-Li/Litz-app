// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 c42f954830ab2c36ca411dc75d88ccf590ab8ce1, AnalyzeUrl.kt
// and AnalyzeByRegex.kt. Adapted by Litz on 2026-12-15 for bounded, isolated requests.
package site.litzs.pulse.reader

import com.google.re2j.Pattern
import org.json.JSONObject

internal data class RuleRequest(val url:String,val body:String?,val headers:Map<String,String>,val charset:String?)

internal object RuleRequests {
    private val allowed=setOf("user-agent","accept","accept-language","cache-control","content-type",
        "referer","origin","x-requested-with","pragma","dnt","upgrade-insecure-requests")
    private val options=Regex(",\\s*\\{(?=\\s*['\"]?(?:method|headers?|body|charset|webView|type|retry|bodyJs|webJs|js|dnsIp|serverID))",RegexOption.IGNORE_CASE)

    fun safeHeaders(input:JSONObject, expand:(String)->String={it}):Map<String,String> = buildMap {
        for(key in input.keys()) {
            val low=key.lowercase()
            if (low !in allowed) continue
            val value=expand(input.field(key))
            if(value.length in 1..2048 && value.all { it.code in 32..126 }) put(low,value)
        }
    }

    fun prepare(site:ReadingSource,template:String,key:String,page:Int):RuleRequest {
        val split=options.find(template)
        val request=if(split!=null) JSONObject(template.substring(split.range.last)) else JSONObject()
        require(!request.optBoolean("webView") && request.field("webJs").isBlank()) { "搜索需要网页运行环境，请在书源管理中查看规则" }
        require(listOf("bodyJs","js","dnsIp","serverID").none { request.field(it).isNotEmpty() }) {
            "搜索包含暂不支持的动态请求选项"
        }
        val encoding=request.field("charset").uppercase().takeIf { it.isNotBlank() }
        val charset=encoding ?: "UTF-8"
        require(charset in setOf("UTF-8","UTF8","GBK","GB18030","GB2312","BIG5")) { "搜索编码暂不支持" }
        fun expand(s:String)=WebRules.expand(s,key,page,charset,site.url)
        val link=expand(if (split==null) template else template.take(split.range.first))
        val method=request.field("method").uppercase().ifBlank {"GET"}
        require(method=="GET" || method=="POST") { "搜索请求仅支持 GET 和 POST" }
        val data=if(method=="POST") {
            val raw=request.field("body")
            if(raw.startsWith("{") || raw.startsWith("[")) {
                val safe=JSONObject.quote(key).drop(1).dropLast(1)
                // Only substitute *values* inside the already parsed JSON.
                raw.replace("{{page}}",page.toString()).replace("{{baseUrl}}",site.url.trimEnd('/'))
                    .replace("{{key}}",safe)
            } else expand(raw)
        } else null
        require(!link.contains("{{") && data?.contains("{{")!=true) { "此搜索模板需要动态规则" }
        val headers=safeHeaders(request.obj("header"),::expand)+safeHeaders(request.obj("headers"),::expand)
        return RuleRequest(absolute(site.url,link),data,headers,encoding)
    }
}

internal data class CaptureRow(val groups:List<String>)

internal object CaptureRules {
    private val capture=Regex("\\$(\\d{1,2})")
    fun expand(row:CaptureRow,pattern:String) = capture.replace(pattern) {
        row.groups.getOrNull(it.groupValues[1].toInt()).orEmpty()
    }
    // Legado's ':' list form chains regexes with &&, then resolves $0, $1... inside a row.
    fun rows(text:String,rule:String):List<CaptureRow> {
        val patterns=rule.removePrefix(":").split("&&").filter { it.isNotBlank() }
        require(patterns.size in 1..12 && text.length<=6 shl 20) { "列表正则过长" }
        var content=text
        for((i,p) in patterns.withIndex()) {
            val m=Pattern.compile(p).matcher(content)
            if(i==patterns.lastIndex) {
                val books=ArrayList<CaptureRow>()
                var size=0L
                while(m.find()) {
                    require(books.size<30000 && m.groupCount()<=99) { "正则匹配过多" }
                    val info=ArrayList<String>()
                    for(group in 0..m.groupCount()) {
                        val value=m.group(group).orEmpty()
                        size+=value.length
                        require(size<=16L shl 20) { "分组内容过多" }
                        info.add(value)
                    }
                    books.add(CaptureRow(info))
                }
                return books
            }
            val result=StringBuilder()
            while(m.find()) result.append(m.group())
            content=result.toString()
        }
        return emptyList()
    }
}
