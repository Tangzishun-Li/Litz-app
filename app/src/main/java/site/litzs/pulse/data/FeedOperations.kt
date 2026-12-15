package site.litzs.pulse.data

private val number = Regex("[1-9][0-9]{0,12}")
private val channel = Regex("UC[A-Za-z0-9_-]{22}")
private val uploader = Regex("[1-9][0-9]{0,18}")

internal fun validFeedName(name: String) =
    name.length <= 48 && name.none { it.isISOControl() || it in "<>" }

internal fun FeedIndex.validCategoryName(name: String) =
    name.isNotBlank() && validFeedName(name) && '/' !in name && name.trim() != "Uncategorized" &&
        categories.none { it.title.equals(name.trim(), ignoreCase = true) }

/** The UI and the sender both verify the exact target. No fallback from a narrow action to "all". */
internal fun FeedIndex.allows(action: FeedAction): Boolean {
    if (busy || cached || feedUnavailable || !validFeedName(action.title)) return false
    val parts = action.path.split("/")
    val op = parts.first()
    val target = parts.getOrNull(1).orEmpty()
    fun key(value: String) = value.takeIf(number::matches)?.toLong()
    fun category(value: String) = key(value)?.let { id -> categories.firstOrNull { it.id == id } }
    fun feed(value: String) = key(value)?.let { id -> feeds.firstOrNull { it.id == id } }
    val source = if (op in setOf("rename", "move", "pause", "resume")) feed(target) else null
    if (op != "selected" && action.selected.isNotEmpty()) return false
    if (action.title.isNotEmpty() && op !in setOf("rename", "rename-category", "add")) return false
    return when (op) {
        "all" -> parts.size == 1 && supports("refresh") && feeds.any { !it.disabled }
        "errors" -> parts.size == 1 && supports("retry") && feeds.any { !it.disabled && it.errors > 0 }
        "selected" -> parts.size == 1 && supports("single") && action.selected.size in 1..8 &&
            action.selected.distinct().size == action.selected.size && action.selected.all { id ->
                feed(id.toString())?.let { it.errors > 0 && !it.disabled } == true
            }
        "category" -> parts.size == 2 && supports("group") && category(target) != null &&
            feeds.any { !it.disabled && it.categoryId.toString() == target }
        "rename-category" -> parts.size == 2 && supports("renameCategory") &&
            category(target)?.canRename == true && validCategoryName(action.title)
        "rename" -> parts.size == 2 && supports("rename") && source != null &&
            action.title.isNotBlank() && action.title.trim() != source.title
        "move" -> parts.size == 3 && supports("move") && source != null &&
            category(parts[2])?.let { it.id != source.categoryId } == true
        "pause", "resume" -> parts.size == 2 && supports("pause") && source != null &&
            source.disabled == (op == "resume")
        "add" -> parts.size == 4 && category(parts[3]) != null && when (target) {
            "youtube" -> supports("youtube") && channel.matches(parts[2])
            "bili" -> supports("bili") && uploader.matches(parts[2])
            else -> false
        }
        else -> parts.size == 1 && supports("single") && feed(op)?.disabled == false
    }
}

internal fun FeedIndex.commands(action: FeedAction): List<FeedAction> {
    if (!allows(action)) return emptyList()
    if (action.path != "selected") return listOf(action)
    return action.selected.map { id ->
        val feed = feeds.first { it.id == id }
        FeedAction(id.toString(), "重试「" + feed.title + "」")
    }
}

data class FeedReceipt(
    val action: FeedAction,
    val message: String,
    val failed: Boolean,
    val at: Long = System.currentTimeMillis() / 1000,
)

/** A status read is not a fetch receipt. Never claim success from a previous job's report. */
internal fun FeedAction.outcome(before: FeedIndex, after: FeedIndex): String {
    val fields = path.split("/")
    val id = fields.getOrNull(1)?.toLongOrNull()
    val source = after.feeds.firstOrNull { it.id == id }
    val verified = when (fields.first()) {
        "rename" -> source?.title == title
        "rename-category" -> after.categories.any { it.title == title } && after.categories.none { it.id == id }
        "move" -> source?.categoryId?.toString() == fields.last()
        "pause" -> source?.disabled == true
        "resume" -> source?.disabled == false
        "add" -> {
            val old = before.feeds.mapTo(hashSetOf()) { it.id }
            after.feeds.any { it.id !in old && it.kind == fields[1] && it.categoryId.toString() == fields.last() &&
                (title.isBlank() || it.title == title) }
        }
        else -> false
    }
    return when {
        after.feedUnavailable -> "已提交，暂时无法核对结果"
        after.busy -> "已提交，服务仍在处理"
        verified -> "已生效"
        fields.first() in setOf("rename", "rename-category", "move", "pause", "resume", "add") ->
            "已提交，列表尚未确认变更"
        else -> "已提交，服务器未返回抓取明细"
    }
}

internal fun FeedIndex.reportFor(path: String, previous: FeedReport?): FeedReport? =
    report?.takeIf { !feedUnavailable && !busy && it.target == path && it != previous }
