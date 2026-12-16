package site.litzs.pulse.rss

import org.json.JSONObject

/** The flat Read You · Litz preferences export also contains unrelated app settings.
 * Import only display fields and the three compatible gestures. No login, network,
 * automatic mark-read or sharing preference is ever enabled by an external file.
 */
internal fun ReadingStyle.importDisplay(json: JSONObject): ReadingStyle {
    var known = false
    fun number(key: String): Double? = (json.opt(key) as? Number)?.toDouble()
        ?.takeIf { it.isFinite() }?.also { known = true }
    fun flag(key: String, old: Boolean) = (json.opt(key) as? Boolean)?.also { known = true } ?: old
    fun action(key: String, old: SwipeAction): SwipeAction =
        SwipeAction.entries.getOrNull(number(key)?.toInt() ?: -1) ?: old
    val style = copy(
        size = number("readingTextFontSize")?.toInt()?.coerceIn(14, 32) ?: size,
        height = number("readingTextLineHeight")?.toFloat()?.coerceIn(1.2f, 2.2f) ?: height,
        gap = number("readingParagraphSpace")?.toInt()?.coerceIn(3, 24) ?: gap,
        spacing = number("readingTextLetterSpacing")?.toFloat()?.coerceIn(-1f, 4f) ?: spacing,
        indent = number("readingListIndent")?.toInt()?.coerceIn(10, 30) ?: indent,
        font = number("readingFonts")?.toInt()?.takeIf { it in listOf(0, 1, 2, 3, 7, 8) } ?: font,
        markdown = flag("readingMarkdown", markdown),
        bold = flag("readingTextBold", bold),
        left = action("swipeStartAction", left),
        right = action("swipeEndAction", right),
    )
    require(known)
    return style
}

internal fun ReadingStyle.encode() = JSONObject()
    .put("readingTextFontSize", size)
    .put("readingTextLineHeight", height.toDouble())
    .put("readingParagraphSpace", gap)
    .put("readingTextLetterSpacing", spacing.toDouble())
    .put("readingListIndent", indent)
    .put("readingFonts", font)
    .put("readingMarkdown", markdown)
    .put("readingTextBold", bold)
    .put("swipeStartAction", left.ordinal)
    .put("swipeEndAction", right.ordinal)
    .put("compact", compact).put("markOnOpen", markOnOpen)
    .put("paper", paper).put("recommend", recommend)
    .toString()

internal fun savedStyle(value: String?): ReadingStyle {
    if (value == null) return ReadingStyle()
    val json = JSONObject(value)
    return ReadingStyle().importDisplay(json).copy(
        paper = json.optInt("paper").coerceIn(0, 2),
        compact = json.optBoolean("compact"),
        markOnOpen = json.optBoolean("markOnOpen"),
        recommend = json.optBoolean("recommend", true),
    )
}
