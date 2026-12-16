package site.litzs.pulse.interests

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal const val MAX_ROWS = 10_000
internal const val MAX_INPUT = 8 * 1024 * 1024

internal class InterestProblem(val display: String) : Exception(display)

internal fun InputStream.readLimited(limit: Int = MAX_INPUT): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count == -1) return result.toByteArray()
        if (count == 0 || result.size() + count > limit) throw InterestProblem("内容过大，请拆成较小的清单。")
        result.write(buffer, 0, count)
    }
}

internal fun JSONObject.field(vararg keys: String): String =
    keys.firstNotNullOfOrNull { key ->
        if (isNull(key)) null else when (val value = opt(key)) {
            is Number, is String -> value.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
            else -> null
        }
    }.orEmpty()

internal fun JSONArray?.texts(max: Int = 30): List<String> =
    if (this == null) emptyList() else (0 until minOf(length(), max)).mapNotNull {
        (opt(it) as? String)?.trim()?.take(80)?.takeIf(String::isNotBlank)
    }.distinct()

/** The imported payload is never used as a URL to fetch. Depth is bounded before Android's JSONTokener. */
internal fun limitedJson(text: String): Any {
    var level = 0
    var quoted = ' '
    var escaped = false
    var fields = 0
    for (ch in text) {
        if (quoted != ' ') {
            if (escaped) escaped = false
            else if (ch == '\\') escaped = true
            else if (ch == quoted) quoted = ' '
        } else when (ch) {
            '"', '\'' -> quoted = ch
            '[', '{' -> if (++level > 32) throw InterestProblem("清单嵌套过深，请使用普通的 JSON 数组。")
            ']', '}' -> if (--level < 0) throw InterestProblem("JSON 括号不匹配。")
            ',', ';' -> if (++fields > 350_000) throw InterestProblem("字段过多，请拆分清单。")
            '/', '#' -> throw InterestProblem("请移除 JSON 注释，使用标准格式。")
        }
    }
    require(level == 0 && quoted == ' ')
    val tokenizer = JSONTokener(text)
    val result = tokenizer.nextValue()
    require(tokenizer.nextClean() == '\u0000')
    return result
}

internal data class Batch(
    val rows: List<Keepsake>,
    val capture: Capture,
    val user: String = "",
) {
    val repeats get() = (capture.rows - capture.skipped - rows.size).coerceAtLeast(0)

    fun applyTo(old: Atlas, selected: List<Keepsake> = rows): Atlas {
        val space = if (user.isBlank()) old else old.githubSpace(user)
        val cabinet = space.active
        val all = unify(cabinet.entries, selected).entries
        val merged = if (user.isNotBlank() && !capture.partial && selected.size == rows.size) {
            val current = selected.mapTo(hashSetOf()) { it.key }
            all.map {
                if (it.origin == Origin.GITHUB && "GitHub Stars" in it.folders && it.key !in current)
                    it.copy(unavailable = true) else it
            }
        } else all
        if (merged.size > MAX_ROWS) throw InterestProblem("这个空间最多保存一万条，请减少本次选择。")
        val receipt = if (selected.size < rows.size) capture.copy(
            gap = listOf(capture.gap, "已选 ${selected.size} / ${rows.size} 条").filter(String::isNotEmpty).joinToString(" · ")
        ) else capture
        return space.change(cabinet.copy(entries = merged).report(receipt))
    }
}

internal object InterestImport {
    fun file(input: String, now: Long): Batch {
        require(input.length <= MAX_INPUT)
        val text = input.removePrefix("\uFEFF").trim()
        val rows = mutableListOf<Keepsake>()
        var count = 0
        fun add(row: Keepsake?) {
            if (++count > MAX_ROWS) throw InterestProblem("一次最多预览一万条，请分批导入。")
            if (row != null) rows.add(row)
        }
        fun visit(value: Any?, folder: String) {
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), folder)
                is JSONObject -> {
                    val label = (value.optJSONObject("info")?.field("title").orEmpty()
                        .ifBlank { value.field("folder","folder_name","收藏夹","收藏夹名称") }).ifBlank { folder }
                    val nested = listOf("medias","items","list","data","favorites","folders","resources","entries")
                        .firstNotNullOfOrNull { value.opt(it)?.takeIf { v -> v is JSONArray || v is JSONObject } }
                    if (nested != null) {
                        visit(nested, label.ifBlank { value.field("title","name") })
                    } else add(record(value, now, label))
                }
                is String -> add(ShareLinks.scan(value, now).firstOrNull())
                else -> add(null)
            }
        }
        val first = text.lineSequence().firstOrNull().orEmpty()
        val delimiter = if ('\t' in first) '\t' else ','
        when {
            text.startsWith("{") || text.startsWith("[") && !text.startsWith("[http") &&
                (text.drop(1).trimStart().firstOrNull() in listOf('{','"','[',']')) -> visit(limitedJson(text), "")
            delimiter in first && first.split(delimiter, limit = 201).any { it.trim(' ', '"').lowercase() in headers } -> {
                var keys: List<String>? = null
                csv(text, delimiter) { line ->
                    val names = keys
                    if (names == null) keys = line.map { it.trim().lowercase() }
                    else {
                        val row = JSONObject()
                        names.zip(line).forEach { (k, v) -> row.put(k, v) }
                        add(record(row, now, row.field("folder", "folder_name", "收藏夹", "收藏夹名称")))
                    }
                }
            }
            else -> text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                val links = ShareLinks.scan(line, now)
                if (links.isEmpty()) add(null) else links.forEach { add(it) }
            }
        }
        if (rows.isEmpty()) throw InterestProblem("没找到支持的条目，请检查链接或表头。不会修改原有收藏。")
        val distinct = unify(emptyList(), rows).entries
        return Batch(distinct, Capture("本地导入", now, 0, count, count - rows.size))
    }

    private val headers = setOf("bvid","url","aid","链接","视频链接","视频地址","bv号","网址","笔记链接","link")

    fun record(row: JSONObject, now: Long, folder: String, isBili: Boolean = false): Keepsake? {
        val date = sourceDay(row.field("fav_time","favTime","favorite_time","starred_at","saved_at","收藏时间","收藏日期"))
        val id = row.field("bvid","bv_id","bv","bv号","BV号")
        val aid = row.field("aid","avid").ifBlank { if (isBili || id.isNotBlank()) row.field("id") else "" }
            .toLongOrNull()?.takeIf { it > 0 }
        val raw = row.field("url","link","uri","short_link","链接","视频链接","视频地址","网址","笔记链接")
        val direct = ShareLinks.fromVideo(id, now) ?: ShareLinks.parse(raw, now)
            ?: aid?.let { ShareLinks.fromVideo("av$it", now) } ?: return null
        if (isBili && direct.origin != Origin.BILI) return null
        val label = row.field("title","name","标题","视频标题")
        val tags = row.optJSONArray("tags").texts().ifEmpty {
            row.field("tags","tag","分区","tname","分类").split(',', '，', '|').map { it.trim().take(50) }
                .filter(String::isNotBlank).take(16)
        }
        return direct.copy(
            title = if (direct.origin == Origin.GITHUB) direct.title else label.ifBlank { direct.title }.take(180),
            saved = date,
            by = row.optJSONObject("upper")?.field("name").orEmpty()
                .ifBlank { row.optJSONObject("owner")?.field("name").orEmpty() }
                .ifBlank { row.field("author","up","upper","up主","UP主","作者","uname") }.ifBlank { direct.by }.take(100),
            published = sourceDay(row.field("pubtime","pubdate","published_at","发布时间")),
            caption = row.field("intro","desc","description","简介").take(360),
            folders = setOf(folder.take(64)).filter(String::isNotBlank).toSet(),
            words = tags,
            remoteId = if (direct.origin == Origin.BILI) aid ?: direct.remoteId else null,
            unavailable = label.contains("已失效视频") || label.contains("视频已失效") || row.optBoolean("invalid"),
        )
    }

    /** Commas, escaped quotes and newlines in a quoted title are legal in exported lists. */
    private fun csv(text: String, delimiter: Char, consume: (List<String>) -> Unit) {
        val record = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        fun end() {
            require(record.size < 200)
            record.add(cell.toString())
            cell.setLength(0)
        }
        while (i < text.length) {
            when (val ch = text[i++]) {
                '"' -> if (quoted && text.getOrNull(i) == '"') { cell.append('"'); i++ } else quoted = !quoted
                delimiter -> if (quoted) cell.append(ch) else end()
                '\r','\n' -> if (quoted) cell.append(ch) else {
                    end()
                    if (record.any(String::isNotBlank)) consume(record.toList())
                    record.clear()
                }
                else -> cell.append(ch)
            }
        }
        if (quoted) throw InterestProblem("CSV 引号不完整，请检查原文件。")
        end()
        if (record.any(String::isNotBlank)) consume(record)
    }
}
