package site.litzs.pulse.data

import org.json.JSONArray
import org.json.JSONObject

internal const val MUSIC_QUALITY_AUTO = "auto"
internal const val MUSIC_QUALITY_STANDARD = "standard"
internal const val MUSIC_QUALITY_HIGHER = "higher"
internal const val MUSIC_QUALITY_HIGH = "high"
internal val MUSIC_QUALITY_VALUES =
    setOf(MUSIC_QUALITY_AUTO, MUSIC_QUALITY_STANDARD, MUSIC_QUALITY_HIGHER, MUSIC_QUALITY_HIGH)
private val MUSIC_QUALITY_DISABLED = setOf("lossless")

internal fun musicQualityRank(value: String): Int = when (value) {
    MUSIC_QUALITY_STANDARD -> 1
    MUSIC_QUALITY_HIGHER -> 2
    MUSIC_QUALITY_HIGH -> 3
    else -> 0
}

internal fun musicQualityDowngraded(selected: String, actual: String): Boolean =
    selected in MUSIC_QUALITY_VALUES && selected != MUSIC_QUALITY_AUTO &&
        actual in MUSIC_QUALITY_VALUES && actual != MUSIC_QUALITY_AUTO &&
        musicQualityRank(actual) < musicQualityRank(selected)

internal fun musicQualityLabel(value: String): String = when (value) {
    MUSIC_QUALITY_AUTO -> "自动"
    MUSIC_QUALITY_STANDARD -> "标准音质 128k"
    MUSIC_QUALITY_HIGHER -> "较高品质 192k"
    MUSIC_QUALITY_HIGH -> "高品质 320k"
    else -> ""
}

internal fun musicQualityReasonText(code: String): String = when (code) {
    "upstream_unavailable" -> "当前音乐服务未声明音质能力，不能手动选档；可改用自动档"
    "account_unavailable" -> "当前网易云账号未验证此音质档位"
    "receiver_format" -> "飞牛接收端未声明支持并校验该音质格式"
    "receiver_limit" -> "飞牛接收端声明的文件大小上限不足以容纳该档位"
    "track_rights" -> "所选歌曲可用码率不足以使用该档位"
    "track_paid" -> "所选歌曲需要付费购买，未绕过限制"
    "track_preview" -> "所选歌曲仅提供试听，未下载"
    "track_limit" -> "所选歌曲超过该档位时长或大小上限"
    "track_unavailable" -> "仅网易云歌曲支持手动音质选择"
    "track_upstream" -> "暂时无法逐曲核对下载权益，仅可按自动档入库"
    else -> "当前不可选择该音质档位"
}

internal fun musicQualityIssue(detail: String): String? = when (detail) {
    "quality_rights" -> "当前账号无权下载所选音质，未降级绕过"
    "quality_paid" -> "该歌曲需要付费购买，未绕过限制"
    "quality_preview" -> "该歌曲仅提供试听，未下载"
    "quality_limit" -> "所选歌曲超出该档位的时长或接收端大小上限"
    "quality_receiver" -> "飞牛接收端不支持校验该音质格式"
    "quality_format" -> "上游返回的音频格式与所选音质不符"
    "quality_upstream" -> "上游音质校验失败，请稍后重试"
    "quality_unsupported" -> "当前服务未声明音质能力，请使用自动档"
    "quality_unavailable" -> "当前账号未验证所选音质，请改选可用档位"
    "quality_lossless_disabled" -> "本批禁用无损下载，仅支持可验证的 MP3 档位"
    else -> null
}

internal data class MusicQualityOption(
    val value: String,
    val label: String,
    val detail: String,
    val available: Boolean,
    val reason: String,
    val reasonText: String,
    val maxDuration: Int,
)

internal data class MusicQualitySupport(
    val manual: Boolean,
    val note: String,
    val options: List<MusicQualityOption>,
    val receiverFormats: List<String>,
    val accountWarning: String,
) {
    fun option(value: String): MusicQualityOption? = options.firstOrNull { it.value == value }

    companion object {
        fun parse(raw: JSONObject): MusicQualitySupport? {
            val array = raw.optJSONArray("options") ?: return null
            if (array.length() !in 1..16) return null
            val seen = hashSetOf<String>()
            val options = ArrayList<MusicQualityOption>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: return null
                val value = item.optString("value")
                if (value in MUSIC_QUALITY_DISABLED) continue
                if (value !in MUSIC_QUALITY_VALUES || !seen.add(value)) return null
                val reason = item.optString("reason").take(64)
                val available = item.optBoolean("available", false)
                val reasonText = if (available) "" else {
                    item.optString("reasonText").take(160).ifBlank { musicQualityReasonText(reason) }
                }
                options.add(
                    MusicQualityOption(
                        value = value,
                        label = musicQualityLabel(value),
                        detail = item.optString("detail").take(160),
                        available = available,
                        reason = reason,
                        reasonText = reasonText,
                        maxDuration = item.optInt("maxDuration", 0),
                    )
                )
            }
            if (options.none { it.value == MUSIC_QUALITY_AUTO && it.available }) return null
            val receiver = raw.optJSONObject("receiver")
            val formats = receiver?.optJSONArray("formats")?.let { list ->
                buildList {
                    for (i in 0 until minOf(list.length(), 8)) {
                        val value = list.optString(i)
                        if (value == "mp3" || value == "flac") add(value)
                    }
                }
            }.orEmpty()
            val account = raw.optJSONObject("account")
            return MusicQualitySupport(
                manual = raw.optBoolean("manual", false),
                note = raw.optString("note").take(160),
                options = options,
                receiverFormats = formats,
                accountWarning = account?.optString("warning").orEmpty().take(160),
            )
        }
    }
}
