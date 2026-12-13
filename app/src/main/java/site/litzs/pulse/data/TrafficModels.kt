package site.litzs.pulse.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class TrafficRoute(val label: String) {
    AUTO("自动"),
    PHONE("仅手机"),
    SEOUL("仅服务器"),
}

internal enum class TrafficClient(val label:String,val agent:String){
    CLASH("Clash 兼容","clash.meta/Litz-5.0 (subscription usage)"),
    GENERIC("标准","Litz/5.0 (subscription usage)"),
    SINGBOX("sing-box 兼容","sing-box/Litz-5.0 (subscription usage)");
    companion object {
        fun parse(name:String)=entries.firstOrNull{it.name==name}?:CLASH
    }
}

internal enum class LookupState(val reason: String) {
    NONE("尚未查询"),
    OK("已更新"),
    MISSING("服务商未提供流量信息"),
    LIMITED("服务商限制了查询频率，请稍后再试"),
    DENIED("服务商拒绝访问，请核对订阅或切换兼容模式"),
    AUTH("订阅凭据无效或已失效，请到服务商更新链接"),
    GONE("链接不存在或已停用，请核对订阅地址"),
    REDIRECT("链接跳转到其他站点，请填写最终订阅地址"),
    UNSUPPORTED("服务器仅支持公网 HTTPS 的 443 和 8443 端口"),
    BUSY("服务器正在处理其他请求"),
    UNAVAILABLE("暂时无法查询，稍后可再试");

    companion object {
        fun parse(s: String) = entries.firstOrNull { it.name.equals(s, true) } ?: UNAVAILABLE
    }
}

internal data class TrafficUsage(
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    val expire: Long? = null,
) {
    // Missing fields are distinct from an explicit zero (unlimited / no expiry).
    val used: Long?
        get() =
            if (upload == null || download == null) null
            else if (Long.MAX_VALUE - upload < download) Long.MAX_VALUE else upload + download

    val remaining: Long?
        get() =
            if (total == null || total == 0L) null else used?.let { (total - it).coerceAtLeast(0) }

    val fraction: Float?
        get() = remaining?.let { it.toDouble() / total!!.toDouble() }?.toFloat()?.coerceIn(0f, 1f)

    val remainingText: String
        get() =
            when {
                total == 0L -> "不限流量"
                remaining != null -> volume(remaining)
                else -> "未提供"
            }

    val provided
        get() = total != null || upload != null || download != null || expire != null

    companion object {
        private val numeric = Regex("[0-9]{1,19}")
        private val delimiter = Regex("[;,]")

        fun parse(headers: List<String>): TrafficUsage? {
            val fields = mutableMapOf<String, Long>()
            for (header in headers) {
                if (header.length > 4096) continue
                for (pair in header.split(delimiter)) {
                    val k = pair.substringBefore('=').trim().lowercase(Locale.ROOT)
                    if (k !in setOf("upload", "download", "total", "expire")) continue
                    val raw = pair.substringAfter('=', "").trim().removeSurrounding("\"")
                        .replace(Regex("[.]0+$"),"")
                    if (!numeric.matches(raw)) continue
                    var v = raw.toLongOrNull() ?: continue
                    if (k == "expire") {
                        if (v >= 1_000_000_000_000L) v /= 1000
                        if (v > 253402300799L) continue
                    }
                    if (k in fields && fields[k] != v) return null
                    fields[k] = v
                }
            }
            if (fields.isEmpty()) return null
            return TrafficUsage(
                fields["upload"],
                fields["download"],
                fields["total"],
                fields["expire"],
            )
        }
    }
}

internal data class TrafficLine(
    val id: String,
    val label: String,
    val route: TrafficRoute,
    val leadDays: Int,
    val usage: TrafficUsage = TrafficUsage(),
    val checked: Long = 0,
    val attempt: Long = 0,
    val state: LookupState = LookupState.NONE,
    val via: TrafficRoute? = null,
    val manualExpiry: Long? = null,
    val client: TrafficClient = TrafficClient.CLASH,
) {
    val expires get() = manualExpiry ?: usage.expire
    val hasError
        get() = state !in listOf(LookupState.NONE, LookupState.OK)

    fun due(now: Long): Boolean =
        expires?.let { it > 0 && it - now <= maxOf(leadDays, 3) * 86400L } == true
}

internal fun volume(amount: Long?): String {
    if (amount == null) return "未提供"
    if (amount == 0L) return "0 B"
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    var unit = 0
    var v = amount.toDouble()
    while (v >= 1024.0 && unit < units.lastIndex) {
        v /= 1024
        unit++
    }
    val value =
        String.format(Locale.ROOT, if (v >= 100) "%.1f" else "%.2f", v).trimEnd('0').trimEnd('.')
    return value + " " + units[unit]
}

internal fun expiryLabel(expire: Long?, now: Long): String {
    if (expire == null) return "期限未知"
    if (expire == 0L) return "无固定期限"
    val delta = expire - now
    return when {
        delta <= 0 -> "已到期"
        delta < 3600 -> "不足 1 小时"
        delta < 86400 -> "剩 " + (delta / 3600) + " 小时"
        else -> "剩 " + (delta / 86400) + " 天"
    }
}

internal fun expiryDate(expire: Long?): String =
    when (expire) {
        null -> "未提供"
        0L -> "无固定期限"
        else ->
            DateTimeFormatter.ofPattern("yyyy/MM/dd  HH:mm")
                .withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochSecond(expire))
    }

internal fun subscriptionAddress(raw: String): HttpUrl? {
    if (
        raw.length !in 9..3000 ||
            !raw.startsWith("https://", true) ||
            raw.any { it.isWhitespace() || it.code < 33 || it.code == 127 || it in "\\#\"" } ||
            '@' in raw.substring(8).substringBefore('/').substringBefore('?')
    )
        return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (
        !url.isHttps ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            url.fragment != null ||
            url.toString().length > 3000 ||
            url.encodedPath.startsWith("//")
    )
        return null
    return url
}

internal fun endOfTerm(start:java.time.LocalDate,days:Int,zone:ZoneId=ZoneId.systemDefault()):Long {
    require(days in 1..36500)
    return start.plusDays(days.toLong()).atStartOfDay(zone).toEpochSecond()-1L
}

internal fun reminderAt(expire: Long?, lead: Int, now: Long): List<Long> {
    if (expire == null || expire <= 0 || lead <= 0) return emptyList()
    val first = expire - lead * 86400L
    return if (expire <= now) listOf(expire) else listOf(first.coerceAtLeast(now), expire)
}
