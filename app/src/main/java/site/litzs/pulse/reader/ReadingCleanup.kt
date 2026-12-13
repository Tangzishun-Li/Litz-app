package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import org.json.JSONObject
import site.litzs.pulse.data.Volume

/** Processing only touches a chapter in memory, never the original or the downloaded file. */
internal object ReadingCleanup {
    private class Entry(val raw: JSONObject) {
        val regex = raw.optBoolean("isRegex",true)
        val expression = raw.getString("pattern")
        val replacement = if (raw.isNull("replacement")) "" else raw.optString("replacement")
        val include = scope("scope")
        val exclude = scope("excludeScope")
        private fun scope(key: String) = raw.field(key).split(Regex("[,，;；\\n]"))
            .map { it.trim() }.filter { it.isNotBlank() }.toSet()
        val pattern: Pattern
        init {
            require(expression.length in 1..1024 && replacement.length <= 2048)
            require(!regex || !expression.endsWith('|') || expression.endsWith("\\|"))
            pattern = Pattern.compile(if (regex) expression else Pattern.quote(expression))
        }
        fun applies(title: String, author: String, heading: Boolean): Boolean {
            if (!raw.optBoolean(if (heading) "scopeTitle" else "scopeContent",!heading)) return false
            val ids = listOf(title,author,"$title@$author").filter { it.isNotEmpty() }
            return (include.isEmpty() || ids.any { it in include }) && ids.none { it in exclude }
        }
        fun transform(value: String): String {
            val matches = pattern.matcher(value)
            val result=StringBuffer()
            val sub = if (regex) replacement else replacement.replace("\\","\\\\").replace("$","\\$")
            var n=0
            while (matches.find()) {
                if (n++ >= 100_000 || matches.start()==matches.end()) return value
                matches.appendReplacement(result,sub)
                if (result.length>2_000_000) return value
            }
            if (n==0) return value
            matches.appendTail(result)
            return if (result.length<=2_000_000) result.toString() else value
        }
    }

    fun problem(raw: JSONObject) = runCatching { Entry(raw); "" }
        .getOrDefault("表达式超长或不兼容，保留原规则但不会执行")

    private var cached = -1L
    private var entries = emptyList<Entry>()
    @Synchronized private fun compiled(c: Context): List<Entry> {
        val rev=RuleStore.revision.value
        if (cached != rev) {
            val items = runCatching { RuleImport.local(RuleStore(c).snapshot(),"replace") }.getOrNull()
                ?: return emptyList()
            entries = items.filter { it.enabled }.sortedBy { it.raw.optInt("order",Int.MIN_VALUE) }
                .mapNotNull { runCatching { Entry(it.raw) }.getOrNull() }
            cached=rev
        }
        return entries
    }

    fun apply(c: Context, book: Volume, text: String, heading: Boolean): String {
        var output = text
        for (rule in compiled(c)) if (rule.applies(book.title,book.author,heading)) {
            output = runCatching { rule.transform(output) }.getOrDefault(output)
        }
        return output
    }
}
