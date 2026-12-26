package site.litzs.pulse.ops

import org.json.JSONArray
import org.json.JSONObject

internal data class OpsHistoryPage(val now: Long, val id: String, val points: List<OpsPoint>)

internal data class OpsEventsPage(val now: Long, val events: List<OpsEvent>, val more: Boolean)

/** Strict parser/encoder for the ops v1 phone reads and the local encrypted cache. */
internal object OpsProtocol {
    private val HOST_IDS = OpsPolicy.HOSTS.toSet()
    private val REPORT_HOST_IDS = OpsPolicy.HOSTS.toSet()
    private val SUMMARY_STATES = setOf("ok", "issue", "stale", "waiting", "unconfigured")
    private val EVENT_PHASES = setOf("open", "recovered")
    private val SERVICE_STATES = setOf("up", "down", "unknown", "unexpected")
    private val SERVICE_IDS = setOf(
        "web", "studio", "api", "monitor", "identity", "relay", "music", "books", "reader",
        "feeds", "database", "sync", "notify", "auth", "meter", "backup", "containers",
        "journal", "scheduler", "legacy", "other",
    )
    private val ISSUE_CODES = setOf(
        "offline", "service", "disk", "memory", "load", "log", "backup_failed", "backup_late",
        "nas", "duplicate", "clock", "defender", "container", "maintenance", "other", "stale",
    )
    private val BACKUP_GROUPS = setOf(
        "site", "release", "app", "conf", "packages", "identity", "rustdb", "capy",
        "library", "rss", "apps", "feeds", "account", "usage",
    )
    private val BACKUP_MODES = setOf("daily", "rights", "book", "change", "release", "manual")
    private val NAS_FIELDS = setOf("id", "reachable", "issues", "total", "free", "verified", "emptyBooks")
    private val SUMMARY_FIELDS = setOf("v", "now", "state", "latest", "events", "cursor")
    private val REPORT_FIELDS = setOf(
        "v", "checked", "scheduled", "hosts", "backups", "issues", "backupAt", "drillAt", "pgDrillAt",
    )
    private val HOST_FIELDS = setOf(
        "id", "reachable", "issues", "total", "free", "mem", "avail", "load", "logs", "journal",
        "cap", "checks", "containers", "pending", "rotated", "verified", "emptyBooks",
        "maintainedAt", "freedBytes", "retained", "services", "defender",
    )
    private val SERVICE_FIELDS = setOf("id", "state")
    private val DEFENDER_FIELDS = setOf("running", "realtime", "working", "cpu")
    private val BACKUP_FIELDS = setOf(
        "host", "group", "mode", "versions", "pending", "failed", "empty", "collectedAt",
        "uploadedAt", "presentAt", "verifiedAt", "drillAt", "days", "months", "keep",
    )
    private val EVENT_FIELDS = setOf("seq", "host", "code", "phase", "since", "at", "service", "group")
    private val HISTORY_FIELDS = setOf("v", "now", "id", "points")
    private val POINT_FIELDS = setOf("checked", "state", "load", "memoryPct", "diskPct")
    private val EVENTS_PAGE_FIELDS = setOf("v", "now", "events", "more")
    private const val MAX_TIME_SECONDS = 253402300799L

    private fun bytes(raw: String): Int = raw.toByteArray(Charsets.UTF_8).size

    private fun JSONObject.hasValue(name: String): Boolean = has(name) && !isNull(name)

    /** Reject unknown and explicit-null keys at every object level, including nested objects. */
    private fun strictObject(o: JSONObject, allowed: Set<String>, label: String) {
        for (key in o.keys()) {
            require(key in allowed) { "$label 含未知字段 $key" }
            require(!o.isNull(key)) { "$label 字段 $key 不能为空" }
        }
    }

    private fun JSONObject.requiredString(name: String): String {
        require(hasValue(name)) { "缺少字段 $name" }
        val value = get(name)
        require(value is String) { "字段 $name 类型无效" }
        return value as String
    }

    private fun JSONObject.optionalString(name: String): String? {
        if (!hasValue(name)) return null
        val value = get(name)
        require(value is String) { "字段 $name 类型无效" }
        return value as String
    }

    private fun JSONObject.requiredBoolean(name: String): Boolean {
        require(hasValue(name)) { "缺少字段 $name" }
        val value = get(name)
        require(value is Boolean) { "字段 $name 类型无效" }
        return value as Boolean
    }

    private fun JSONObject.optionalBoolean(name: String): Boolean? {
        if (!hasValue(name)) return null
        val value = get(name)
        require(value is Boolean) { "字段 $name 类型无效" }
        return value as Boolean
    }

    private fun JSONObject.longField(
        name: String,
        required: Boolean = false,
        range: LongRange = 0..Long.MAX_VALUE,
    ): Long? {
        if (!hasValue(name)) {
            require(!required) { "缺少字段 $name" }
            return null
        }
        val value = get(name)
        require(value is Int || value is Long) { "字段 $name 需为整数" }
        val number = (value as Number).toLong()
        require(number in range) { "字段 $name 超出范围" }
        return number
    }

    private fun JSONObject.intField(
        name: String,
        required: Boolean = false,
        range: IntRange = 0..Int.MAX_VALUE,
    ): Int? {
        val value = longField(name, required, range.first.toLong()..range.last.toLong()) ?: return null
        return value.toInt()
    }

    private fun JSONObject.doubleField(
        name: String,
        required: Boolean = false,
        min: Double = 0.0,
        max: Double = Double.MAX_VALUE,
    ): Double? {
        if (!hasValue(name)) {
            require(!required) { "缺少字段 $name" }
            return null
        }
        val value = get(name)
        require(value is Number) { "字段 $name 需为数字" }
        val number = (value as Number).toDouble()
        require(number.isFinite() && number >= min && number <= max) { "字段 $name 超出范围" }
        return number
    }

    private fun JSONObject.requiredArray(name: String): JSONArray {
        require(hasValue(name)) { "缺少字段 $name" }
        val value = get(name)
        require(value is JSONArray) { "字段 $name 类型无效" }
        return value as JSONArray
    }

    private fun JSONObject.requiredObject(name: String): JSONObject {
        require(hasValue(name)) { "缺少字段 $name" }
        val value = get(name)
        require(value is JSONObject) { "字段 $name 类型无效" }
        return value as JSONObject
    }

    private fun JSONObject.optionalObject(name: String): JSONObject? {
        if (!hasValue(name)) return null
        val value = get(name)
        require(value is JSONObject) { "字段 $name 类型无效" }
        return value as JSONObject
    }

    private fun JSONObject.optionalArray(name: String): JSONArray? {
        if (!hasValue(name)) return null
        val value = get(name)
        require(value is JSONArray) { "字段 $name 类型无效" }
        return value as JSONArray
    }

    private fun arrayObject(array: JSONArray, index: Int): JSONObject {
        val value = array.get(index)
        require(value is JSONObject) { "数组元素类型无效" }
        return value as JSONObject
    }

    private fun parseIssues(array: JSONArray): List<String> {
        val result = ArrayList<String>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val text = array.get(i) as? String ?: throw IllegalArgumentException("未知故障代码")
            require(text in ISSUE_CODES) { "未知故障代码" }
            require(seen.add(text)) { "故障代码重复" }
            result += text
        }
        return result
    }

    private fun parseEvent(o: JSONObject): OpsEvent {
        strictObject(o, EVENT_FIELDS, "事件")
        val seq = o.longField("seq", required = true, range = 1..Long.MAX_VALUE)!!
        val host = o.requiredString("host")
        require(host in HOST_IDS || host == "fleet") { "未知主机" }
        val code = o.requiredString("code")
        require(code in ISSUE_CODES) { "未知故障代码" }
        val phase = o.requiredString("phase")
        require(phase in EVENT_PHASES) { "未知事件阶段" }
        val since = o.longField("since", required = true, range = 1..MAX_TIME_SECONDS)!!
        val at = o.longField("at", required = true, range = 1..MAX_TIME_SECONDS)!!
        val service = o.optionalString("service")
        if (service != null) require(service in SERVICE_IDS) { "未知服务" }
        val group = o.optionalString("group")
        if (group != null) require(group in BACKUP_GROUPS) { "未知备份组" }
        return OpsEvent(seq, host, code, phase, since, at, service, group)
    }

    private fun parseHost(o: JSONObject): OpsHost {
        strictObject(o, HOST_FIELDS, "主机")
        val id = o.requiredString("id")
        require(id in HOST_IDS) { "未知主机" }
        val reachable = o.requiredBoolean("reachable")
        val issues = parseIssues(o.requiredArray("issues"))
        val total = o.longField("total")
        val free = o.longField("free")
        if (total != null && free != null) require(free <= total) { "free 不能超过 total" }
        if (id == "nas") {
            for (key in o.keys()) {
                require(key in NAS_FIELDS) { "NAS 不支持字段 $key" }
            }
            val verified = o.intField("verified")
            val emptyBooks = o.intField("emptyBooks")
            return OpsHost(
                id = id,
                reachable = reachable,
                issues = issues,
                total = total,
                free = free,
                verified = verified,
                emptyBooks = emptyBooks,
            )
        }
        val services = LinkedHashMap<String, String>()
        val servicesArray = o.optionalArray("services")
        if (servicesArray != null) {
            require(servicesArray.length() <= 32) { "服务项过多" }
            for (i in 0 until servicesArray.length()) {
                val item = arrayObject(servicesArray, i)
                strictObject(item, SERVICE_FIELDS, "服务")
                val serviceId = item.requiredString("id")
                require(serviceId in SERVICE_IDS) { "未知服务" }
                require(!services.containsKey(serviceId)) { "服务重复" }
                val state = item.requiredString("state")
                require(state in SERVICE_STATES) { "未知服务状态" }
                services[serviceId] = state
            }
        }
        val defender =
            o.optionalObject("defender")?.let { d ->
                require(id == "ca") { "仅 ca 支持 defender" }
                strictObject(d, DEFENDER_FIELDS, "Defender")
                val running = d.requiredBoolean("running")
                val realtime = d.optionalBoolean("realtime")
                val working = d.doubleField("working")
                val cpu = d.doubleField("cpu", max = 100.0)
                OpsDefender(running, realtime, working, cpu)
            }
        val mem = o.doubleField("mem")
        val avail = o.doubleField("avail")
        if (mem != null && avail != null) require(avail <= mem) { "avail 不能超过 mem" }
        val loadMax = if (id == "ca") 100.0 else Double.MAX_VALUE
        return OpsHost(
            id = id,
            reachable = reachable,
            issues = issues,
            total = total,
            free = free,
            mem = mem,
            avail = avail,
            load = o.doubleField("load", max = loadMax),
            logs = o.doubleField("logs"),
            journal = o.doubleField("journal"),
            cap = o.doubleField("cap"),
            checks = o.intField("checks"),
            containers = o.intField("containers"),
            pending = o.intField("pending"),
            rotated = o.intField("rotated"),
            verified = o.intField("verified"),
            emptyBooks = o.intField("emptyBooks"),
            maintainedAt = o.longField("maintainedAt", range = 1..MAX_TIME_SECONDS),
            freedBytes = o.longField("freedBytes"),
            retained = o.intField("retained"),
            services = services,
            defender = defender,
        )
    }

    private fun parseBackup(o: JSONObject): OpsBackup {
        strictObject(o, BACKUP_FIELDS, "备份")
        val host = o.requiredString("host")
        require(host in REPORT_HOST_IDS && host != "nas") { "未知备份主机" }
        val group = o.requiredString("group")
        require(group in BACKUP_GROUPS) { "未知备份组" }
        val mode = o.requiredString("mode")
        require(mode in BACKUP_MODES) { "未知备份模式" }
        val versions = o.intField("versions", required = true)!!
        val pending = o.intField("pending", required = true)!!
        val failed = o.requiredBoolean("failed")
        val empty = o.requiredBoolean("empty")
        return OpsBackup(
            host = host,
            group = group,
            mode = mode,
            versions = versions,
            pending = pending,
            failed = failed,
            empty = empty,
            collectedAt = o.longField("collectedAt", range = 1..MAX_TIME_SECONDS),
            uploadedAt = o.longField("uploadedAt", range = 1..MAX_TIME_SECONDS),
            presentAt = o.longField("presentAt", range = 1..MAX_TIME_SECONDS),
            verifiedAt = o.longField("verifiedAt", range = 1..MAX_TIME_SECONDS),
            drillAt = o.longField("drillAt", range = 1..MAX_TIME_SECONDS),
            days = o.intField("days"),
            months = o.intField("months"),
            keep = o.intField("keep"),
        )
    }

    private fun parseReport(o: JSONObject): OpsReport {
        strictObject(o, REPORT_FIELDS, "报告")
        require(o.intField("v", required = true, range = 1..1) == 1) { "不支持的报告版本" }
        val checked = o.longField("checked", required = true, range = 1..MAX_TIME_SECONDS)!!
        val scheduled = o.requiredBoolean("scheduled")
        val hostArray = o.requiredArray("hosts")
        require(hostArray.length() == REPORT_HOST_IDS.size) { "主机列表不完整" }
        val hosts = ArrayList<OpsHost>(hostArray.length())
        val seen = HashSet<String>()
        for (i in 0 until hostArray.length()) {
            val host = parseHost(arrayObject(hostArray, i))
            require(seen.add(host.id)) { "主机重复" }
            hosts += host
        }
        require(seen == REPORT_HOST_IDS) { "主机列表不完整" }
        val backupArray = o.requiredArray("backups")
        require(backupArray.length() <= 96) { "备份项过多" }
        val backups = List(backupArray.length()) { i -> parseBackup(arrayObject(backupArray, i)) }
        val issues = parseIssues(o.requiredArray("issues"))
        return OpsReport(
            checked = checked,
            scheduled = scheduled,
            hosts = hosts,
            backups = backups,
            issues = issues,
            backupAt = o.longField("backupAt", range = 1..MAX_TIME_SECONDS),
            drillAt = o.longField("drillAt", range = 1..MAX_TIME_SECONDS),
            pgDrillAt = o.longField("pgDrillAt", range = 1..MAX_TIME_SECONDS),
        )
    }

    private fun parsePoint(o: JSONObject): OpsPoint {
        strictObject(o, POINT_FIELDS, "历史点")
        val checked = o.longField("checked", required = true, range = 1..MAX_TIME_SECONDS)!!
        val state = o.requiredString("state")
        require(state in SUMMARY_STATES) { "未知历史状态" }
        return OpsPoint(
            checked = checked,
            state = state,
            load = o.doubleField("load"),
            memoryPct = o.doubleField("memoryPct", max = 100.0),
            diskPct = o.doubleField("diskPct", max = 100.0),
        )
    }

    fun parseSummary(raw: String): OpsSummary {
        require(bytes(raw) <= OpsPolicy.MAX_RESPONSE_BYTES) { "摘要响应过大" }
        val o = JSONObject(raw)
        strictObject(o, SUMMARY_FIELDS, "摘要")
        require(o.intField("v", required = true, range = 1..1) == 1) { "不支持的摘要版本" }
        val now = o.longField("now", required = true, range = 1..MAX_TIME_SECONDS)!!
        val state = o.requiredString("state")
        require(state in SUMMARY_STATES) { "未知摘要状态" }
        val cursor = o.longField("cursor", required = true)!!
        val latest = if (o.has("latest")) parseReport(o.requiredObject("latest")) else null
        val eventArray = o.requiredArray("events")
        require(eventArray.length() <= 1024) { "事件列表过长" }
        val events = List(eventArray.length()) { i -> parseEvent(arrayObject(eventArray, i)) }
        return OpsSummary(now, state, latest, events, cursor)
    }

    fun parseHistory(raw: String, requestedId: String): OpsHistoryPage {
        require(requestedId in HOST_IDS) { "未知主机" }
        require(bytes(raw) <= OpsPolicy.MAX_RESPONSE_BYTES) { "历史响应过大" }
        val o = JSONObject(raw)
        strictObject(o, HISTORY_FIELDS, "历史")
        require(o.intField("v", required = true, range = 1..1) == 1) { "不支持的历史版本" }
        val now = o.longField("now", required = true, range = 1..MAX_TIME_SECONDS)!!
        val id = o.requiredString("id")
        require(id in HOST_IDS && id == requestedId) { "历史主机不匹配" }
        val array = o.requiredArray("points")
        require(array.length() <= OpsPolicy.HISTORY_LIMIT) { "历史点过多" }
        val points = List(array.length()) { i -> parsePoint(arrayObject(array, i)) }
            .also { rows ->
                require(id != "ca" || rows.all { (it.load ?: 0.0) <= 100.0 }) { "CPU 超出范围" }
            }
            .associateBy { it.checked }.values.sortedBy { it.checked }
        return OpsHistoryPage(now, id, points)
    }

    fun parseEventsPage(raw: String, after: Long): OpsEventsPage {
        require(after >= 0) { "事件游标无效" }
        require(bytes(raw) <= OpsPolicy.MAX_RESPONSE_BYTES) { "事件响应过大" }
        val o = JSONObject(raw)
        strictObject(o, EVENTS_PAGE_FIELDS, "事件页")
        require(o.intField("v", required = true, range = 1..1) == 1) { "不支持的事件版本" }
        val now = o.longField("now", required = true, range = 1..MAX_TIME_SECONDS)!!
        val array = o.requiredArray("events")
        require(array.length() <= OpsPolicy.EVENT_PAGE_LIMIT) { "事件页超过上限" }
        val more = o.requiredBoolean("more")
        val events = List(array.length()) { i -> parseEvent(arrayObject(array, i)) }
        var previous = after
        for (event in events) {
            require(event.seq > previous) { "事件序号未递增" }
            previous = event.seq
        }
        require(!more || events.isNotEmpty()) { "事件分页无进展" }
        return OpsEventsPage(now, events, more)
    }

    fun encodeEvent(event: OpsEvent): JSONObject =
        JSONObject().apply {
            put("seq", event.seq)
            put("host", event.host)
            put("code", event.code)
            put("phase", event.phase)
            put("since", event.since)
            put("at", event.at)
            if (event.service != null) put("service", event.service)
            if (event.group != null) put("group", event.group)
        }

    fun parseCachedEvent(o: JSONObject): OpsEvent = parseEvent(o)
}
