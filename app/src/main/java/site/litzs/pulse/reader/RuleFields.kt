// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3, c42f954830ab2c36ca411dc75d88ccf590ab8ce1, AnalyzeRule.kt
// and AnalyzeByJSonPath.kt. Litz, 2026-12-15. Adapted putRule, splitPutRule,
// parameter expansion and inner selectors to one response and isolated rows.
package site.litzs.pulse.reader

import org.json.JSONObject
import org.jsoup.nodes.Element

/**
 * Only selectors in the saved source are executable. The expanded text is a final
 * value, even if it happens to look like a rule, a new selector or a JS block.
 * A row may read the page's declarations but cannot write to another row.
 */
internal class RuleFields(
    private val root:Any,
    private val url:String,
    private val js:RuleScript?,
    private val keyword:String="",
    private val pageNumber:Int=1,
    private val inherited:Map<String,String> = emptyMap()
) {
    private var locals:MutableMap<String,String>? = null
    private var depth=0
    private var substitutions=0

    fun row(item:Any) = RuleFields(item,url,js,keyword,pageNumber,
        locals?.let { if(inherited.isEmpty()) it else inherited + it } ?: inherited)

    fun read(rule:String,html:Boolean=false):List<String> {
        if(rule.isBlank()) return emptyList()
        require(depth<5) { "书源变量嵌套过深" }
        depth++
        try {
            return WebRules.values(root,declare(rule),html,js,this)
        } finally { depth-- }
    }

    fun first(rule:String)=read(rule).firstOrNull().orEmpty()

    // Split before processing alternatives. Skip any script body, even if it
    // has a string literal that looks like a declaration.
    fun declare(rule:String):String {
        if(!rule.contains("@put:",true)) return rule
        require(rule.length<=12000) { "变量规则过长" }
        val result=StringBuilder()
        var start=0
        while(start<rule.length){
            val found=declaration.find(rule,start) ?: break
            if(!found.value.startsWith("@put:",true)) break
            result.append(rule,start,found.range.first)
            val open=found.range.last
            var end=open+1
            var quote=' '
            var escape=false
            while(end<rule.length) {
                val ch=rule[end++]
                if(escape) {escape=false; continue}
                when {
                    ch=='\\' -> escape=true
                    quote!=' ' -> if(ch==quote) quote=' '
                    ch=='"' || ch=='\'' -> quote=ch
                    ch=='}' -> break
                    ch=='{' -> error("变量声明只接受字段名称和取值规则")
                }
            }
            val body=JSONObject(rule.substring(open,end))
            val map=locals ?: linkedMapOf<String,String>().also { locals=it }
            for(name in body.keys()) {
                require(name.length in 1..96 && (map.size<32 || name in map) && body.opt(name) is String) {
                    "每行最多声明 32 个文字变量"
                }
                val value=first(body.getString(name))
                require(value.length<=16384) { "书源变量值过长" }
                map[name]=value
            }
            start=end
        }
        return result.append(rule,start,rule.length).toString().trim()
    }

    /** Null means a normal selector. No generated string is interpreted again. */
    fun expand(rule:String):String? {
        if('{' !in rule || !parameter.containsMatchIn(rule)) return null
        val out=StringBuilder()
        var cursor=0
        for(match in parameter.findAll(rule)){
            require(++substitutions<=128) { "本条结果的变量过多" }
            out.append(rule,cursor,match.range.first)
            val (name,expression,inner)=match.destructured
            val op=expression.trim()
            val value=when {
                name.isNotEmpty() -> locals?.get(name) ?: inherited[name].orEmpty()
                inner.isNotEmpty() -> first(inner)
                op=="baseUrl" -> url
                op=="page" -> pageNumber.toString()
                op=="key" -> keyword
                op.startsWith('@') || op.startsWith("$.") || op.startsWith("$[") || op.startsWith("//") -> first(op)
                else -> {
                    val engine=requireNotNull(js) { "此表达式需要单独授权隔离脚本" }
                    engine.run(op,(root as? Element)?.outerHtml() ?: root)?.toString().orEmpty()
                }
            }
            require(out.length+value.length<=1 shl 20) { "字段内容过长" }
            out.append(value)
            cursor=match.range.last+1
        }
        return out.append(rule,cursor,rule.length).toString()
    }

    companion object {
        private val declaration=Regex("(?i)@put:\\s*\\{|@js:|<js>")
        private val parameter=Regex("(?i)@get:\\{([^{}]{1,96})\\}|\\{\\{([^{}]+)\\}\\}|\\{(\\$[.\\[][^{}]+)\\}")
    }
}
