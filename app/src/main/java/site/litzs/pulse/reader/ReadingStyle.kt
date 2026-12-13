package site.litzs.pulse.reader

import android.content.Context
import androidx.compose.ui.graphics.Color
import org.json.JSONObject

internal data class PaperStock(val title: String, val color: String, val ink: String) {
    val background
        get() = Color(android.graphics.Color.parseColor(color))

    val foreground
        get() = Color(android.graphics.Color.parseColor(ink))
}

internal val stocks =
    listOf(
        PaperStock("素笺", "#FAF6ED", "#302D29"),
        PaperStock("松针", "#E4F0E6", "#20382F"),
        PaperStock("云白", "#FFFFFF", "#24292F"),
        PaperStock("夜航", "#18212B", "#D4DBE1"),
        PaperStock("麦芽", "#F3E2C1", "#443321"),
        PaperStock("苔石", "#30362F", "#CFD6C3"),
        PaperStock("墨黑", "#000000", "#CCCCCC"),
        PaperStock("雾蓝", "#E8F0FB", "#222F47"),
    )
internal val fonts = listOf("霞鹜文楷", "文楷中等", "系统黑体", "系统衬线", "原书字体", "自选字体")

internal data class ReadingStyle(
    val paper: Int = 0,
    val family: Int = 0,
    val size: Int = 21,
    val line: Int = 180,
    val gap: Int = 55,
    val side: Int = 24,
    val margin: Int = 12,
    val spacing: Int = 1,
    val indent: Int = 2,
    val align: Boolean = true,
    val bold: Boolean = false,
    val convert: Int = 0,
    val scrolling: Boolean = false,
    val animate: Boolean = true,
    val portrait: Boolean = false,
    val awake: Boolean = false,
    val hideBars: Boolean = false,
    val brightness: Int = -1,
    val volume: Boolean = false,
    val ruler: Boolean = false,
    val footer: Boolean = true,
    val direction: Int = 0,
    val strip: Boolean = false,
    val reverse: Boolean = false,
    val pair: Boolean = false,
    val fit: Int = 0,
    val invert: Boolean = false,
    val original: Boolean = false,
    val vertical: Boolean = false,
    val tap: Int = 0,
    val crop: Int = 0,
    val mono: Boolean = false,
    val clean: String = "",
    val rate: Int = 30,
    val paperColor: String = "",
    val inkColor: String = "",
    val turnMs: Int = 110,
    val tapZones: String = DEFAULT_GRID,
    val pullMark: Boolean = true,
    val nativePages: Boolean = true,
    val columns: Int = 1,
) {
    val stock: PaperStock
        get() =
            if (
                paperColor.matches(Regex("#[0-9a-fA-F]{6}")) &&
                    inkColor.matches(Regex("#[0-9a-fA-F]{6}"))
            )
                PaperStock("自定义", paperColor, inkColor)
            else stocks[paper]

    fun json(): JSONObject =
        JSONObject()
            .put("paper", paper)
            .put("family", family)
            .put("size", size)
            .put("line", line)
            .put("gap", gap)
            .put("side", side)
            .put("margin", margin)
            .put("spacing", spacing)
            .put("indent", indent)
            .put("align", align)
            .put("bold", bold)
            .put("convert", convert)
            .put("scrolling", scrolling)
            .put("animate", animate)
            .put("turnMs", turnMs)
            .put("portrait", portrait)
            .put("awake", awake)
            .put("hideBars", hideBars)
            .put("brightness", brightness)
            .put("volume", volume)
            .put("ruler", ruler)
            .put("footer", footer)
            .put("direction", direction)
            .put("strip", strip)
            .put("reverse", reverse)
            .put("pair", pair)
            .put("fit", fit)
            .put("invert", invert)
            .put("original", original)
            .put("vertical", vertical)
            .put("tap", tap)
            .put("tapZones", tapZones).put("pullMark",pullMark)
            .put("nativePages",nativePages).put("columns",columns)
            .put("crop", crop)
            .put("mono", mono)
            .put("clean", clean)
            .put("rate", rate)
            .put("paperColor", paperColor)
            .put("inkColor", inkColor)
            .put("bg", stock.color)
            .put("ink", stock.ink)

    fun save(c: Context, group: String = "main") {
        c.getSharedPreferences("reader_settings", 0)
            .edit()
            .putString("edition-$group", json().toString())
            .apply()
    }

    companion object {
        fun hasBook(c: Context, id: String) =
            c.getSharedPreferences("reader_settings", 0).contains("edition-$id")

        fun remove(c: Context, id: String) {
            c.getSharedPreferences("reader_settings", 0).edit().remove("edition-$id").apply()
        }

        fun load(c: Context, group: String = "main", restored: JSONObject? = null): ReadingStyle {
            val p = c.getSharedPreferences("reader_settings", 0)
            val j =
                restored
                    ?: runCatching { JSONObject(p.getString("edition-$group", null).orEmpty()) }
                        .getOrNull()
                    ?: JSONObject()
            fun i(key: String, default: Int, min: Int, max: Int) =
                j.optInt(key, default).coerceIn(min, max)
            fun b(key: String, default: Boolean = false) = j.optBoolean(key, default)
            return ReadingStyle(
                i("paper", p.getInt("paper", 0), 0, stocks.lastIndex),
                i("family", 0, 0, fonts.lastIndex),
                i("size", p.getInt("font", 21), 12, 44),
                i("line", p.getInt("spacing", 180), 110, 260),
                i("gap", 55, 0, 200),
                i("side", 24, 4, 60),
                i("margin", 12, 0, 48),
                i("spacing", 1, -4, 14),
                i("indent", 2, 0, 4),
                b("align", true),
                b("bold"),
                i("convert", 0, 0, 2),
                b("scrolling"),
                b("animate", true),
                b("portrait"),
                b("awake"),
                b("hideBars"),
                i("brightness", -1, -1, 100),
                b("volume"),
                b("ruler"),
                b("footer", true),
                i("direction", 0, 0, 2),
                b("strip", p.getBoolean("scroll", false)),
                b("reverse", p.getBoolean("reverse", false)),
                b("pair"),
                i("fit", 0, 0, 2),
                b("invert"),
                b("original"),
                b("vertical"),
                i("tap", 0, 0, 3),
                i("crop", 0, 0, 20),
                b("mono"),
                j.optString("clean").take(8000),
                i("rate", 30, 5, 180),
                j.optString("paperColor"),
                j.optString("inkColor"),
                i("turnMs", 110, 65, 410),
                j.optString("tapZones",DEFAULT_GRID),
                b("pullMark", true),b("nativePages",true),i("columns",1,1,2),
            )
        }
    }
}
