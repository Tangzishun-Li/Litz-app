// SPDX-License-Identifier: GPL-3.0-only
// HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1,
// AnalyzeByJSonPath.kt. Litz 2026-12-15: retain the JsonPath reader for compound
// expressions, adapt the provider to Android and enforce bounded read-only lookups.
package site.litzs.pulse.reader

import com.jayway.jsonpath.Configuration
import com.jayway.jsonpath.JsonPath
import com.jayway.jsonpath.JsonPathException
import com.jayway.jsonpath.PathNotFoundException
import com.jayway.jsonpath.spi.json.JsonOrgJsonProvider
import com.jayway.jsonpath.spi.mapper.JsonOrgMappingProvider
import org.json.JSONArray
import org.json.JSONObject

internal object JsonSelectors {
    private const val MAX=30000
    private val config by lazy {
        Configuration.builder().jsonProvider(object:JsonOrgJsonProvider() {
            // Android's JSONObject exposes keys() instead of the JVM keySet().
            override fun getPropertyKeys(obj:Any):MutableCollection<String> =
                (obj as? JSONObject)?.keys()?.asSequence()?.toMutableList() ?: mutableListOf()
        }).mappingProvider(JsonOrgMappingProvider()).build()
    }
    private val plainIndex=Regex("\\[(?:-?\\d+|\\*)\\]")
    private val prefix=Regex("(?i)^@?json:")
    private val call=Regex("[\\w\\]]\\s*\\(")
    private val branch=Regex("\\.\\.|\\[\\?|\\*")

    fun path(rule:String)=rule.replace(prefix,"")

    // The hot path $.field and $.items[*] deliberately stays allocation-light.
    // Also retain Legado sources that omit [*] while iterating an array of objects.
    fun compound(root:Any,query:String):List<Any>? {
        if(root !is JSONObject && root !is JSONArray) return null
        if(".." !in query && ".*" !in query && '(' !in query &&
            ('[' !in query || '[' !in plainIndex.replace(query,""))) return null
        val expr=if(query.startsWith('$'))query else if(query.startsWith('[')) "$"+query else "$."+query
        // Keep native-regex predicates, arbitrary functions and multiply
        // recursive scans out of the unprivileged query language.
        require(expr.length<=2048 && expr.count { it=='.' || it=='[' }<=64 &&
            "=~" !in expr && '/' !in expr && !call.containsMatchIn(expr) &&
            expr.indexOf("..")==expr.lastIndexOf("..") && branch.findAll(expr).count()<=8 &&
            expr.count { it==',' }<=32 && expr.count { it=='(' }<=8) {
            "JSON 路径过于复杂，请简化筛选或将正则移到字段替换"
        }
        val result=try {
            JsonPath.using(config).parse(root).limit(MAX+1).read<Any?>(expr)
        } catch (_:PathNotFoundException) {
            return emptyList()
        } catch (_:JsonPathException) {
            error("无法解析 JSON 路径，请检查字段、筛选条件及下标")
        }
        val entries=when(result) {
            null,JSONObject.NULL -> emptyList()
            is JSONArray -> {
                require(result.length()<=MAX) { "书源返回的条目过多" }
                List(result.length()) { result.opt(it) }
            }
            is List<*> -> result
            else -> listOf(result)
        }
        require(entries.size<=MAX) { "书源返回的条目过多" }
        return entries.filterNotNull().filterNot { it==JSONObject.NULL }
    }
}
