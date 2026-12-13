package site.litzs.pulse.reader

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*

internal data class Pointer(
    val section: Int = 0,
    val cfi: String = "",
    val percent: Int = 0,
    val title: String = "",
    val excerpt: String = "",
    val offset: Int = 0,
    val counter: String = "",
) {
    fun same(other: Pointer) =
        section == other.section && cfi == other.cfi && (cfi.isNotEmpty() || offset == other.offset)
}

internal data class Jot(
    val point: Pointer,
    val text: String = "",
    val note: String = "",
    val color: Int = 0,
    val bookmark: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val created: Long = System.currentTimeMillis(),
) {
    fun json() =
        JSONObject()
            .put("id", id)
            .put("section", point.section)
            .put("cfi", point.cfi)
            .put("percent", point.percent)
            .put("title", point.title)
            .put("offset", point.offset)
            .put("quote", text)
            .put("note", note)
            .put("color", color)
            .put("bookmark", bookmark)
            .put("created", created)

    companion object {
        fun read(j: JSONObject) =
            Jot(
                Pointer(
                    j.optInt("section"),
                    j.optString("cfi"),
                    j.optInt("percent"),
                    j.optString("title"),
                    offset = j.optInt("offset"),
                ),
                j.optString("quote"),
                j.optString("note"),
                j.optInt("color").coerceIn(0, 4),
                j.optBoolean("bookmark"),
                j.getString("id"),
                j.optLong("created"),
            )
    }
}

internal object Notebook {
    val paint = listOf("#E7B134", "#47B88F", "#769BF1", "#E68078", "#AD8ACC")

    private fun db(c: Context) = c.getSharedPreferences("book_notes", 0)

    fun all(c: Context, v: Volume): List<Jot> {
        val str = db(c).getString(v.id, null)
        if (str == null)
            return v.marks.sorted().map { i ->
                Jot(
                    Pointer(i, "", (i * 100 / v.pages.size), v.pages[i].title),
                    bookmark = true,
                    id = "legacy-$i",
                    created = v.at * 1000,
                )
            }
        return runCatching {
                val a = JSONArray(str)
                List(a.length()) { Jot.read(a.getJSONObject(it)) }
            }
            .getOrDefault(emptyList())
    }

    fun save(c: Context, v: Volume, notes: List<Jot>) {
        db(c)
            .edit()
            .putString(v.id, JSONArray().apply { notes.forEach { put(it.json()) } }.toString())
            .apply()
        ReaderStore.prefs(c)
            .edit()
            .putStringSet(
                v.id + "marks",
                notes.filter { it.bookmark }.map { it.point.section.toString() }.toSet(),
            )
            .apply()
        ReaderStore.rev.value++
    }

    fun byId(c: Context, id: String, key: String): Jot? =
        runCatching {
                val rows = JSONArray(db(c).getString(id, null).orEmpty())
                (0 until rows.length()).firstNotNullOfOrNull { i ->
                    rows.getJSONObject(i).takeIf { it.optString("id") == key }?.let { Jot.read(it) }
                }
            }
            .getOrNull()

    fun erase(c: Context, id: String) {
        db(c).edit().remove(id).apply()
    }

    fun export(v: Volume, notes: List<Jot>): String = buildString {
        appendLine("# " + v.title)
        if (v.author.isNotBlank()) appendLine(v.author)
        appendLine()
        for (item in notes.sortedWith(compareBy({ it.point.section }, { it.point.percent }))) {
            appendLine(
                "## " +
                    item.point.title +
                    " · " +
                    item.point.percent +
                    "%" +
                    if (item.bookmark) " · 书签" else ""
            )
            appendLine()
            if (item.text.isNotBlank()) appendLine("> " + item.text.replace("\n", "\n> "))
            if (item.note.isNotBlank()) appendLine("\n" + item.note)
            appendLine()
            appendLine(
                Instant.ofEpochMilli(item.created)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .toString()
            )
            appendLine()
        }
    }

    fun duration(t: Long) =
        when {
            t >= 3600 -> (t / 3600).toString() + " 小时 " + (t % 3600 / 60) + " 分"
            t >= 60 -> (t / 60).toString() + " 分钟"
            else -> t.toString() + " 秒"
        }

    @Synchronized
    fun log(c: Context, v: Volume, section: Int, elapsed: Long) {
        if (elapsed !in 1..300) return
        val p = ReaderStore.prefs(c)
        val day = LocalDate.now().toString()
        val page = section.coerceAtLeast(0)
        p.edit()
            .apply {
                listOf(
                        v.id + "seconds",
                        "day-" + day,
                        v.id + "day-" + day,
                        v.id + "chapter-" + page,
                    )
                    .forEach { key -> putLong(key, p.getLong(key, 0) + elapsed) }
                putLong(v.id + "opened", System.currentTimeMillis() / 1000)
            }
            .apply()
    }

    fun update(
        c: Context,
        v: Volume,
        group: String = v.shelf,
        fav: Boolean = v.favorite,
        done: Boolean = v.finished,
    ) {
        ReaderStore.prefs(c)
            .edit()
            .putString(v.id + "shelf", group.trim().take(40))
            .putBoolean(v.id + "favorite", fav)
            .putBoolean(v.id + "finished", done)
            .apply()
        ReaderStore.rev.value++
    }
}
