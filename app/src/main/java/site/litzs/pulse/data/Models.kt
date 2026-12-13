package site.litzs.pulse.data

import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 默认值（首次启动时使用，用户可在设置页修改）。 */
object AppDefaults {
    val SERVER_URL: String get() = ServiceProfile.previous("relay")
    const val TOKEN: String = ""
    val DEVICE_ID: String get() = ServiceProfile.previous("pc")
    const val DEFAULT_COMMAND: String = "preset_1"
}

/** WebSocket 连接状态。 */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

/** 协议层错误（code 对应 docs/PROTOCOL.md §10）。 */
class RemoteException(
    val code: String,
    override val message: String,
) : Exception(message)

/** AI 订阅（本地维护，仅用于展示与到期提醒）。 */
data class Subscription(
    val id: String,
    val name: String,
    val expireDate: String,
    val note: String = "",
    val windows: List<QuotaWindow> = emptyList(),
    val balance: String = "",
    val currency: String = "",
    val measuredAt: Long? = null,
    val source: String = "",
    val providerDetail: String = "",
)

/** 今日提醒（本地维护，time 形如 "09:30"）。 */
data class Reminder(
    val id: String,
    val title: String,
    val time: String,
)

/** docs/PROTOCOL.md §9 system_info 的数据结构。 */
data class SystemStatus(
    val hostname: String = "",
    val platform: String = "",
    val osVersion: String = "",
    val uptimeSec: Long = 0L,
    val cpuPercent: Float = 0f,
    val cpuCount: Int = 0,
    val memoryTotalGb: Double = 0.0,
    val memoryUsedGb: Double = 0.0,
    val memoryPercent: Float = 0f,
    val diskTotalGb: Double = 0.0,
    val diskUsedGb: Double = 0.0,
    val diskPercent: Float = 0f,
    val netRxMbps: Double = 0.0,
    val netTxMbps: Double = 0.0,
    val ts: Long = 0L,
) {
    companion object {
        fun fromJson(json: JSONObject?): SystemStatus {
            if (json == null) return SystemStatus()
            return SystemStatus(
                hostname = json.optString("hostname", ""),
                platform = json.optString("platform", ""),
                osVersion = json.optString("os_version", ""),
                uptimeSec = json.optLong("uptime_sec", 0L),
                cpuPercent = json.optDouble("cpu_percent", 0.0).toFloat(),
                cpuCount = json.optInt("cpu_count", 0),
                memoryTotalGb = json.optDouble("memory_total_gb", 0.0),
                memoryUsedGb = json.optDouble("memory_used_gb", 0.0),
                memoryPercent = json.optDouble("memory_percent", 0.0).toFloat(),
                diskTotalGb = json.optDouble("disk_total_gb", 0.0),
                diskUsedGb = json.optDouble("disk_used_gb", 0.0),
                diskPercent = json.optDouble("disk_percent", 0.0).toFloat(),
                netRxMbps = json.optDouble("net_rx_mbps", 0.0),
                netTxMbps = json.optDouble("net_tx_mbps", 0.0),
                ts = json.optLong("ts", 0L),
            )
        }
    }
}

/** 小组件快照（DataStore 里存 JSON，Glance / ActionCallback 共用）。 */
data class WidgetState(
    val stationMessage: Boolean = false,
    val online: Boolean = false,
    val hostname: String = "",
    val cpuPercent: Float = 0f,
    val memoryPercent: Float = 0f,
    val diskPercent: Float = 0f,
    val subscriptionName: String = "",
    val subscriptionDaysLeft: Int = NO_SUBSCRIPTION,
    val reminderText: String = "",
    val updatedAt: Long = 0L,
    val message: String = "尚未同步，点按按钮刷新",
) {
    fun toJsonString(): String = JSONObject().apply {
        put("stationMessage", stationMessage)
        put("online", online)
        put("hostname", hostname)
        put("cpuPercent", cpuPercent.toDouble())
        put("memoryPercent", memoryPercent.toDouble())
        put("diskPercent", diskPercent.toDouble())
        put("subscriptionName", subscriptionName)
        put("subscriptionDaysLeft", subscriptionDaysLeft)
        put("reminderText", reminderText)
        put("updatedAt", updatedAt)
        put("message", message)
    }.toString()

    companion object {
        const val NO_SUBSCRIPTION = -999

        fun fromJsonString(raw: String?): WidgetState {
            if (raw.isNullOrBlank()) return WidgetState()
            return try {
                val json = JSONObject(raw)
                WidgetState(
                    stationMessage = json.optBoolean("stationMessage"),
                    online = json.optBoolean("online", false),
                    hostname = json.optString("hostname", ""),
                    cpuPercent = json.optDouble("cpuPercent", 0.0).toFloat(),
                    memoryPercent = json.optDouble("memoryPercent", 0.0).toFloat(),
                    diskPercent = json.optDouble("diskPercent", 0.0).toFloat(),
                    subscriptionName = json.optString("subscriptionName", ""),
                    subscriptionDaysLeft = json.optInt("subscriptionDaysLeft", NO_SUBSCRIPTION),
                    reminderText = json.optString("reminderText", ""),
                    updatedAt = json.optLong("updatedAt", 0L),
                    message = json.optString("message", ""),
                )
            } catch (e: Exception) {
                WidgetState()
            }
        }
    }
}

/** 解析 "yyyy-MM-dd"，失败返回 null。 */
fun parseExpireDate(raw: String): LocalDate? = try {
    LocalDate.parse(raw.trim())
} catch (e: Exception) {
    null
}

/** 剩余天数：负数代表已过期；无法解析日期返回 null。 */
fun Subscription.daysLeft(today: LocalDate = LocalDate.now()): Int? {
    val date = parseExpireDate(expireDate) ?: return null
    return ChronoUnit.DAYS.between(today, date).toInt()
}

/** 到期日最早的一条订阅（含已过期），没有可解析日期的订阅时返回 null。 */
fun nearestSubscription(
    subscriptions: List<Subscription>,
    today: LocalDate = LocalDate.now(),
): Pair<Subscription, Int>? {
    var best: Subscription? = null
    var bestDate: LocalDate? = null
    var bestDays = 0
    for (subscription in subscriptions) {
        val date = parseExpireDate(subscription.expireDate) ?: continue
        if (bestDate == null || date.isBefore(bestDate)) {
            bestDate = date
            best = subscription
            bestDays = ChronoUnit.DAYS.between(today, date).toInt()
        }
    }
    return best?.let { it to bestDays }
}
