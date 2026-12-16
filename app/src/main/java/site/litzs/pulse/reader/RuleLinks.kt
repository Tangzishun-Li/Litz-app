// SPDX-License-Identifier: GPL-3.0-only
// Adapted from HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1
// BookSourceViewModel.kt parseBookSourceImport and saveImportedSources. Litz, 2026-12-14.
// Use raw JSON to retain future fields. Bound nested manifests and preserve local identifiers.
package site.litzs.pulse.reader

import android.content.Context
import android.net.Uri
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.RuleSubType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class RuleAddress(val url: String, val host: String, val hintedType: Int?)
internal object RuleLinks {
    private const val WITHOUT_UA = "#requestWithoutUA"
    private const val LIMIT = 16 shl 20

    fun parse(input: String): RuleAddress {
        var address = input.trim()
        var type: Int? = null
        if (address.startsWith("legado://",true)) {
            val uri = Uri.parse(address)
            require(uri.host.equals("import",true)) { "无法识别阅读导入链接" }
            type = when (uri.lastPathSegment?.lowercase()) {
                "booksource" -> RuleSubType.BOOK_SOURCE
                "rsssource" -> RuleSubType.RSS_SOURCE
                "replacerule" -> RuleSubType.REPLACE_RULE
                "importonline" -> RuleSubType.AUTO
                else -> error("此链接不属于规则订阅")
            }
            address = uri.getQueryParameter("src")?.trim().orEmpty()
        }
        require(address.length in 9..8192 && address.none { it.isISOControl() || it == '\\' }) { "请填写完整的订阅网址" }
        val plain = address.removeSuffix(WITHOUT_UA)
        val url = plain.toHttpUrlOrNull()
        require(url != null && url.username.isEmpty() && url.password.isEmpty() &&
            "@" !in plain.substringAfter("://").substringBefore("/")) { "仅支持不含登录信息的 HTTP 或 HTTPS 网址" }
        return RuleAddress(url.toString() + if (plain == address) "" else WITHOUT_UA, url.host, type)
    }

    private suspend fun download(c: Context, address: String, cap: Int): String {
        val url = address.removeSuffix(WITHOUT_UA)
        val site = ReadingSource(JSONObject().put("bookSourceName","订阅").put("bookSourceUrl",url).apply {
            if (address.endsWith(WITHOUT_UA)) put("header",JSONObject().put("User-Agent","null"))
        })
        return BookNet.document(c,site,url,cap=cap).text
    }

    suspend fun read(c: Context, input: String, type: Int = RuleSubType.BOOK_SOURCE,
                     fetch: suspend (String,Int) -> String = { u,n -> download(c,u,n) }): RuleDocument =
        withContext(Dispatchers.IO) {
            val visited = mutableSetOf<String>()
            val active = mutableSetOf<String>()
            val found = linkedMapOf<String,RuleItem>()
            var budget = LIMIT
            var skipped = 0
            var duplicates = 0
            var totalRows = 0
            var resolved = type
            suspend fun visit(raw: String, depth: Int, parent: String?) {
                ensureActive()
                require(depth <= 4 && budget > 0) { "订阅层级过深或超过 16 MB" }
                val text = raw.trim().removePrefix("\uFEFF").trim()
                if (!text.startsWith("{") && !text.startsWith("[")) {
                    val address = parse(text)
                    if (depth == 0 && address.hintedType != null) resolved = address.hintedType
                    val url = address.url
                    require(parent == null || !parent.startsWith("https:") || url.startsWith("https:")) {
                        "加密订阅中的子地址必须使用 HTTPS"
                    }
                    require(url !in active) { "订阅地址循环引用" }
                    if (!visited.add(url)) return
                    require(visited.size <= 32) { "单个订阅最多包含 32 个文件" }
                    active.add(url)
                    val body = fetch(url,budget).trim().removePrefix("\uFEFF").trim()
                    require(body.startsWith("{") || body.startsWith("[")) { "订阅没有返回阅读 JSON，请检查是否为原始文件链接" }
                    visit(body,depth+1,url)
                    active.remove(url)
                    return
                }
                budget -= text.toByteArray().size
                require(budget >= 0) { "本次读取超过 16 MB" }
                val one = if (text.startsWith("{")) JSONObject(text) else null
                if (one != null && one.has("sourceUrls")) {
                    val urls = one.getJSONArray("sourceUrls")
                    require(urls.length() in 1..32) { "书源清单应包含 1 至 32 个地址" }
                    for (i in 0 until urls.length()) {
                        val child = urls.get(i) as? String ?: error("书源清单中存在无效地址")
                        visit(parse(child).url, depth, parent)
                    }
                    return
                }
                val array = if (one != null) JSONArray().put(one) else JSONArray(text)
                totalRows += array.length()
                require(array.length() <= 10_000 && totalRows <= 32_000) { "一份文件最多解析一万条规则" }
                for (i in 0 until array.length()) {
                    ensureActive()
                    val row = array.optJSONObject(i)
                    val kind = when {
                        row == null -> -1
                        row.has("bookSourceUrl") && row.has("bookSourceName") -> RuleSubType.BOOK_SOURCE
                        row.has("sourceUrl") && row.has("sourceName") -> RuleSubType.RSS_SOURCE
                        row.has("pattern") && row.has("name") -> RuleSubType.REPLACE_RULE
                        else -> -1
                    }
                    if (row == null || kind < 0) { skipped++; continue }
                    if (resolved == RuleSubType.AUTO) resolved = kind
                    if (kind != resolved) { skipped++; continue }
                    if (kind == RuleSubType.BOOK_SOURCE) {
                        row.remove("pulseId")
                        if (depth > 0 || row.field("pulseType") !in listOf("opds", "guten")) row.remove("pulseType")
                    }
                    val item = runCatching { RuleItem.from(row,ruleKey(kind)) }.getOrNull()
                    if (item == null) { skipped++; continue }
                    val old = found[item.id]
                    if (old != null) { skipped++; duplicates++ }
                    if (old == null || item.stamp > old.stamp) found[item.id] = item
                    require(found.size <= 10_000) { "订阅中的规则过多" }
                }
            }
            visit(input,0,null)
            require(found.isNotEmpty()) { "未找到对应类型的有效规则，可尝试自动识别" }
            RuleDocument(resolved,found.values.toList(),skipped,duplicates)
        }
}

internal val ruleTypes = listOf("书源","订阅源","替换规则","自动识别")
internal fun ruleKey(kind: Int) = when(kind) {
    RuleSubType.BOOK_SOURCE -> "books"
    RuleSubType.RSS_SOURCE -> "rss"
    RuleSubType.REPLACE_RULE -> "replace"
    else -> error("未知规则类型")
}
internal class RuleDocument(
    val type: Int, val items: List<RuleItem>, val skipped: Int = 0, val duplicates: Int = 0,
) {
    val rawCount get() = items.size + skipped
    val excluded get() = skipped - duplicates
    fun fraction(selected: Int) = if (items.isEmpty()) 0f else
        (selected.toFloat() / items.size).coerceIn(0f, 1f)
}
internal class RuleItem private constructor(
    val kind: String, val id: String, val name: String, val group: String, val raw: JSONObject,
    val site: ReadingSource? = null
) {
    val stamp = raw.optLong("lastUpdateTime",0)
    val enabled get() = raw.optBoolean(if(kind=="replace") "isEnabled" else "enabled",true)
    val problem by lazy {
        when (kind) {
            "books" -> site?.problem.orEmpty()
            "replace" -> ReadingCleanup.problem(raw)
            else -> if (raw.field("ruleArticles").contains("@js:",true) || raw.field("ruleArticles").contains("<js>",true))
                "可保存规则，阅读时不执行脚本" else ""
        }
    }
    companion object {
        fun from(obj: JSONObject,kind: String,known: ReadingSource? = null): RuleItem {
            val site = if (kind=="books") known ?: ReadingSource(obj) else null
            val name = (site?.name ?: obj.field(if(kind=="rss") "sourceName" else "name")).take(100)
            val group = (site?.group ?: obj.field(if(kind=="rss") "sourceGroup" else "group")).take(128)
            require(name.isNotBlank())
            val id = when(kind) {
                "books" -> requireNotNull(site).also { require(it.url.isNotBlank()) }.id
                "rss" -> digest("rss" + obj.field("sourceUrl").also { require(it.isNotEmpty()) })
                "replace" -> digest("replace"+name+"\n"+obj.field("pattern").also { require(it.isNotEmpty()) })
                else -> error("此类型不能导入")
            }
            return RuleItem(kind,id,name,group,obj,site)
        }
    }
}

internal enum class RuleStatus(val label: String) { NEW("新增"), UPDATE("更新"), EXISTING("已存在"), EDITED("本地已改") }
internal data class KeepOptions(
    val keepName: Boolean = true,
    val keepGroup: Boolean = true,
    val keepEnabled: Boolean = true,
    val group: String = "",
    val append: Boolean = true,
)

internal class RuleChoice(val item: RuleItem, val old: RuleItem?, val status: RuleStatus) {
    val selected get() = status == RuleStatus.NEW || status == RuleStatus.UPDATE

    fun merged(option: KeepOptions): JSONObject {
        val result = JSONObject(item.raw.toString())
        val book = item.kind=="books"
        val name = if(book) "bookSourceName" else if(item.kind=="rss") "sourceName" else "name"
        val group = if(book) "bookSourceGroup" else if(item.kind=="rss") "sourceGroup" else "group"
        old?.let { previous ->
            fun retain(key: String) {
                if (previous.raw.has(key)) result.put(key,previous.raw.get(key)) else result.remove(key)
            }
            if (option.keepName) retain(name)
            if (option.keepGroup) retain(group)
            if (option.keepEnabled) {
                retain(if(item.kind=="replace") "isEnabled" else "enabled")
                if (book) retain("enabledExplore")
            }
            retain("customOrder")
            if (book && (previous.raw.has("pulseId") || previous.id != item.id))
                result.put("pulseId",previous.id)
        }
        if (book && option.group.isNotBlank()) {
            val specified=sourceGroupNames(option.group)
            require(specified.isNotEmpty()) { "请填写要加入的分组" }
            val groups=if(option.append)
                sourceGroupNames(result.field(group))+sourceGroupNames(item.raw.field(group))+specified
            else specified
            result.put(group,groups.checkedSourceGroups())
        } else if (option.group.isNotBlank()) {
            val set = linkedSetOf<String>()
            if (option.append) set.addAll(result.field(group).split(Regex("[,，;；\\n]")))
            set.addAll(option.group.split(Regex("[,，;；\\n]")))
            result.put(group,set.map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString(","))
        }
        return result
    }
}
