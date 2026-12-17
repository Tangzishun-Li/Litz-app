package site.litzs.pulse.reader

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit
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
    // A negative opposite edge follows its partner, including on older profiles.
    val right: Int = -1,
    val bottom: Int = -1,
    val titleScale: Int = 124,
    val titleGap: Int = 125,
    val heading: Int = if (footer) 1 else 0,
    val showTime: Boolean = true,
    val showPage: Boolean = true,
    val showProgress: Boolean = true,
    val folioSize: Int = 12,
    val rules: Boolean = false,
    val pageKeys: Boolean = true,
) {
    val rightInset get() = if (right < 0) side else right
    val bottomInset get() = if (bottom < 0) margin else bottom
    val showFooter get() = footer && (showTime || showPage || showProgress)

    fun headingText(book:String,chapter:String) = when(heading) {
        1 -> chapter.ifBlank {book}
        2 -> book
        3 -> if(chapter.isBlank() || chapter==book)book else book+" · "+chapter
        else -> ""
    }

    fun resetPage():ReadingStyle {
        val base=ReadingStyle()
        return copy(side=base.side,margin=base.margin,right=base.right,bottom=base.bottom,
            heading=base.heading,footer=base.footer,showTime=base.showTime,showPage=base.showPage,
            showProgress=base.showProgress,folioSize=base.folioSize,rules=base.rules)
    }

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
            .put("pageKeys", pageKeys)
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
            .put("right",right).put("bottom",bottom)
            .put("titleScale",titleScale).put("titleGap",titleGap)
            .put("heading",heading).put("showTime",showTime).put("showPage",showPage)
            .put("showProgress",showProgress).put("folioSize",folioSize).put("rules",rules)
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

    // A TXT session may be using a layout override or a different EPUB typesetting default.
    // Editing the keys from either entry point must not copy that layout into the shared profile.
    fun saveKeys(c: Context, group: String = "main") {
        val prefs = c.getSharedPreferences("reader_settings", 0)
        val key = "edition-$group"
        val profile = runCatching { JSONObject(prefs.getString(key, null).orEmpty()) }
            .getOrElse { JSONObject() }
        profile.put("volume", volume).put("pageKeys", pageKeys)
        prefs.edit { putString(key, profile.toString()) }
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
            fun edge(key:String,min:Int,max:Int)=j.optInt(key,-1).let {if(it<0)-1 else it.coerceIn(min,max)}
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
                right=edge("right",4,60),bottom=edge("bottom",0,48),
                titleScale=i("titleScale",124,100,170),titleGap=i("titleGap",125,0,220),
                heading=i("heading",if(b("footer",true))1 else 0,0,3),
                showTime=b("showTime",true),showPage=b("showPage",true),showProgress=b("showProgress",true),
                folioSize=i("folioSize",12,10,16),rules=b("rules"),pageKeys=b("pageKeys",true),
            )
        }
    }
}

/** Optional narrow override. Never freeze the font, brightness or cleanup of the shared profile. */
internal data class BookTurns(
    val scrolling:Boolean,val animate:Boolean,val turnMs:Int,val strip:Boolean,val reverse:Boolean,
    val pair:Boolean,val nativePages:Boolean,val columns:Int
) {
    fun applyTo(s:ReadingStyle)=s.copy(scrolling=scrolling,animate=animate,turnMs=turnMs,strip=strip,
        reverse=reverse,pair=pair,nativePages=nativePages,columns=columns)
    fun json()=JSONObject().put("scrolling",scrolling).put("animate",animate).put("turnMs",turnMs)
        .put("strip",strip).put("reverse",reverse).put("pair",pair).put("nativePages",nativePages)
        .put("columns",columns)
    fun save(c:Context,id:String) {
        site.litzs.pulse.data.ReaderStore.prefs(c).edit().putString(id+"turns",json().toString()).apply()
    }
    companion object {
        fun from(s:ReadingStyle)=BookTurns(s.scrolling,s.animate,s.turnMs,s.strip,s.reverse,s.pair,s.nativePages,s.columns)
        fun read(o:JSONObject)=BookTurns(o.optBoolean("scrolling"),o.optBoolean("animate",true),
            o.optInt("turnMs",110).coerceIn(40,500),o.optBoolean("strip"),o.optBoolean("reverse"),o.optBoolean("pair"),
            o.optBoolean("nativePages",true),o.optInt("columns",1).coerceIn(1,2))
        fun get(c:Context,id:String)=runCatching {
            site.litzs.pulse.data.ReaderStore.prefs(c).getString(id+"turns",null)?.let { read(JSONObject(it)) }
        }.getOrNull()
        fun remove(c:Context,id:String) {
            site.litzs.pulse.data.ReaderStore.prefs(c).edit().remove(id+"turns").apply()
        }
    }
}
