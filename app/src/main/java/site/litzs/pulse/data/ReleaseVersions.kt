package site.litzs.pulse.data

/** A preview is an explicitly selected sibling build, never an automatic update. */
internal enum class PreviewChannel(val suffix: String, val title: String, val summary: String) {
    MUSIC("music", "音乐", "收藏集、播放队列和歌词"),
    READER("reader", "阅读", "书架、订阅搜书和换源"),
    INTERESTS("interests", "兴趣馆", "跨平台收藏和兴趣回顾"),
    RSS("rss", "RSS", "来源维护、健康与文章预览"),
    INTEGRATED("preview.1", "整合预览", "音乐、设备、飞牛网关与蜜蜂记账")
}

internal data class LitzVersion private constructor(
    val major: Int, val minor: Int, val patch: Int, val channel: PreviewChannel?
) {
    companion object {
        private val format = Regex("""(0|[1-9][0-9]{0,4})[.](0|[1-9][0-9]{0,4})(?:[.](0|[1-9][0-9]{0,4})(?:-([a-z]{1,10}|preview[.]1))?)?""")

        fun read(name: String): LitzVersion? {
            val (major, minor, patch, suffix) = format.matchEntire(name)?.destructured ?: return null
            val channel = if (suffix.isEmpty()) null
                else PreviewChannel.entries.find { it.suffix == suffix } ?: return null
            return LitzVersion(major.toInt(), minor.toInt(), patch.toIntOrNull() ?: 0, channel)
        }
    }

    fun compareBase(other: LitzVersion): Int =
        compareValuesBy(this, other, LitzVersion::major, LitzVersion::minor, LitzVersion::patch)

    fun isSiblingOf(other: LitzVersion) =
        channel != null && other.channel != null && channel != other.channel &&
            channel != PreviewChannel.INTEGRATED && other.channel != PreviewChannel.INTEGRATED &&
            compareBase(other) == 0

    fun eligibleFrom(current: LitzVersion): Boolean {
        val delta = compareBase(current)
        return delta > 0 || isSiblingOf(current) ||
            (delta == 0 && channel == null && current.channel != null)
    }
}

/** Equal version codes are accepted only for a deliberate, different preview of the same train. */
internal fun canInstallVersion(
    currentName: String, currentCode: Long, targetName: String, targetCode: Long,
    previewSelected: Boolean
): Boolean {
    val current = LitzVersion.read(currentName) ?: return false
    val target = LitzVersion.read(targetName) ?: return false
    if (targetCode < currentCode || !target.eligibleFrom(current)) return false
    if (target.channel == null) return !previewSelected && targetCode > currentCode
    if (!previewSelected) return false
    return if (target.isSiblingOf(current)) targetCode == currentCode else targetCode > currentCode
}
