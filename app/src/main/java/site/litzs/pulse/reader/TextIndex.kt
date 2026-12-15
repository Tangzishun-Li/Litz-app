package site.litzs.pulse.reader

import android.content.Context
import com.google.re2j.Pattern
import java.io.File
import java.nio.charset.Charset
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject
import site.litzs.pulse.data.*

internal data class Division(val charset: String = "自动", val expression: String = "",val limit:Int=48000) {
    fun json() = JSONObject().put("encoding", charset).put("headings", expression).put("limit",limit)

    companion object {
        fun parse(j: JSONObject?) =
            Division(j?.field("encoding")?.ifBlank { "自动" } ?: "自动", j?.field("headings").orEmpty(),
                j?.optInt("limit",48000)?.coerceIn(4000,48000)?:48000)
    }
}

/** Single-pass decoding for large novels. Keep a bounded line buffer and never edit the source. */
internal object TextIndex {
    val encodings = listOf("自动", "UTF-8", "GB18030", "Big5", "UTF-16LE", "UTF-16BE", "Shift_JIS")
    val presets =
        listOf(
            "智能识别" to "",
            "数字标题" to "^[0-9０-９]{1,6}[、.．：: ]\\s*.+",
            "中文章节" to "^第.{1,12}[卷部集回章节篇话].*",
            "英文" to "(?i)^(?:chapter|part|book|volume)\\s+.+",
            "分隔线" to "^(?:[-=＊*]{3,}|【.+】|《.+》)$",
        )

    private fun choose(source: File, config: Division): Charset {
        if (config.charset in encodings.drop(1)) return Charset.forName(config.charset)
        val front =
            source.inputStream().use { stream ->
                val b = ByteArray(32768)
                b.copyOf(stream.read(b).coerceAtLeast(0))
            }
        return when {
            front.size >= 2 && front[0] == (-1).toByte() && front[1] == (-2).toByte() ->
                Charsets.UTF_16LE
            front.size >= 2 && front[0] == (-2).toByte() && front[1] == (-1).toByte() ->
                Charsets.UTF_16BE
            front.toString(Charsets.UTF_8).count { it == '\uFFFD' } <= 1 -> Charsets.UTF_8
            else -> Charset.forName("GB18030")
        }
    }

    private fun config(c: Context, v: Volume) = File(ReaderStore.folder(c, v.id), "divider.json")

    fun setting(c: Context, v: Volume) =
        runCatching { Division.parse(JSONObject(config(c, v).readText())) }.getOrDefault(Division())

    private fun source(c: Context, v: Volume): File {
        val src = ReaderStore.file(c, v.id)
        if (!src.isFile) {
            val draft = File.createTempFile("txt", ".orig", ReaderStore.folder(c, v.id))
            try {
                draft.outputStream().use { BookTransfer.original(c, v, it) }
                require(draft.renameTo(src)) { "无法保留原书" }
            } finally {
                draft.delete()
            }
        }
        return src
    }

    suspend fun build(dir: File?, src: File, setting: Division = Division()): List<Leaf> {
        require(setting.limit in 4000..48000)
        require(setting.expression.length <= 800) { "分章规则最多 800 字" }
        val pattern =
            if (setting.expression.isBlank()) null
            else
                runCatching { Pattern.compile(setting.expression) }
                    .getOrElse { error("分章表达式无效，请检查括号和转义字符") }
        val pages = mutableListOf<Leaf>()
        val name = UUID.randomUUID().toString().replace("-", "").take(12)
        val buf = StringBuilder()
        var title = "开篇"
        var chapter = 0
        var part = 0
        var body = false
        val created = mutableListOf<File>()
        fun flush() {
            if (buf.isBlank()) {
                buf.clear()
                return
            }
            require(pages.size < 30000) { "分章超过 3 万节，请调整规则" }
            val file = "part-" + name + pages.size.toString(16)
            if (dir != null) {
                val target = File(dir, file)
                created.add(target)
                target.writeText(buf.toString().trim())
            }
            pages.add(Leaf(if (part > 0) title + " · " + (part + 1) else title, file))
            buf.clear()
            part += 1
        }
        fun line(s: String, whole: Boolean) {
            val l = s.removePrefix("\uFEFF").trim()
            if (l.isBlank()) {
                if (buf.isNotEmpty() && (buf.length < 2 || buf[buf.lastIndex - 1] != '\n'))
                    buf.append('\n')
                return
            }
            if (
                whole && l.length <= 150 && (pattern?.matcher(l)?.find() ?: ReaderStore.chapter(l))
            ) {
                flush()
                title = l
                part = 0
                chapter++
            } else {
                body = true
                if (buf.length + l.length > setting.limit && buf.isNotEmpty()) flush()
                if (chapter == 0 && part > 0) title = "正文"
            }
            buf.append(l).append('\n')
        }
        try {
            src.reader(choose(src, setting)).buffered(65536).use { reader ->
                val block = CharArray(16384)
                val running = StringBuilder()
                var whole = true
                var cr = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = reader.read(block)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val ch = block[i]
                        if (ch == '\n' || ch == '\r') {
                            if (!cr || ch != '\n') {
                                line(running.toString(), whole)
                                running.clear()
                                whole = true
                            }
                            cr = ch == '\r'
                        } else {
                            cr = false
                            if (ch != '\u0000') running.append(ch)
                            if (running.length >= minOf(20000,setting.limit) && !ch.isHighSurrogate()) {
                                line(running.toString(), false)
                                running.clear()
                                whole = false
                            }
                        }
                    }
                }
                line(running.toString(), whole)
            }
            flush()
            require(pages.isNotEmpty()) { "文本为空" }
            if (!body && pages.size > 20) error("分章规则匹配了每一行，请缩小匹配范围")
            return pages
        } catch (t: Throwable) {
            created.forEach { it.delete() }
            throw t
        }
    }

    suspend fun preview(c: Context, v: Volume, setting: Division) =
        withContext(Dispatchers.IO) { build(null, source(c, v), setting) }

    suspend fun apply(c: Context, v: Volume, setting: Division): Volume =
        withContext(Dispatchers.IO) {
            require(v.kind == "TXT")
            val dir = ReaderStore.folder(c, v.id)
            val src = source(c, v)
            val parts = build(dir, src, setting)
            val oldPrefs = ReaderStore.prefs(c)
            val prev = ReaderStore.progress(c, v)
            val newByName = parts.withIndex().associate { it.value.title to it.index }
            fun boundaries(pages: List<Leaf>) =
                pages.runningFold(0L) { n, p -> n + File(dir, p.src).length() + 1 }
            val before = boundaries(v.pages)
            val after = boundaries(parts)
            fun locate(old: Int): Int {
                val i = old.coerceIn(v.pages.indices)
                val matching = newByName[v.pages[i].title]
                if (matching != null && parts.size == v.pages.size) return matching
                val approx = before[i] * after.last() / before.last().coerceAtLeast(1)
                return after
                    .binarySearch(approx)
                    .let { if (it < 0) -it - 2 else it }
                    .coerceIn(parts.indices)
            }
            val notes =
                Notebook.all(c, v).map { note ->
                    var new = locate(note.point.section)
                    val phrase = note.text.trim().lineSequence().firstOrNull().orEmpty().take(44)
                    if (phrase.length >= 4) {
                        val found =
                            (maxOf(0, new - 4)..minOf(new + 4, parts.lastIndex))
                                .sortedBy { kotlin.math.abs(it - new) }
                                .firstOrNull {
                                    File(dir, parts[it].src).readText().contains(phrase)
                                }
                        if (found != null) new = found
                    }
                    note.copy(
                        point =
                            note.point.copy(
                                section = new,
                                title = parts[new].title,
                                cfi = "",
                                offset = 0,
                            )
                    )
                }
            val position = locate(prev.page)
            val rebuilt = prev.copy(pages = parts, page = position, location = "", offset = 0)
            currentCoroutineContext().ensureActive()
            ReaderStore.write(c, rebuilt)
            BookFiles.atomic(config(c, v), setting.json().toString().toByteArray())
            val beforeSeconds = oldPrefs.all.filterKeys { it.startsWith(v.id + "chapter-") }
            val newSeconds = mutableMapOf<Int, Long>()
            beforeSeconds.forEach { (key, value) ->
                val old = key.substringAfterLast('-').toIntOrNull() ?: return@forEach
                val k = locate(old)
                newSeconds[k] = (newSeconds[k] ?: 0) + (value as? Long ?: 0L)
            }
            oldPrefs
                .edit()
                .apply {
                    remove(v.id + "location")
                    remove(v.id + "offset")
                    putInt(v.id + "page", position)
                    beforeSeconds.keys.forEach { remove(it) }
                    newSeconds.forEach { (k, time) -> putLong(v.id + "chapter-" + k, time) }
                }
                .apply()
            Notebook.save(c, rebuilt, notes)
            v.pages.forEach {
                if (it.src.matches(Regex("part-[0-9a-f]+"))) File(dir, it.src).delete()
            }
            ReaderStore.updated(c)
            ReaderStore.progress(c, rebuilt)
        }
}
