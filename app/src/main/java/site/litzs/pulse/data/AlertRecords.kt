package site.litzs.pulse.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Notification decision vocabulary. It describes only what the app observed. */
internal enum class AlertKind(val label: String) {
    RSS("RSS 阅读"),
    OPS("服务器巡检"),
    QUOTA("AI 额度"),
}

internal enum class AlertOutcome(val label: String, val defaultReason: String) {
    SUBMITTED("已提交系统通知", "已调用系统通知接口；系统接受不代表用户已经看到，实际可见性未知。"),
    SUBMITTED_DELAYED("延迟后提交系统通知", "系统晚于计划时间执行；可能受省电、休眠、离线或系统调度影响，具体原因未知。"),
    QUEUED("已排队，尚未投递", "等待定时或系统调度；尚未投递，实际可见性未知。"),
    SKIPPED_FIRST_SYNC("未提醒 · 首次同步仅建立基准", "首次同步只建立基准，不补发已有内容。"),
    SKIPPED_READ("未提醒 · 定时前已读", "定时提醒到期前文章已读，不再提醒。"),
    SKIPPED_REPEAT("未提醒 · 重复间隔未到", "重复故障提醒间隔未到，本次不重复提醒。"),
    SKIPPED_QUIET("未提醒 · 静默时段", "当前处于静默时段，暂停提醒。"),
    SKIPPED_EXPECTED_OFFLINE("未提醒 · 预期离线", "当前处于预期离线时段，暂缓对应提醒。"),
    SKIPPED_DISABLED("未提醒 · 提醒或模块关闭", "提醒开关、自动同步或来源提醒未开启。"),
    SKIPPED_PERMISSION("未投递 · 未授予通知权限", "系统未授予 Litz 通知权限。"),
    SKIPPED_NOTIFICATIONS("未投递 · 应用通知关闭", "系统设置中关闭了 Litz 的应用通知。"),
    SKIPPED_CHANNEL("未投递 · 通知渠道关闭", "对应系统通知渠道已关闭。"),
    SKIPPED_UNAVAILABLE("未提醒 · 不再满足投递条件", "到期时已不在待提醒范围；无法确认的部分不会猜测。"),
    DROPPED_EXPIRED("未投递 · 已过期", "超过提醒有效期仍未投递；不推断具体原因。"),
    FAILED("投递失败", "系统通知调用失败。"),
    CLEARED("已清理通知", "对应系统通知已清理。"),
}

internal const val ALERT_RECORD_LIMIT = 80

/**
 * One local, account-scoped explanation of a notification decision.
 * Times are Unix seconds; 0 means unknown and is never replaced with a guess.
 */
internal data class AlertRecord(
    val kind: AlertKind,
    val source: String,
    val outcome: AlertOutcome,
    val detail: String = "",
    val dataTime: Long = 0L,
    val scheduledTime: Long = 0L,
    val attemptTime: Long = 0L,
    val id: String = "",
) {
    fun reasonText(): String {
        val extra = detail.trim()
        return if (extra.isEmpty()) outcome.defaultReason
        else when (outcome) {
            AlertOutcome.SUBMITTED,
            AlertOutcome.SUBMITTED_DELAYED,
            AlertOutcome.QUEUED,
            AlertOutcome.DROPPED_EXPIRED -> outcome.defaultReason + " " + extra
            else -> extra
        }
    }
}

internal fun alertVisibilityText(): String = "实际可见：未知（系统不提供用户是否看到的回执）"

private val alertTimeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm")

internal fun alertTimeText(seconds: Long): String =
    if (seconds <= 0L) "时间未知"
    else Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()).format(alertTimeFormat)

internal fun alertFieldEncode(value: String): String =
    value.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

internal fun alertFieldDecode(value: String): String? {
    if (value.length % 2 != 0 || value.any { it !in "0123456789abcdefABCDEF" }) return null
    return runCatching {
        ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }.toString(Charsets.UTF_8)
    }.getOrNull()
}

internal fun encodeAlertRecord(scope: String, record: AlertRecord): String =
    listOf(
        scope,
        record.id,
        record.kind.name,
        alertFieldEncode(record.source),
        record.outcome.name,
        alertFieldEncode(record.detail),
        record.dataTime.toString(),
        record.scheduledTime.toString(),
        record.attemptTime.toString(),
    ).joinToString("|")

internal fun decodeAlertRecord(scope: String, line: String): AlertRecord? {
    val parts = line.split('|')
    if (parts.size != 9 || parts[0] != scope) return null
    val kind = runCatching { AlertKind.valueOf(parts[2]) }.getOrNull() ?: return null
    val outcome = runCatching { AlertOutcome.valueOf(parts[4]) }.getOrNull() ?: return null
    val source = alertFieldDecode(parts[3]) ?: return null
    val detail = alertFieldDecode(parts[5]) ?: return null
    return AlertRecord(
        kind = kind,
        source = source,
        outcome = outcome,
        detail = detail,
        dataTime = parts[6].toLongOrNull() ?: 0L,
        scheduledTime = parts[7].toLongOrNull() ?: 0L,
        attemptTime = parts[8].toLongOrNull() ?: 0L,
        id = parts[1],
    )
}

internal fun filterAlertRecords(scope: String, lines: Iterable<String>): List<AlertRecord> {
    if (scope.isBlank()) return emptyList()
    return lines.mapNotNull { decodeAlertRecord(scope, it) }
        .sortedWith(
            compareByDescending<AlertRecord> { it.attemptTime }
                .thenByDescending { it.scheduledTime }
                .thenByDescending { it.dataTime }
                .thenByDescending { it.id },
        )
}
