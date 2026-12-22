package site.litzs.pulse.ops

// Public vocabulary is confined to the wire protocol. UI strings live with the UI.
internal data class OpsHost(
    val id: String, val reachable: Boolean, val issues: List<String>,
    val total: Long? = null, val free: Long? = null,
    val mem: Double? = null, val avail: Double? = null, val load: Double? = null,
    val logs: Double? = null, val journal: Double? = null, val cap: Double? = null,
    val checks: Int? = null, val containers: Int? = null, val pending: Int? = null,
    val rotated: Int? = null, val verified: Int? = null, val emptyBooks: Int? = null,
    val maintainedAt: Long? = null, val freedBytes: Long? = null, val retained: Int? = null,
    val services: Map<String, String> = emptyMap(), val defender: OpsDefender? = null,
)
internal data class OpsDefender(val running: Boolean, val realtime: Boolean?, val working: Double?, val cpu: Double?)
internal data class OpsBackup(
    val host: String, val group: String, val mode: String,
    val versions: Int, val pending: Int, val failed: Boolean, val empty: Boolean,
    val collectedAt: Long? = null, val uploadedAt: Long? = null, val presentAt: Long? = null,
    val verifiedAt: Long? = null, val drillAt: Long? = null, val days: Int? = null,
    val months: Int? = null, val keep: Int? = null,
)
internal data class OpsEvent(
    val seq: Long, val host: String, val code: String, val phase: String, val since: Long, val at: Long,
    val service: String? = null, val group: String? = null,
)
internal data class OpsReport(
    val checked: Long, val scheduled: Boolean, val hosts: List<OpsHost>, val backups: List<OpsBackup>,
    val issues: List<String>, val backupAt: Long? = null, val drillAt: Long? = null, val pgDrillAt: Long? = null,
)
internal data class OpsSummary(
    val now: Long, val state: String, val latest: OpsReport?, val events: List<OpsEvent>, val cursor: Long,
)
internal data class OpsPoint(
    val checked: Long, val state: String, val load: Double? = null,
    val memoryPct: Double? = null, val diskPct: Double? = null,
)
internal data class OpsPrefs(
    val enabled: Boolean = false, val card: Boolean = true, val notify: Boolean = false,
    val intervalMin: Int = 30, val repeatMin: Int = 360,
    val quietStart: Int = -1, val quietEnd: Int = -1, val offlineStart: Int = -1, val offlineEnd: Int = -1,
    val faultHigh: Boolean = false,
)
internal data class OpsView(
    val prefs: OpsPrefs = OpsPrefs(), val summary: OpsSummary? = null, val loading: Boolean = false,
    val message: String? = null, val cached: Boolean = false,
)
