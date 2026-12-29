package site.litzs.pulse.data

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class QuotaWindow(val label: String, val remaining: Double, val resetsAt: Long? = null)

internal fun Subscription.currentQuotaWindows(now: Long): List<QuotaWindow> =
    windows.filter { it.remaining in 0.0..100.0 && (it.resetsAt == null || it.resetsAt > now) }

internal fun List<Subscription>.nextQuotaReset(now: Long): Long? =
    asSequence().flatMap { it.currentQuotaWindows(now) }.mapNotNull { it.resetsAt }.minOrNull()

/** Binding and pairing identity captured when a quota request starts. */
internal data class QuotaScope(
    val pairing: Pairing?,
    val binding: String,
    val authEpoch: Long,
    val moduleRevision: Int? = null,
    // Only fleet reads compare this value. Quota identity remains independent.
    val fleetRevision: Long = 0L,
) {
    fun sameAccount(pairing: Pairing?, binding: String?, authEpoch: Long): Boolean =
        this.authEpoch == authEpoch &&
            this.binding == binding.orEmpty() &&
            this.pairing.quotaAccount() == pairing.quotaAccount()
}

/** Relay and desktop fields can change without changing the quota account. */
internal fun Pairing?.quotaAccount(): Pair<String, String>? =
    this?.let { it.url to it.token }

internal const val QUOTA_DOCUMENT_SOURCE = "文件导入"

/** Older linked files have no membership list until the first successful refresh. */
internal fun SettingsState.linkedQuotaRow(row: Subscription): Boolean =
    row.source == QUOTA_DOCUMENT_SOURCE && quotaDocument.isNotBlank() &&
        quotaDocumentRows?.contains(quotaDigest(row.id)) != false

/** Null is a provider, empty is an unlinked snapshot. Neither can inherit a linked file's watches. */
internal fun SettingsState.quotaWatchSource(row: Subscription): String? = when {
    row.source != QUOTA_DOCUMENT_SOURCE -> null
    linkedQuotaRow(row) -> quotaDocument
    else -> ""
}

internal val SettingsState.quotaFailures: Set<String>
    get() = if (quotaDocumentFailed || quotaDocumentMissing.isNotEmpty()) {
        quotaProviderFailures + subscriptions.filter {
            linkedQuotaRow(it) && (quotaDocumentFailed || quotaDigest(it.id) in quotaDocumentMissing)
        }.map { it.id }
    } else quotaProviderFailures

private fun String.quotaLabel(): String = buildString {
    for (ch in this@quotaLabel) {
        if (ch.isISOControl() || ch in '\u2028'..'\u202e' || ch in '\u2066'..'\u2069' ||
            ch in '\u200e'..'\u200f' || ch == '\u061c' || (isEmpty() && ch.isWhitespace())) continue
        append(ch)
        if (length == 48) break
    }
}.dropLastWhile { it.isWhitespace() || it.isHighSurrogate() }.ifBlank { "AI 账号" }

/** Match the rendered label, including truncation, and keep the ordinal independent of visibility. */
internal fun SettingsState.quotaAccountName(row: Subscription): String {
    val label = row.name.quotaLabel()
    val index = subscriptions.indexOfFirst { it.id == row.id }
    if (index < 0 || subscriptions.none { it.id != row.id && it.name.quotaLabel() == label }) return label
    val suffix = " · ${index + 1}"
    var name = label + suffix
    // A user-supplied name may already contain that suffix.
    while (subscriptions.any { it.name.quotaLabel() == name }) name += suffix
    return name
}

val quotaDateFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

fun parseQuotaTime(value: String): Long =
    LocalDateTime.parse(value, quotaDateFormat).atZone(ZoneId.systemDefault()).toEpochSecond()

fun quotaTime(epoch: Long): String =
    Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()).format(quotaDateFormat)

fun conciseTime(epoch: Long): String = quotaTime(epoch).substring(5)

fun validBalance(value: String) = value.matches(Regex("-?[0-9]{1,18}(\\.[0-9]{1,18})?"))

fun quotaPercent(value: Double) =
    java.math.BigDecimal.valueOf(value)
        .setScale(1, java.math.RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString() + "%"

fun resetHint(epoch: Long?, now: Long): String {
    if (epoch == null) return ""
    val delta = epoch - now
    if (delta <= 0) return "已到重置时间"
    val minutes = (delta + 59) / 60
    return when {
        minutes >= 1440 -> "${minutes/1440}天${minutes/60%24}小时后重置"
        minutes >= 60 -> "${minutes/60}小时${minutes%60}分后重置"
        else -> "${minutes}分钟后重置"
    }
}

private fun JSONObject.record(fallback: String): Subscription {
    val list = optJSONArray("windows") ?: JSONArray()
    require(list.length() <= 12) { "每项服务最多支持 12 个额度周期" }
    val windows =
        (0 until list.length()).map { i ->
            val obj = list.getJSONObject(i)
            val value = obj.getDouble("remaining")
            require(value.isFinite() && value in 0.0..100.0) { "剩余额度须在 0 到 100 之间" }
            val label = obj.getString("label").trim()
            require(label.isNotEmpty() && label.length <= 30) { "请填写额度周期" }
            val reset =
                if (obj.isNull("resetsAt")) null
                else obj.getLong("resetsAt").also { require(it in 1..253402300799L) { "重置时间无效" } }
            QuotaWindow(label, value, reset)
        }
    val balance = optString("balance", "").trim()
    val currency = optString("currency", "").trim().uppercase(Locale.ROOT)
    require(balance.isEmpty() || (validBalance(balance) && currency.matches(Regex("[A-Z]{3}")))) {
        "余额需要有效的金额和三位币种"
    }
    val name = getString("name").trim()
    val id = optString("id", fallback).trim()
    require(name.isNotEmpty() && id.isNotEmpty()) { "服务名称或 ID 为空" }
    val measured =
        if (isNull("measuredAt")) null
        else getLong("measuredAt").also { require(it in 1..253402300799L) { "采样时间无效" } }
    return Subscription(
        id,
        name,
        optString("expireDate", ""),
        optString("note", ""),
        windows,
        balance,
        currency,
        measured,
        optString("source", ""),
        optString("providerDetail", ""),
    )
}

internal fun decodeSubscriptions(raw: String?): List<Subscription> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until array.length()).mapNotNull { i ->
        runCatching { array.getJSONObject(i).record("sub-$i") }.getOrNull()
    }
}

internal fun encodeSubscriptions(list: List<Subscription>): String =
    JSONArray()
        .apply {
            list.forEach { s ->
                put(
                    JSONObject().apply {
                        put("id", s.id)
                        put("name", s.name)
                        put("expireDate", s.expireDate)
                        put("note", s.note)
                        put("balance", s.balance)
                        put("currency", s.currency)
                        put("measuredAt", s.measuredAt)
                        put("source", s.source)
                        put("providerDetail", s.providerDetail)
                        put(
                            "windows",
                            JSONArray().apply {
                                s.windows.forEach { w ->
                                    put(
                                        JSONObject().apply {
                                            put("label", w.label)
                                            put("remaining", w.remaining)
                                            put("resetsAt", w.resetsAt)
                                        }
                                    )
                                }
                            },
                        )
                    }
                )
            }
        }
        .toString()

fun importQuotaSnapshot(raw: String): List<Subscription> {
    val doc = JSONObject(raw)
    require(doc.getInt("version") == 1) { "不支持此文件版本" }
    val array = doc.getJSONArray("subscriptions")
    require(array.length() in 1..100) { "请提供 1 至 100 项服务" }
    val result =
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            require(!item.isNull("id")) { "每项服务需要固定 ID" }
            val s = item.record("").copy(source = QUOTA_DOCUMENT_SOURCE)
            require(
                s.expireDate.isBlank() || runCatching { LocalDate.parse(s.expireDate) }.isSuccess
            ) {
                "到期日期无效"
            }
            require((s.windows.isEmpty() && s.balance.isEmpty()) || s.measuredAt != null) {
                "额度或余额需要采样时间 measuredAt"
            }
            s
        }
    require(result.distinctBy { it.id }.size == result.size) { "文件中有重复的服务 ID" }
    return result
}

fun quotaPeriod(raw: String): String =
    when (raw) {
        "7d" -> "每周额度（7 天）"
        "5h" -> "5 小时额度"
        "月度" -> "每月额度"
        "周期" -> "本期积分"
        else ->
            when {
                raw.endsWith("min") && raw.dropLast(3).toIntOrNull() != null ->
                    raw.dropLast(3) + " 分钟额度"
                raw.endsWith("h") && raw.dropLast(1).toIntOrNull() != null ->
                    raw.dropLast(1) + " 小时额度"
                raw.endsWith("d") && raw.dropLast(1).toIntOrNull() != null ->
                    raw.dropLast(1) + " 天额度"
                raw.endsWith("w") && raw.dropLast(1).toIntOrNull() != null ->
                    raw.dropLast(1) + " 周额度"
                else -> raw
            }
    }
