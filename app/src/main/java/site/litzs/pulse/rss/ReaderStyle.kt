package site.litzs.pulse.rss

import org.json.JSONObject

internal enum class ReaderGroup(val title: String, val keys: List<String>) {
    ListStyle("界面与列表", listOf("flowArticleListFeedName", "flowArticleListTime", "flowArticleListDescription",
        "flowArticleListReadStatusIndicator", "flowArticleListFeedIcon", "flowArticleListImage",
        "flowArticleListDateStickyHeader", "flowArticleListSortUnreadArticles")),
    Type("字体与阅读排版", listOf("readingTextFontSize", "readingTextLineHeight", "readingParagraphSpace",
        "readingTextLetterSpacing", "readingListIndent", "readingFonts", "readingMarkdown", "readingTextBold",
        "readingTextAlign", "readingTitleAlign", "readingTitleBold", "readingTextHorizontalPadding",
        "readingTitleUpperCase", "readingSubheadAlign", "readingSubheadBold", "readingSubheadUpperCase",
        "readingBoldCharacters", "readingAutoHideToolbar", "readingImageMaximize",
        "readingImageHorizontalPadding", "readingImageRoundedCorners")),
    Gestures("启动与手势", listOf("initialPage", "initialFilter", "swipeStartAction", "swipeEndAction",
        "pullToLoadNextFeed", "pullToSwitchArticle")),
}

internal fun portableStyle(json: JSONObject, groups: Set<ReaderGroup>): JSONObject {
    val result = JSONObject()
    for (group in groups) for (key in group.keys) {
        val value = json.opt(key) ?: when (key) {
            "flowArticleListDescription" -> json.opt("flowArticleListDesc")
            "flowArticleListReadStatusIndicator" -> (json.opt("flowArticleListReadIndicator") as? Boolean)
                ?.let { if (it) 1 else 2 }
            else -> null
        }
        val valid = when (key) {
            "readingTextLineHeight", "readingTextLetterSpacing" -> value is Number && value.toDouble().isFinite()
            "flowArticleListFeedName", "flowArticleListTime", "flowArticleListFeedIcon", "flowArticleListImage",
            "flowArticleListDateStickyHeader", "flowArticleListSortUnreadArticles", "pullToSwitchArticle",
            "readingMarkdown", "readingTextBold", "readingTitleBold", "readingTitleUpperCase",
            "readingSubheadBold", "readingSubheadUpperCase", "readingBoldCharacters", "readingAutoHideToolbar",
            "readingImageMaximize" -> value is Boolean
            else -> value is Int && when (key) {
                "readingFonts" -> value in listOf(0, 1, 2, 3, 4, 7, 8)
                "readingTextAlign", "readingTitleAlign", "readingSubheadAlign" -> value in 0..3
                "readingListIndent" -> value in 10..30
                "readingTextFontSize" -> value in 6..96
                "readingParagraphSpace" -> value in 3..24
                "readingTextHorizontalPadding", "readingImageHorizontalPadding", "readingImageRoundedCorners" -> value in 0..120
                "initialPage" -> value in 0..1
                else -> value in 0..2
            }
        }
        if (valid) result.put(key, value)
    }
    return result
}

/** The flat Read You · Litz preferences export also contains unrelated app settings.
 * Import only display fields and compatible gestures. No login, network,
 * automatic mark-read or sharing preference is ever enabled by an external file.
 */
internal fun ReadingStyle.importDisplay(source: JSONObject): ReadingStyle {
    val json = portableStyle(source, ReaderGroup.entries.toSet())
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
        font = number("readingFonts")?.toInt() ?: font,
        markdown = flag("readingMarkdown", markdown),
        bold = flag("readingTextBold", bold),
        left = action("swipeStartAction", left),
        right = action("swipeEndAction", right),
        showSource = flag("flowArticleListFeedName", showSource),
        showTime = flag("flowArticleListTime", showTime),
        compact = number("flowArticleListDescription")?.let { it == 0.0 } ?: compact,
        longSummary = number("flowArticleListDescription")?.let { it == 2.0 } ?: longSummary,
        readIndicator = number("flowArticleListReadStatusIndicator")?.toInt() ?: readIndicator,
        showIcon = flag("flowArticleListFeedIcon", showIcon),
        showImage = flag("flowArticleListImage", showImage),
        oldestUnread = flag("flowArticleListSortUnreadArticles", oldestUnread),
        stickyDate = flag("flowArticleListDateStickyHeader", stickyDate),
        titleBold = flag("readingTitleBold", titleBold),
        titleUppercase = flag("readingTitleUpperCase", titleUppercase),
        subheadAlign = number("readingSubheadAlign")?.toInt() ?: subheadAlign,
        subheadBold = flag("readingSubheadBold", subheadBold),
        subheadUppercase = flag("readingSubheadUpperCase", subheadUppercase),
        focusWords = flag("readingBoldCharacters", focusWords),
        hideBars = flag("readingAutoHideToolbar", hideBars),
        picturePadding = number("readingImageHorizontalPadding")?.toInt()?.coerceAtMost(48) ?: picturePadding,
        pictureCorners = number("readingImageRoundedCorners")?.toInt()?.coerceAtMost(48) ?: pictureCorners,
        maximize = flag("readingImageMaximize", maximize),
        swipeNext = flag("pullToSwitchArticle", swipeNext),
        nextSource = number("pullToLoadNextFeed")?.toInt() ?: nextSource,
        align = number("readingTextAlign")?.toInt() ?: align,
        titleAlign = number("readingTitleAlign")?.toInt() ?: titleAlign,
        margin = number("readingTextHorizontalPadding")?.toInt()?.coerceIn(10, 48) ?: margin,
        subscriptionsFirst = number("initialPage")?.let { it == 0.0 } ?: subscriptionsFirst,
        initial = number("initialFilter")?.let { listOf(ViewMode.Stars, ViewMode.Unread, ViewMode.All)[it.toInt()] } ?: initial,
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
    .put("flowArticleListFeedName", showSource).put("flowArticleListTime", showTime)
    .put("flowArticleListDescription", if (compact) 0 else if (longSummary) 2 else 1)
    .put("flowArticleListReadStatusIndicator", readIndicator)
    .put("flowArticleListFeedIcon", showIcon).put("flowArticleListImage", showImage)
    .put("flowArticleListSortUnreadArticles", oldestUnread).put("flowArticleListDateStickyHeader", stickyDate)
    .put("readingTitleUpperCase", titleUppercase).put("readingSubheadAlign", subheadAlign)
    .put("readingSubheadBold", subheadBold).put("readingSubheadUpperCase", subheadUppercase)
    .put("readingBoldCharacters", focusWords).put("readingAutoHideToolbar", hideBars)
    .put("readingImageHorizontalPadding", picturePadding).put("readingImageRoundedCorners", pictureCorners)
    .put("readingImageMaximize", maximize).put("shareLinkOnly", shareLinkOnly)
    .put("pullToSwitchArticle", swipeNext).put("pullToLoadNextFeed", nextSource)
    .put("readingTextAlign", align).put("readingTitleAlign", titleAlign)
    .put("readingTitleBold", titleBold).put("readingTextHorizontalPadding", margin)
    .put("initialPage", if (subscriptionsFirst) 0 else 1)
    .put("initialFilter", when (initial) { ViewMode.Stars -> 0; ViewMode.Unread -> 1; else -> 2 })
    .put("markOnScroll", markOnScroll).put("swipeNext", swipeNext).put("preferFull", preferFull)
    .put("voteDays", voteDays).put("readSpeed", readSpeed.toDouble())
    .put("compact", compact).put("markOnOpen", markOnOpen)
    .put("paper", paper).put("recommend", recommend)
    .put("autoImages", autoImages).put("autoFull", autoFull)
    .toString()

internal fun savedStyle(value: String?): ReadingStyle {
    if (value == null) return ReadingStyle()
    val json = JSONObject(value)
    return ReadingStyle().importDisplay(json).copy(
        paper = json.optInt("paper").coerceIn(0, 2),
        compact = json.optBoolean("compact"),
        markOnOpen = json.optBoolean("markOnOpen", true),
        recommend = json.optBoolean("recommend", true),
        markOnScroll = json.optBoolean("markOnScroll"),
        swipeNext = json.optBoolean("pullToSwitchArticle", json.optBoolean("swipeNext", true)),
        shareLinkOnly = json.optBoolean("shareLinkOnly"),
        preferFull = json.optBoolean("preferFull"),
        autoImages = json.optBoolean("autoImages", json.optBoolean("flowArticleListImage", true)),
        autoFull = json.optBoolean("autoFull", true),
        voteDays = json.optInt("voteDays").takeIf { it in InterestEngine.durations } ?: 7,
        readSpeed = json.optDouble("readSpeed", 1.0).toFloat().coerceIn(.6f, 2f),
    )
}
