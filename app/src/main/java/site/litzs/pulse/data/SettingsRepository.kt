package site.litzs.pulse.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.glance.appwidget.updateAll
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.widget.PcSampleWorker
import site.litzs.pulse.widget.RemoteWidget
import site.litzs.pulse.widget.WidgetRefresh

private val Context.settingsDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "remote_settings")

/** 应用设置 + 本地订阅 / 提醒 + 小组件快照。 */
data class SettingsState(
    val nodeOptions: Map<String, NodeOptions> = emptyMap(),
    val pairing: Pairing? = null,
    val fleet: Fleet? = null,
    val serverUrl: String = AppDefaults.SERVER_URL,
    val token: String = AppDefaults.TOKEN,
    val deviceId: String = AppDefaults.DEVICE_ID,
    val defaultCommand: String = AppDefaults.DEFAULT_COMMAND,
    val subscriptions: List<Subscription> = emptyList(),
    val reminders: List<Reminder> = emptyList(),
    val quotaDocument: String = "",
    val hiddenSubscriptions: Set<String> = emptySet(),
    val sampleNote: String = "",
    val loaded: Boolean = false,
    val hasRelay: Boolean = false,
    val legacyEnabled: Boolean = false,
    val rustEnabled: Boolean = false,
    val forceRelay: Boolean = true,
    val allowFiles: Boolean = true,
    val localOnly: Boolean = false,
    val localDesktop: DesktopRoute? = null,
    val servicesReady: Boolean = false,
    val serverLabels: Map<String,String> = emptyMap(),
    val quotaProviderFailures: Set<String> = emptySet(),
    val quotaProviderFailureReasons: Map<String, String> = emptyMap(),
    val quotaDocumentFailed: Boolean = false,
    val quotaAlertGenerations: Map<String, Long> = emptyMap(),
    // Local scope only. A card must never acquire a different grant after a suspension.
    val fleetAuthEpoch: Long = 0L,
    val fleetRevision: Long = 0L,
    // Rebinding an imported snapshot is an identity change even if the URI is temporary.
    val quotaDocumentEpoch: Long = 0L,
    val quotaDocumentRows: Set<String>? = null,
    val quotaDocumentMissing: Set<String> = emptySet(),
)

val SettingsState.deviceToMeasure: String
    get() = fleet?.desktop?.id.orEmpty().ifEmpty { pairing?.rustdesk.orEmpty() }

val SettingsState.savedPcMetrics: PcMetrics?
    get() = fleet?.pcMetrics?.takeIf { it.id == deviceToMeasure }

val SettingsState.desktopRoute: DesktopRoute?
    get() {
        if (!rustEnabled) return null
        val profile = pairing ?: return localDesktop
        val known = fleet?.desktop
        val id =
            profile.rustdesk.ifBlank { deviceToMeasure }.ifEmpty {
                return null
            }
        val server = profile.rustdeskServer.ifEmpty { known?.server.orEmpty() }
        val key = profile.rustdeskKey.ifEmpty { known?.key.orEmpty() }
        if (known?.id == id && known.server == server && known.key == key) return known
        return DesktopRoute(id, server, key, null, 0, 0)
    }

private const val FLEET_SERVER_NOW = "_server_now"
private const val RECEIPT_TIME = "_received_elapsed"
private const val RECEIPT_OWNER = "_receipt_owner"
// An elapsedRealtime value from another process/boot must never certify a live read.
private val receiptOwner = UUID.randomUUID().toString()

internal fun storedFleet(raw: String, elapsed: Long = android.os.SystemClock.elapsedRealtime()): Fleet {
    val value = JSONObject(raw)
    val receipt = if (value.optString(RECEIPT_OWNER) == receiptOwner)
        value.optLong(RECEIPT_TIME, 0L).takeIf { it in 1..elapsed } ?: 0L else 0L
    return Fleet.fromJson(value).copy(
        receivedElapsed = receipt,
        cached = receipt <= 0L,
    )
}

internal data class FleetMerge(
    val result: FleetSaveResult,
    val json: JSONObject?,
)

private fun fleetHighWater(raw: String?): Long {
    val previous = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return 0L
    return maxOf(
        previous.optLong(FLEET_SERVER_NOW, 0L).coerceAtLeast(0L),
        previous.optLong("now", 0L).coerceAtLeast(0L),
    )
}

/**
 * Merge one fleet response into the stored snapshot. A report older than the
 * monotonic server-time high-water mark is rejected. A report without a
 * server time (partial local fallback) may still merge its local/linked data,
 * but stores `now = 0` and never advances the high-water mark or fresh state.
 */
internal fun mergeFleet(previousRaw: String?, incoming: JSONObject, minimumNow: Long = 0L): FleetMerge {
    val previous = previousRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
    val incomingNow = incoming.optLong("now", 0L).coerceAtLeast(0L)
    val previousHigh = maxOf(minimumNow, fleetHighWater(previousRaw))
    val result = fleetSaveResult(incomingNow, previousHigh)
    if (result == FleetSaveResult.Rejected) return FleetMerge(result, null)
    val hubMissing = incoming.optBoolean("hub_missing", false)
    val localMissing = incoming.optBoolean("local_missing", false)
    val nodes = incoming.optJSONObject("nodes") ?: JSONObject().also { incoming.put("nodes", it) }
    val prior = previous?.optJSONObject("nodes")
    fun nodeTime(value: JSONObject?): Long =
        value?.let { node ->
            listOf("seen", "measured_at", "measuredAt", "collected_at", "collectedAt")
                .firstNotNullOfOrNull { key ->
                    if (node.has(key) && !node.isNull(key)) {
                        node.optLong(key, 0L).takeIf { it > 0L }
                    } else null
                } ?: 0L
        } ?: 0L
    fun keepNewer(key: String) {
        val old = prior?.optJSONObject(key) ?: return
        val fresh = nodes.optJSONObject(key)
        // An explicit offline event can arrive without a new resource sample.
        val offline = fresh != null && (fresh.optString("status") == "offline" ||
            (fresh.opt("online") == false && !fresh.has("status")))
        if (!offline && (fresh == null || nodeTime(old) > nodeTime(fresh))) nodes.put(key, old)
    }
    // linked belongs to the local /node source. Only an explicit linked object
    // from that successful response (including {}) is authoritative; source
    // unavailable or a missing field preserves the previous confirmed map.
    val incomingLinked = incoming.optJSONObject("linked")
    val finalLinked =
        if (!localMissing && incomingLinked != null) {
            incomingLinked
        } else {
            previous?.optJSONObject("linked") ?: JSONObject()
        }
    val linkedKeys =
        runCatching { parseLinks(finalLinked).keys }
            .getOrDefault(emptySet())
    incoming.put("linked", finalLinked)
    for (key in linkedKeys) keepNewer(key)
    val linkedId = Regex("n[a-f0-9]{16}")
    for (key in nodes.keys().asSequence().toList()) {
        if (key.matches(linkedId) && key !in linkedKeys) nodes.remove(key)
    }
    // Main /nodes owns the classic nodes (pc/linux/windows) and its desktop
    // records. When that source is unavailable keep its previous samples;
    // a successful response is authoritative and omitted nodes are not
    // resurrected from old data.
    val mainNodes = listOf("pc", "windows", "linux")
    if (hubMissing) {
        for (key in mainNodes) {
            prior?.optJSONObject(key)?.let { nodes.put(key, it) }
        }
    } else {
        for (key in mainNodes) {
            if (nodes.optJSONObject(key) != null) keepNewer(key)
        }
    }
    // seoul belongs to the local /node source too; local_missing preserves its
    // last sample and never lets the main response replace/remove it.
    if (localMissing) {
        nodes.remove("seoul")
        prior?.optJSONObject("seoul")?.let { nodes.put("seoul", it) }
    } else if (nodes.optJSONObject("seoul") != null) {
        keepNewer("seoul")
    }
    if (hubMissing) {
        previous?.optJSONObject("desktop")?.let { incoming.put("desktop", it) }
        previous?.optJSONObject("pc_metrics")?.let { incoming.put("pc_metrics", it) }
    } else {
        val last = previous?.optJSONObject("pc_metrics")
        if (
            last != null &&
                last.optString("id") == incoming.optJSONObject("desktop")?.optString("id") &&
                last.optLong("measured_at") >
                    (incoming.optJSONObject("pc_metrics")?.optLong("measured_at") ?: 0L)
        ) {
            incoming.put("pc_metrics", last)
        }
    }
    incoming.put("now", incomingNow)
    incoming.put(FLEET_SERVER_NOW, maxOf(previousHigh, incomingNow))
    return FleetMerge(result, incoming)
}

class SettingsRepository(context: Context) {

    private val app = context.applicationContext
    private val store = app.settingsDataStore
    private val displayKey = stringPreferencesKey("nodes_v3")

    private suspend fun editFleet(change: (MutablePreferences) -> Unit): Unit =
        FleetWrites.serialized {
            var grantChanged = false
            var sampleAdvanced = false
            store.edit { prefs ->
                val before = quotaScopeOf(prefs)
                val previousHigh = prefs[keyFleetHighWater] ?: fleetHighWater(prefs[keyFleet])
                change(prefs)
                val after = quotaScopeOf(prefs)
                grantChanged = before.copy(moduleRevision = after.moduleRevision) != after
                if (before.binding != after.binding || before.pairing.quotaAccount() != after.pairing.quotaAccount()) {
                    prefs.remove(keyFleet)
                    prefs.remove(keyFleetHighWater)
                    prefs.remove(keyFleetRevision)
                } else if (before.authEpoch != after.authEpoch) {
                    // Same account, new grant. Retain history, never its live receipt.
                    prefs[keyFleet]?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { value ->
                        prefs[keyFleet] = value.apply {
                            remove(RECEIPT_OWNER)
                            remove(RECEIPT_TIME)
                        }.toString()
                    }
                }
                sampleAdvanced = (prefs[keyFleetHighWater] ?: 0L) > previousHigh
            }
            if (grantChanged) WidgetRefresh.invalidateDevices(app)
            else if (sampleAdvanced) WidgetRefresh.clearMonitorFailure(app)
            if (grantChanged || sampleAdvanced) FleetWrites.failedReceipt.value = null
        }

    suspend fun setNode(id: String, options: NodeOptions?) {
        store.edit { prefs ->
            val obj = JSONObject(prefs[displayKey] ?: "{}")
            if (options == null) obj.remove(id) else obj.put(id, options.encode())
            prefs[displayKey] = obj.toString()
        }
    }

    suspend fun setSampleNoteForStop() {
        store.edit { it.remove(keySampleNote) }
    }

    private val keyServerUrl = stringPreferencesKey("server_url")
    private val keySampleNote = stringPreferencesKey("sample_note")
    private val keyLocal = booleanPreferencesKey("standalone")
    private val keyRust = booleanPreferencesKey("rustdesk_enabled")
    private val keyLocalRust = stringPreferencesKey("rustdesk_local")
    private fun localDesktop(prefs: Preferences): DesktopRoute? = prefs[keyLocalRust]?.let { raw ->
        runCatching {
            val o=JSONObject(raw)
            val (id,host,key)=Pairing.desktopFields(o.getString("id"),o.optString("server"),o.optString("key"))
            if(id.isBlank())null else DesktopRoute(id,host,key,null,0,0)
        }.getOrNull()
    }
    private val keyRelay = booleanPreferencesKey("rustdesk_relay")
    private val keyFiles = booleanPreferencesKey("rustdesk_transfer")
    private val keyPhone = stringPreferencesKey("authorized_installation")
    private val keyPairing = stringPreferencesKey("pulse_pairing")
    private val keyLegacyEnabled = booleanPreferencesKey("enable_legacy_relay")
    private val keyFleet = stringPreferencesKey("pulse_fleet")
    // Only one server second, scoped by the existing phone and monitoring account.
    private val keyFleetHighWater =
        androidx.datastore.preferences.core.longPreferencesKey("pulse_fleet_high_water")
    // Odd revisions suspend automatic reads until an explicit signed refresh succeeds.
    private val keyFleetRevision =
        androidx.datastore.preferences.core.longPreferencesKey("pulse_fleet_revision")

    private fun Preferences.fleetRevision() = this[keyFleetRevision] ?: 0L

    private fun Preferences.fleetBlocked(scope: QuotaScope?): Boolean =
        fleetRevision() % 2L != 0L || (scope != null && scope.fleetRevision != fleetRevision())

    private val keyToken = stringPreferencesKey("token")
    private val keyDeviceId = stringPreferencesKey("device_id")
    private val keyDefaultCommand = stringPreferencesKey("default_command")
    private val keyInvisible =
        androidx.datastore.preferences.core.stringSetPreferencesKey("quota_invisible")
    private val keyQuotaDocument = stringPreferencesKey("quota_document")
    private val keyQuotaDocumentEpoch =
        androidx.datastore.preferences.core.longPreferencesKey("quota_document_epoch")
    private val keyQuotaDocumentRows =
        androidx.datastore.preferences.core.stringSetPreferencesKey("quota_document_rows")
    private val keyQuotaDocumentMissing =
        androidx.datastore.preferences.core.stringSetPreferencesKey("quota_document_missing")
    private val keyHiddenQuotaIds =
        androidx.datastore.preferences.core.stringSetPreferencesKey("hidden_quota_ids")
    private val keyQuotaProviderFailures =
        androidx.datastore.preferences.core.stringSetPreferencesKey("quota_provider_failures")
    private val keyQuotaFailureReasons = stringPreferencesKey("quota_provider_failure_reasons")
    private val keyQuotaDocumentFailed = booleanPreferencesKey("quota_document_failed")
    private fun alertGeneration(id: String) =
        androidx.datastore.preferences.core.longPreferencesKey("quota_alert_generation_$id")
    private val keyQuotaAuthEpoch =
        androidx.datastore.preferences.core.longPreferencesKey("quota_auth_epoch")
    private val keySubscriptions = stringPreferencesKey("subscriptions")
    private val keyReminders = stringPreferencesKey("reminders")
    private val keyWidgetState = stringPreferencesKey("widget_state")

    private val safeData: Flow<Preferences> =
        store.data.catch { throwable ->
            if (throwable is IOException) {
                emit(emptyPreferences())
            } else {
                throw throwable
            }
        }

    private fun decodeFailureReasons(raw: String?): Map<String, String> =
        runCatching {
                if (raw.isNullOrBlank()) emptyMap()
                else {
                    val obj = JSONObject(raw)
                    obj.keys().asSequence().mapNotNull { key ->
                        obj.optString(key, "").trim().takeIf { it.isNotEmpty() }?.let { key to it }
                    }.toMap()
                }
            }
            .getOrDefault(emptyMap())

    private fun encodeFailureReasons(reasons: Map<String, String>): String =
        JSONObject().apply { reasons.forEach { (key, value) -> put(key, value) } }.toString()

    private fun cleanFailureReason(raw: String): String =
        raw.trim().map { if (it.isISOControl()) ' ' else it }.joinToString("").take(160)

    private fun clearProviderFailure(prefs: MutablePreferences, id: String) {
        val left = prefs[keyQuotaProviderFailures].orEmpty() - id
        if (left.isEmpty()) prefs.remove(keyQuotaProviderFailures)
        else prefs[keyQuotaProviderFailures] = left
        val reasons = decodeFailureReasons(prefs[keyQuotaFailureReasons]) - id
        if (reasons.isEmpty()) prefs.remove(keyQuotaFailureReasons)
        else prefs[keyQuotaFailureReasons] = encodeFailureReasons(reasons)
    }

    private fun setProviderFailed(prefs: MutablePreferences, id: String, reason: String) {
        val failures = prefs[keyQuotaProviderFailures].orEmpty() + id
        prefs[keyQuotaProviderFailures] = failures
        val reasons =
            decodeFailureReasons(prefs[keyQuotaFailureReasons])
                .filterKeys { it in failures }
                .toMutableMap()
        val clean = cleanFailureReason(reason)
        if (clean.isNotEmpty()) reasons[id] = clean
        if (reasons.isEmpty()) prefs.remove(keyQuotaFailureReasons)
        else prefs[keyQuotaFailureReasons] = encodeFailureReasons(reasons)
    }

    /** Explicit, credential-free allowlist. New settings are device-only until reviewed. */
    internal suspend fun portable():JSONObject {
        val prefs=safeData.first()
        return JSONObject().apply {
            for(key in listOf(displayKey,keySubscriptions,keyReminders)) prefs[key]?.let{put(key.name,it)}
            if (!has(displayKey.name)) put(displayKey.name,"{}")
            for(key in listOf(keyInvisible,keyHiddenQuotaIds)) put(key.name,JSONArray(prefs[key].orEmpty().toList()))
        }
    }
    internal suspend fun restorePortable(data:JSONObject,local:Boolean=false) {
        store.edit { prefs->
            data.optString(displayKey.name).takeIf{it.isNotBlank()}?.let{raw->
                val add=JSONObject(raw)
                val existing=if(local) JSONObject() else JSONObject(prefs[displayKey]?:"{}")
                for(id in add.keys())if(!existing.has(id) && id.matches(Regex("[a-zA-Z0-9_-]{1,50}")))
                    existing.put(id,NodeOptions.parse(add.getJSONObject(id)).encode())
                prefs[displayKey]=existing.toString()
            }
            if(data.has(keySubscriptions.name)){
                val rows=decodeSubscriptions(prefs[keySubscriptions])+decodeSubscriptions(data.getString(keySubscriptions.name))
                prefs[keySubscriptions]=encodeSubscriptions(rows.distinctBy{it.id})
            }
            if(data.has(keyReminders.name)){
                val rows=decodeReminders(prefs[keyReminders])+decodeReminders(data.getString(keyReminders.name))
                prefs[keyReminders]=encodeReminders(rows.distinctBy{it.id})
            }
            for(key in listOf(keyInvisible,keyHiddenQuotaIds)) data.optJSONArray(key.name)?.let{values->
                val hidden = List(values.length()){values.getString(it)}.toSet()
                prefs[key] = if (local) hidden else prefs[key].orEmpty() + hidden
            }
        }
    }

    internal suspend fun registered() =
        safeData.first()[keyPhone]?.let { it == PhoneIdentity.fingerprint() } == true

    internal suspend fun hasBinding() = safeData.first()[keyPhone] != null
    internal suspend fun canEnter(): Boolean {
        val prefs = safeData.first()
        return prefs[keyPhone]?.let { it == PhoneIdentity.fingerprint() } ?: (prefs[keyLocal] == true)
    }

    internal suspend fun useLocally() {
        editFleet {
            require(it[keyPhone] == null)
            it[keyLocal] = true
            bumpQuotaAuth(it)
        }
        withContext(NonCancellable) {
            ServiceProfile.bindingChanged()
            PcSampleWorker.cancelAll(app)
            setSampleNoteForStop()
            try {
                site.litzs.pulse.ops.OpsRuntime.onAuthorizationChanged(app, false)
            } finally {
                QuotaAlerts.onAuthorizationChanged(app)
            }
        }
    }

    private fun bumpQuotaAuth(prefs: MutablePreferences) {
        prefs[keyQuotaAuthEpoch] = (prefs[keyQuotaAuthEpoch] ?: 0L) + 1L
        prefs.remove(keyQuotaProviderFailures)
        prefs.remove(keyQuotaFailureReasons)
        prefs.remove(keyQuotaDocumentFailed)
    }

    private fun quotaScopeOf(prefs: Preferences) =
        QuotaScope(
            pairing = prefs[keyPairing]?.let { runCatching { Pairing.parse(it) }.getOrNull() },
            binding = prefs[keyPhone].orEmpty(),
            authEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
            moduleRevision = Part.revision.value,
            fleetRevision = prefs.fleetRevision(),
        )

    internal suspend fun quotaScope(): QuotaScope = quotaScopeOf(safeData.first())

    /** Raw account scopes of the currently bound phone, for explicit delete/unpair cleanup only. */
    private fun alertHistoryKeys(prefs: Preferences): Pair<String?, String?> {
        val pairing = prefs[keyPairing]?.let { runCatching { Pairing.parse(it) }.getOrNull() }
            ?: return null to null
        val quota = quotaAlertAccountKey(
            pairingUrl = pairing.url,
            token = pairing.token,
            binding = prefs[keyPhone].orEmpty(),
            authEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
        )
        val ops = runCatching {
            if (!ServiceProfile.routes.ready) null
            else site.litzs.pulse.ops.OpsPolicy.accountKey(
                ServiceProfile.routes.edge, pairing.url, pairing.token,
            )
        }.getOrNull()
        return quota to ops
    }

    internal suspend fun desktop(enabled: Boolean, relay: Boolean, files: Boolean, id: String? = null,
                                 server: String = "", key: String = "") {
        editFleet { prefs ->
            val prior = prefs[keyPairing]?.let(Pairing::parse)
            if (id != null) {
                if (prior!=null) prefs[keyPairing] = Pairing.fromFields(prior.url, prior.token, id, server, key, prior).encoded()
                else {
                    require(prefs[keyLocal] == true)
                    val (device,host,pub)=Pairing.desktopFields(id,server,key)
                    if(device.isBlank())prefs.remove(keyLocalRust)
                    else prefs[keyLocalRust]=JSONObject().put("id",device).put("server",host).put("key",pub).toString()
                }
            }
            prefs[keyRust] = enabled
            prefs[keyRelay] = relay
            prefs[keyFiles] = files
        }
    }

    internal suspend fun lockPhone() {
        val (oldQuotaAccount, oldOpsAccount) = alertHistoryKeys(safeData.first())
        editFleet {
            it.remove(keyLocal)
            it.remove(keyPhone)
            it.remove(keyPairing)
            it.remove(keyFleet)
            it.remove(keyFleetRevision)
            bumpQuotaAuth(it)
        }
        // A binding change can dismiss the screen and cancel its coroutine.
        withContext(NonCancellable) {
            ServiceProfile.bindingChanged()
            PcSampleWorker.cancelAll(app)
            setSampleNoteForStop()
            try {
                try {
                    CloudCache.unpair(app)
                } finally {
                    try {
                        site.litzs.pulse.ops.OpsRuntime.onAuthorizationChanged(app, false)
                    } finally {
                        try {
                            OwnedTraffic.stop(app, forget = true)
                        } finally {
                            oldOpsAccount?.let {
                                site.litzs.pulse.ops.OpsRuntime.clearAccountHistory(app, it)
                            }
                        }
                    }
                }
            } finally {
                try {
                    QuotaAlerts.onAuthorizationChanged(app)
                } finally {
                    oldQuotaAccount?.let { QuotaAlerts.clearAccountHistory(app, it) }
                }
            }
        }
    }

    internal suspend fun authorizePhone(fingerprint: String) {
        if (safeData.first()[keyPhone] != fingerprint) CloudCache.unpair(app)
        editFleet { prefs ->
            if (prefs[keyPhone] != fingerprint) {
                prefs[keyLegacyEnabled] = false
                prefs.remove(keyFleet)
            }
            // Only a different binding resets a denial. The same binding must
            // still present a newer, complete report through manual refresh.
            val known = prefs[keyPairing]?.let { runCatching { Pairing.parse(it) }.getOrNull() }
            val custom=localDesktop(prefs)
            prefs.remove(keyLocalRust)
            prefs.remove(keyLocal)
            prefs[keyPhone] = fingerprint
            // Keep the route marker for existing widgets, never persist the one-time code.
            prefs[keyPairing] = (known?.takeIf { it.url == PhoneIdentity.HUB }
                ?: Pairing(PhoneIdentity.HUB, "device-signature", custom?.id.orEmpty(),custom?.server.orEmpty(),custom?.key.orEmpty())).encoded()
            bumpQuotaAuth(prefs)
        }
        withContext(NonCancellable) {
            ServiceProfile.bindingChanged()
            PcSampleWorker.cancelAll(app)
            setSampleNoteForStop()
            try {
                try {
                    OwnedTraffic.stop(app, forget = true)
                } finally {
                    site.litzs.pulse.ops.OpsRuntime.onAuthorizationChanged(app, true)
                }
            } finally {
                QuotaAlerts.onAuthorizationChanged(app)
            }
        }
    }

    val settings: Flow<SettingsState> =
        safeData.combine(ServiceProfile.revision) { prefs, _ ->
            if (prefs[keyPhone] == null && prefs[keyLocal] != true) return@combine SettingsState(loaded = true)
            SettingsState(
                nodeOptions =
                    runCatching {
                            val opts = JSONObject(prefs[displayKey] ?: "{}")
                            opts.keys().asSequence().associateWith {
                                NodeOptions.parse(opts.getJSONObject(it))
                            }
                        }
                        .getOrDefault(emptyMap()),
                pairing = prefs[keyPairing]?.let { runCatching { Pairing.parse(it) }.getOrNull() },
                fleet = prefs[keyFleet]?.let { runCatching { storedFleet(it) }.getOrNull() },
                fleetAuthEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
                fleetRevision = prefs.fleetRevision(),
                serverUrl = prefs[keyServerUrl] ?: AppDefaults.SERVER_URL,
                token = prefs[keyToken] ?: AppDefaults.TOKEN,
                deviceId = prefs[keyDeviceId] ?: AppDefaults.DEVICE_ID,
                defaultCommand = prefs[keyDefaultCommand] ?: AppDefaults.DEFAULT_COMMAND,
                subscriptions = decodeSubscriptions(prefs[keySubscriptions]),
                quotaDocument = prefs[keyQuotaDocument].orEmpty(),
                quotaDocumentEpoch = prefs[keyQuotaDocumentEpoch] ?: 0L,
                quotaDocumentRows = prefs[keyQuotaDocumentRows],
                quotaDocumentMissing = prefs[keyQuotaDocumentMissing].orEmpty(),
                hiddenSubscriptions = prefs[keyInvisible].orEmpty(),
                quotaProviderFailures = prefs[keyQuotaProviderFailures].orEmpty(),
                quotaProviderFailureReasons = decodeFailureReasons(prefs[keyQuotaFailureReasons]),
                quotaDocumentFailed = prefs[keyQuotaDocumentFailed] == true,
                quotaAlertGenerations = AiProvider.entries.filter { it.requiresKey }.associate {
                    it.id to (prefs[alertGeneration(it.id)] ?: 0L)
                },
                reminders = decodeReminders(prefs[keyReminders]),
                sampleNote = prefs[keySampleNote].orEmpty(),
                loaded = true,
                localOnly = prefs[keyPhone] == null,
                localDesktop = localDesktop(prefs),
                servicesReady = prefs[keyPhone] != null && ServiceProfile.routes.ready,
                serverLabels = if (prefs[keyPhone] != null) ServiceProfile.labels else emptyMap(),
                rustEnabled = prefs[keyRust] ?: (ServiceProfile.migrated && prefs[keyPhone] != null),
                forceRelay = prefs[keyRelay] ?: true,
                allowFiles = prefs[keyFiles] ?: true,
                hasRelay = prefs[keyServerUrl] != null,
                legacyEnabled = prefs[keyLegacyEnabled] == true && Part.TOOLS.enabled(app),
            )
        }

    val widgetSnapshot: Flow<WidgetState> =
        safeData.map { prefs ->
            WidgetState.fromJsonString(if (prefs[keyPhone] == null) null else prefs[keyWidgetState])
        }

    suspend fun current(): SettingsState = settings.first()

    internal suspend fun networkPairing(): Pairing? {
        val pair = current().pairing ?: return null
        if (!ServiceProfile.routes.ready) ConnectionRecovery.restore(this)
        return current().pairing?.takeIf { it == pair }
    }

    // All signed monitor reads share this gate, including background widget reads.
    // The denial belongs to this phone binding, never to a desktop it manages.
    internal suspend fun readFleet(
        profile: Pairing,
        scope: QuotaScope,
        fetch: suspend (Pairing) -> String = { PulseService.nodes(it) },
        manual: Boolean = false,
        startedRevision: Int = scope.moduleRevision ?: Part.revision.value,
        attempt: Long? = null,
        routes: ServiceRoutes? = null,
    ): String {
        fun current(prefs: Preferences) =
            startedRevision == scope.moduleRevision && startedRevision == Part.revision.value &&
                (routes == null || routes == ServiceProfile.routes) &&
                Part.DEVICES.enabled(app) && scope.pairing == profile && scope == quotaScopeOf(prefs) &&
                (attempt == null || WidgetRefresh.active(app, "DEVICES", attempt))

        val prefs = safeData.first()
        if (!manual && prefs.fleetBlocked(scope)) {
            throw PulseServiceError("监控授权未通过，请检查时间和绑定后手动刷新", fleetDenied = true)
        }
        check(current(prefs))
        return try {
            fetch(profile).also { Fleet.parse(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val denied = e is PulseServiceError && e.fleetDenied
            withContext(NonCancellable + Dispatchers.IO) {
                var changed = false
                if (denied) {
                    editFleet {
                        if (!current(it) || it.fleetBlocked(scope)) return@editFleet
                        // Migrate a legacy embedded watermark before erasing the sensitive payload.
                        val high = maxOf(it[keyFleetHighWater] ?: 0L, fleetHighWater(it[keyFleet]))
                        if (high > 0L) it[keyFleetHighWater] = high
                        it.remove(keyFleet)
                        it[keyFleetRevision] = scope.fleetRevision + 1
                        changed = true
                    }
                } else FleetWrites.serialized {
                    // Feedback is process-local. A transient failure never rewrites
                    // a stored sample, and cannot demote a newer receipt.
                    val latest = safeData.first()
                    if (current(latest) && !latest.fleetBlocked(scope) &&
                        latest[keyFleet] == prefs[keyFleet]
                    ) {
                        val old = latest[keyFleet]?.let { runCatching { storedFleet(it) }.getOrNull() }
                        FleetWrites.failedReceipt.value = FleetFailure(
                            scope.authEpoch, scope.fleetRevision, Part.deviceRevision.value,
                            old?.now, old?.receivedElapsed, connectionMessage(e),
                        )
                        changed = true
                    }
                }
                if (changed) RemoteWidget().updateAll(app)
            }
            throw e
        }
    }

    internal suspend fun saveFleet(
        profile: Pairing,
        raw: String,
        scope: QuotaScope? = null,
        revision: Int? = null,
        attempt: Long? = null,
        manual: Boolean = false,
        effects: FleetEffects = FleetEffects(),
    ): FleetSaveResult =
        saveFleetInternal(profile, raw, scope, null, revision, attempt, manual, effects)

    /**
     * Commits the fleet snapshot and, only when the merge advanced the server
     * clock, the widget success snapshot in one DataStore transaction. A
     * disable/re-enable or identity change between the two writes is thus
     * impossible.
     */
    internal suspend fun saveFleetWithWidgetSnapshot(
        profile: Pairing,
        raw: String,
        scope: QuotaScope?,
        widgetMessage: String,
        revision: Int? = null,
        attempt: Long? = null,
        routes: ServiceRoutes? = null,
    ): FleetSaveResult =
        saveFleetInternal(profile, raw, scope, widgetMessage, revision, attempt, routes = routes)

    internal data class FleetTestState(
        val fleet: String?, val widget: String?, val revision: Long?, val highWater: Long?,
    )

    internal suspend fun fleetStateRawForTest(): FleetTestState =
        safeData.first().let { FleetTestState(it[keyFleet], it[keyWidgetState], it[keyFleetRevision], it[keyFleetHighWater]) }

    internal suspend fun restoreFleetStateRawForTest(state: FleetTestState) {
        editFleet { prefs ->
            val (fleet, widget, revision, highWater) = state
            if (highWater == null) prefs.remove(keyFleetHighWater) else prefs[keyFleetHighWater] = highWater
            if (revision == null) prefs.remove(keyFleetRevision) else prefs[keyFleetRevision] = revision
            if (fleet == null) prefs.remove(keyFleet) else prefs[keyFleet] = fleet
            if (widget == null) prefs.remove(keyWidgetState) else prefs[keyWidgetState] = widget
        }
    }

    private suspend fun saveFleetInternal(
        profile: Pairing,
        raw: String,
        scope: QuotaScope?,
        widgetMessage: String?,
        revision: Int?,
        attempt: Long?,
        manual: Boolean = false,
        effects: FleetEffects = FleetEffects(),
        routes: ServiceRoutes? = null,
    ): FleetSaveResult {
        var result = FleetSaveResult.Rejected
        var committed: QuotaScope? = null
        var snapshot: String? = null
        editFleet {
            if (routes != null && routes != ServiceProfile.routes) return@editFleet
            val retry = manual && scope != null && scope.fleetRevision == it.fleetRevision() &&
                it.fleetRevision() % 2L != 0L
            if (it.fleetBlocked(scope) && !retry) return@editFleet
            val currentProfile =
                it[keyPairing]?.let { value -> runCatching { Pairing.parse(value) }.getOrNull() }
            val expectedRevision = revision ?: scope?.moduleRevision
            if (
                !fleetSaveCommitAllowed(
                    moduleEnabled = Part.DEVICES.enabled(app),
                    expectedProfile = profile,
                    currentProfile = currentProfile,
                    expectedScope = scope,
                    currentPairing = currentProfile,
                    currentBinding = it[keyPhone],
                    currentAuthEpoch = it[keyQuotaAuthEpoch] ?: 0L,
                    expectedRevision = expectedRevision,
                    currentRevision = Part.revision.value,
                    attemptActive = attempt == null || WidgetRefresh.active(app, "DEVICES", attempt),
                )
            ) return@editFleet
            if (scope == null && it[keyPhone] != PhoneIdentity.fingerprint()) return@editFleet
            val incoming = JSONObject(raw)
            if (retry && (incoming.optBoolean("hub_missing") || incoming.optBoolean("local_missing") ||
                    incoming.optJSONObject("nodes") == null || incoming.optLong("now") <= 0L)) return@editFleet
            val labels =
                if (profile.url == PhoneIdentity.HUB)
                    incoming.remove("labels") as? JSONObject
                else null
            val high = it[keyFleetHighWater] ?: 0L
            val merge = mergeFleet(it[keyFleet], incoming, high)
            if (merge.result == FleetSaveResult.Rejected) return@editFleet
            // A denial erases the sample, not its timestamp. Never recreate the
            // erased payload, lift the pause or run effects from a replay.
            if ((retry || (it[keyFleet] == null && high > 0L)) && merge.result != FleetSaveResult.Advanced)
                return@editFleet
            val stored = merge.json ?: return@editFleet
            if (stored.optLong(FLEET_SERVER_NOW) > 0L) it[keyFleetHighWater] = stored.getLong(FLEET_SERVER_NOW)
            if (profile.url == PhoneIdentity.HUB)
                ServiceProfile.updateLabels(RecoveredProfile.labels(labels))
            if (retry) it[keyFleetRevision] = it.fleetRevision() + 1
            // Equal and undated replies may merge, but cannot renew a receipt.
            stored.remove(RECEIPT_OWNER)
            stored.remove(RECEIPT_TIME)
            if (merge.result == FleetSaveResult.Advanced) {
                stored.put(RECEIPT_OWNER, receiptOwner)
                stored.put(RECEIPT_TIME, android.os.SystemClock.elapsedRealtime())
            } else if (stored.optLong("now") > 0L) {
                val prior = it[keyFleet]?.let { rawValue -> JSONObject(rawValue) }
                if (prior != null && prior.optString(RECEIPT_OWNER) == receiptOwner &&
                    prior.optLong(RECEIPT_TIME) in 1..android.os.SystemClock.elapsedRealtime() &&
                    prior.optLong("now") == stored.optLong("now")
                ) {
                    stored.put(RECEIPT_OWNER, receiptOwner)
                    stored.put(RECEIPT_TIME, prior.optLong(RECEIPT_TIME))
                }
            }
            snapshot = stored.toString().also { encoded -> it[keyFleet] = encoded }
            committed = quotaScopeOf(it)
            if (merge.result == FleetSaveResult.Advanced && widgetMessage != null) {
                val base =
                    WidgetState.fromJsonString(
                        if (it[keyPhone] == null) null else it[keyWidgetState]
                    )
                it[keyWidgetState] =
                    base.copy(
                        updatedAt = System.currentTimeMillis(),
                        stationMessage = true,
                        message = widgetMessage,
                    ).toJsonString()
            }
            result = merge.result
        }
        val saved = committed ?: return result
        // IO dispatch and test barriers are outside the commit gate. Re-read the
        // exact post-merge scope (including a successful manual reauthorization).
        withContext(Dispatchers.IO) { effects.beforeCommit() }
        return FleetWrites.serialized {
            val prefs = safeData.first()
            val expectedRevision = revision ?: scope?.moduleRevision ?: saved.moduleRevision
            if (prefs.fleetBlocked(saved) || quotaScopeOf(prefs) != saved ||
                (routes != null && routes != ServiceProfile.routes) ||
                saved.pairing != profile || !Part.DEVICES.enabled(app) ||
                expectedRevision != Part.revision.value ||
                (attempt != null && !WidgetRefresh.active(app, "DEVICES", attempt))
            ) return@serialized FleetSaveResult.Rejected
            // A more recent snapshot under the same grant owns its own effects.
            if (prefs[keyFleet] != snapshot) return@serialized result
            val state = current()
            val fleet = state.fleet ?: return@serialized FleetSaveResult.Rejected
            effects.trend(app, state, fleet)
            if (expectedRevision == Part.revision.value && Part.DEVICES.enabled(app)) {
                effects.alerts(app, state, fleet)
            }
            result
        }
    }

    internal suspend fun bindingCommitAllowed(profile: Pairing, scope: QuotaScope?): Boolean {
        val prefs = safeData.first()
        val currentProfile =
            prefs[keyPairing]?.let { value -> runCatching { Pairing.parse(value) }.getOrNull() }
        if (scope == null && prefs[keyPhone] != PhoneIdentity.fingerprint()) return false
        return currentProfile == profile &&
            (scope == null ||
                scope.sameAccount(currentProfile, prefs[keyPhone], prefs[keyQuotaAuthEpoch] ?: 0L))
    }

    internal suspend fun fleetCommitAllowed(
        profile: Pairing,
        scope: QuotaScope?,
        revision: Int? = null,
        attempt: Long? = null,
    ): Boolean {
        if (!Part.DEVICES.enabled(app)) return false
        val prefs = safeData.first()
        if (prefs.fleetBlocked(scope)) return false
        val currentProfile =
            prefs[keyPairing]?.let { value -> runCatching { Pairing.parse(value) }.getOrNull() }
        val expectedRevision = revision ?: scope?.moduleRevision
        return fleetSaveCommitAllowed(
            moduleEnabled = Part.DEVICES.enabled(app),
            expectedProfile = profile,
            currentProfile = currentProfile,
            expectedScope = scope,
            currentPairing = currentProfile,
            currentBinding = prefs[keyPhone],
            currentAuthEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
            expectedRevision = expectedRevision,
            currentRevision = Part.revision.value,
            attemptActive = attempt == null || WidgetRefresh.active(app, "DEVICES", attempt),
        ) && (scope != null || prefs[keyPhone] == PhoneIdentity.fingerprint())
    }

    internal suspend fun saveFleetWidgetSnapshot(
        profile: Pairing,
        scope: QuotaScope?,
        state: WidgetState,
        revision: Int? = null,
        attempt: Long? = null,
    ): Boolean {
        var stored = false
        store.edit { prefs ->
            if (prefs.fleetBlocked(scope)) return@edit
            val currentProfile =
                prefs[keyPairing]?.let { value -> runCatching { Pairing.parse(value) }.getOrNull() }
            val expectedRevision = revision ?: scope?.moduleRevision
            if (
                !fleetSaveCommitAllowed(
                    moduleEnabled = Part.DEVICES.enabled(app),
                    expectedProfile = profile,
                    currentProfile = currentProfile,
                    expectedScope = scope,
                    currentPairing = currentProfile,
                    currentBinding = prefs[keyPhone],
                    currentAuthEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
                    expectedRevision = expectedRevision,
                    currentRevision = Part.revision.value,
                    attemptActive = attempt == null || WidgetRefresh.active(app, "DEVICES", attempt),
                )
            ) return@edit
            if (scope == null && prefs[keyPhone] != PhoneIdentity.fingerprint()) return@edit
            prefs[keyWidgetState] = state.toJsonString()
            stored = true
        }
        return stored
    }

    suspend fun sampleNote(profile: Pairing, message: String) {
        sampleNote(profile, message, null)
    }

    internal suspend fun sampleNote(
        profile: Pairing,
        message: String,
        scope: QuotaScope?,
        revision: Int? = null,
        attempt: Long? = null,
    ): Boolean {
        var stored = false
        store.edit { prefs ->
            if (prefs.fleetBlocked(scope)) return@edit
            val currentProfile =
                prefs[keyPairing]?.let { value -> runCatching { Pairing.parse(value) }.getOrNull() }
            val expectedRevision = revision ?: scope?.moduleRevision
            if (
                !fleetSaveCommitAllowed(
                    moduleEnabled = Part.DEVICES.enabled(app),
                    expectedProfile = profile,
                    currentProfile = currentProfile,
                    expectedScope = scope,
                    currentPairing = currentProfile,
                    currentBinding = prefs[keyPhone],
                    currentAuthEpoch = prefs[keyQuotaAuthEpoch] ?: 0L,
                    expectedRevision = expectedRevision,
                    currentRevision = Part.revision.value,
                    attemptActive = attempt == null || WidgetRefresh.active(app, "DEVICES", attempt),
                )
            ) return@edit
            if (scope == null && prefs[keyPhone] != PhoneIdentity.fingerprint()) return@edit
            prefs[keySampleNote] = message
            stored = true
        }
        return stored
    }

    suspend fun setLegacyEnabled(enabled: Boolean) {
        store.edit { it[keyLegacyEnabled] = enabled }
    }

    suspend fun saveConnection(serverUrl: String, token: String, deviceId: String) {
        store.edit { prefs ->
            prefs[keyServerUrl] = serverUrl.trim()
            prefs[keyToken] = token.trim()
            prefs[keyDeviceId] = deviceId.trim()
        }
    }

    suspend fun saveDefaultCommand(commandName: String) {
        store.edit { prefs -> prefs[keyDefaultCommand] = commandName.trim() }
    }

    suspend fun addSubscription(name: String, expireDate: String, note: String) {
        if (name.isBlank()) return
        store.edit { prefs ->
            val list = decodeSubscriptions(prefs[keySubscriptions]).toMutableList()
            list.add(
                Subscription(
                    id = "sub-" + UUID.randomUUID().toString().take(8),
                    name = name.trim(),
                    expireDate = expireDate.trim(),
                    note = note.trim(),
                )
            )
            prefs[keySubscriptions] = encodeSubscriptions(list)
        }
    }

    suspend fun saveSubscriptions(incoming: List<Subscription>) {
        store.edit { prefs ->
            val merged =
                decodeSubscriptions(prefs[keySubscriptions]).associateByTo(linkedMapOf()) { it.id }
            for (record in incoming) merged[record.id] = record
            prefs[keySubscriptions] = encodeSubscriptions(merged.values.toList())
        }
    }

    suspend fun importSubscriptions(
        records: List<Subscription>,
        document: String,
        reconnect: Boolean,
    ) = importQuotaRows(records, document, reconnect, null, null)

    private fun Preferences.acceptsQuotaFile(scope: QuotaScope?, epoch: Long?): Boolean {
        if (scope == null) return true
        val current = quotaScopeOf(this)
        return Part.AI.enabled(app) && scope.moduleRevision == current.moduleRevision &&
            (this[keyQuotaDocumentEpoch] ?: 0L) == epoch &&
            scope.sameAccount(current.pairing, current.binding, current.authEpoch)
    }

    internal suspend fun importQuotaRows(
        records: List<Subscription>, document: String, reconnect: Boolean, scope: QuotaScope?, epoch: Long?,
    ) {
        store.edit { prefs ->
            check(prefs.acceptsQuotaFile(scope, epoch)) { "账号或文件关联已变化，请重新选择" }
            if (reconnect) check(Part.AI.enabled(app)) { "AI 订阅已关闭" }
            else if (!Part.AI.enabled(app) || prefs[keyQuotaDocument] != document) return@edit
            val merged =
                decodeSubscriptions(prefs[keySubscriptions]).associateByTo(linkedMapOf()) { it.id }
            val hidden = if (reconnect) emptySet() else prefs[keyHiddenQuotaIds].orEmpty()
            val previousMembers = prefs[keyQuotaDocumentRows]
            if (reconnect) {
                prefs[keyQuotaDocumentEpoch] = (prefs[keyQuotaDocumentEpoch] ?: 0L) + 1L
                prefs[keyQuotaDocument] = document
                prefs.remove(keyHiddenQuotaIds)
            }
            var failures = prefs[keyQuotaProviderFailures].orEmpty()
            val members = mutableSetOf<String>()
            for (s in records) {
                if (s.id in hidden) continue
                val existing = merged[s.id]
                // An explicit import may replace an older provider sample. A routine file
                // refresh must never reclaim an ID subsequently switched to a provider.
                if (!reconnect && existing != null && existing.source != QUOTA_DOCUMENT_SOURCE) continue
                val hash = quotaDigest(s.id)
                // Re-selecting the same URI may grant a different file at the old path.
                // The "read again" action is the only way to keep its previous identity.
                val unrelated = reconnect || previousMembers?.contains(hash) == false
                val old = existing?.takeUnless { unrelated && it.source == QUOTA_DOCUMENT_SOURCE }
                val sameFile = old?.takeIf { it.source == QUOTA_DOCUMENT_SOURCE }
                if (old?.measuredAt != null && (s.measuredAt ?: 0) < old.measuredAt) {
                    if (sameFile != null) members.add(hash)
                    continue
                }
                if (s.source == QUOTA_DOCUMENT_SOURCE) members.add(hash)
                merged[s.id] =
                    s.copy(
                        expireDate = s.expireDate.ifBlank { sameFile?.expireDate.orEmpty() },
                        note = s.note.ifBlank { sameFile?.note.orEmpty() },
                    )
                failures = failures - s.id
            }
            // A partial export can omit one account. Keep its identity within this
            // grant only, and mark the old reading unusable until the row returns.
            val missing = if (reconnect || document.isBlank()) emptySet() else
                merged.values.asSequence()
                    .filter { it.source == QUOTA_DOCUMENT_SOURCE && it.id !in hidden }
                    .map { quotaDigest(it.id) }
                    .filter { it !in members && previousMembers?.contains(it) != false }.toSet()
            prefs[keyQuotaDocumentRows] = members + missing
            if (missing.isEmpty()) prefs.remove(keyQuotaDocumentMissing)
            else prefs[keyQuotaDocumentMissing] = missing
            prefs[keySubscriptions] = encodeSubscriptions(merged.values.toList())
            if (failures.isEmpty()) prefs.remove(keyQuotaProviderFailures)
            else if (failures != prefs[keyQuotaProviderFailures].orEmpty()) prefs[keyQuotaProviderFailures] = failures
            val reasons =
                decodeFailureReasons(prefs[keyQuotaFailureReasons]).filterKeys { it in failures }
            if (reasons.isEmpty()) prefs.remove(keyQuotaFailureReasons)
            else prefs[keyQuotaFailureReasons] = encodeFailureReasons(reasons)
            prefs.remove(keyQuotaDocumentFailed)
        }
    }

    internal suspend fun markQuotaDocumentFailed(
        document: String, scope: QuotaScope? = null, epoch: Long? = null,
    ) {
        store.edit { prefs ->
            if (Part.AI.enabled(app) && prefs.acceptsQuotaFile(scope, epoch) && prefs[keyQuotaDocument] == document) {
                prefs[keyQuotaDocumentFailed] = true
            }
        }
    }

    suspend fun setQuotaVisibility(
        id: String, name: String, show: Boolean, fromFile: Boolean? = null, fileEpoch: Long? = null,
    ) {
        store.edit { prefs ->
            if (fromFile != null) {
                if (!Part.AI.enabled(app)) return@edit
                val current = decodeSubscriptions(prefs[keySubscriptions]).firstOrNull { it.id == id }
                if (fromFile != (current?.source == QUOTA_DOCUMENT_SOURCE)) return@edit
                if (fromFile && (prefs[keyQuotaDocumentEpoch] ?: 0L) != fileEpoch) return@edit
            }
            val hidden = prefs[keyInvisible].orEmpty()
            prefs[keyInvisible] = if (show) hidden - id else hidden + id
            if (show) {
                val rows = decodeSubscriptions(prefs[keySubscriptions])
                if (rows.none { it.id == id })
                    prefs[keySubscriptions] = encodeSubscriptions(rows + Subscription(id, name, ""))
            }
        }
    }

    suspend fun saveProviderReading(record: Subscription) {
        saveProviderReading(record, null)
    }

    // An imported row can share an official provider ID. Routine refreshes must use its file.
    private fun Preferences.visibleProvider(row: Subscription?): Boolean =
        row != null && row.source != QUOTA_DOCUMENT_SOURCE && row.id !in this[keyInvisible].orEmpty()

    internal suspend fun visibleQuotaProviders(scope: QuotaScope): Map<String, Long> {
        val prefs = safeData.first()
        val current = quotaScopeOf(prefs)
        if (!Part.AI.enabled(app) || current.pairing == null || current.binding.isBlank() ||
            current.moduleRevision != scope.moduleRevision ||
            !scope.sameAccount(current.pairing, current.binding, current.authEpoch)) return emptyMap()
        return decodeSubscriptions(prefs[keySubscriptions]).filter { prefs.visibleProvider(it) }
            .associate { it.id to (prefs[alertGeneration(it.id)] ?: 0L) }
    }

    /** Captured only for an explicit add/connect. Never overwrite a file imported during the call. */
    internal suspend fun quotaFileEpochForReplacement(id: String): Long? {
        val prefs = safeData.first()
        return (prefs[keyQuotaDocumentEpoch] ?: 0L).takeIf {
            decodeSubscriptions(prefs[keySubscriptions]).any { it.id == id && it.source == QUOTA_DOCUMENT_SOURCE }
        }
    }

    internal suspend fun saveProviderReading(
        record: Subscription, scope: QuotaScope?, newCredential: Boolean = false,
        requireVisible: Boolean = false,
        replaceFileEpoch: Long? = null,
    ): Boolean {
        var accepted = false
        store.edit { prefs ->
            if (scope != null) {
                val current = quotaScopeOf(prefs)
                if (!Part.AI.enabled(app) ||
                    (scope.moduleRevision != null && scope.moduleRevision != current.moduleRevision) ||
                    !scope.sameAccount(current.pairing, current.binding, current.authEpoch)) {
                    return@edit
                }
            }
            val rows =
                decodeSubscriptions(prefs[keySubscriptions]).associateByTo(linkedMapOf()) { it.id }
            val existing = rows[record.id]
            if (requireVisible && !prefs.visibleProvider(existing)) return@edit
            if (existing?.source == QUOTA_DOCUMENT_SOURCE && scope != null &&
                replaceFileEpoch != (prefs[keyQuotaDocumentEpoch] ?: 0L)) return@edit
            val old = existing?.takeUnless { it.source == QUOTA_DOCUMENT_SOURCE }
            accepted = true
            if (newCredential) {
                val generation = alertGeneration(record.id)
                prefs[generation] = (prefs[generation] ?: 0L) + 1L
            }
            if (record.id in prefs[keyQuotaProviderFailures].orEmpty()) {
                clearProviderFailure(prefs, record.id)
            }
            if (!newCredential && (old?.measuredAt ?: 0) > (record.measuredAt ?: 0)) return@edit
            rows[record.id] =
                record.copy(expireDate = old?.expireDate.orEmpty(), note = old?.note.orEmpty())
            prefs[keySubscriptions] = encodeSubscriptions(rows.values.toList())
        }
        return accepted
    }

    internal suspend fun markQuotaProviderFailed(
        id: String, scope: QuotaScope, reason: String = "", requireVisible: Boolean = false,
    ) {
        store.edit { prefs ->
            if (!Part.AI.enabled(app)) return@edit
            val current = quotaScopeOf(prefs)
            if (scope.moduleRevision != null && scope.moduleRevision != current.moduleRevision) return@edit
            if (!scope.sameAccount(current.pairing, current.binding, current.authEpoch)) return@edit
            val row = decodeSubscriptions(prefs[keySubscriptions]).firstOrNull { it.id == id } ?: return@edit
            if (row.source == QUOTA_DOCUMENT_SOURCE || requireVisible && !prefs.visibleProvider(row)) return@edit
            setProviderFailed(prefs, id, reason)
        }
    }

    suspend fun unlinkQuotaDocument() = unlinkQuotaDocument(null, null)

    internal suspend fun unlinkQuotaDocument(scope: QuotaScope?, epoch: Long?) {
        store.edit {
            check(it.acceptsQuotaFile(scope, epoch)) { "账号或文件关联已变化，请重新选择" }
            it.remove(keyQuotaDocument)
            it[keyQuotaDocumentEpoch] = (it[keyQuotaDocumentEpoch] ?: 0L) + 1L
            it.remove(keyQuotaDocumentRows)
            it.remove(keyQuotaDocumentMissing)
            it.remove(keyHiddenQuotaIds)
            it.remove(keyQuotaDocumentFailed)
        }
    }

    suspend fun removeSubscription(
        id: String, expected: Subscription? = null, fileEpoch: Long? = null,
    ) {
        store.edit { prefs ->
            val rows = decodeSubscriptions(prefs[keySubscriptions])
            if (expected != null) {
                check(Part.AI.enabled(app) && expected == rows.firstOrNull { it.id == id } &&
                    (expected.source != QUOTA_DOCUMENT_SOURCE ||
                        fileEpoch == (prefs[keyQuotaDocumentEpoch] ?: 0L))) { "订阅已变化，请重新选择" }
            }
            if (!prefs[keyQuotaDocument].isNullOrBlank() &&
                (expected == null || expected.source == QUOTA_DOCUMENT_SOURCE &&
                    prefs[keyQuotaDocumentRows]?.contains(quotaDigest(id)) != false))
                prefs[keyHiddenQuotaIds] = prefs[keyHiddenQuotaIds].orEmpty() + id
            val list = rows.filterNot { it.id == id }
            prefs[keySubscriptions] = encodeSubscriptions(list)
            clearProviderFailure(prefs, id)
        }
    }

    suspend fun addReminder(title: String, time: String) {
        if (title.isBlank()) return
        store.edit { prefs ->
            val list = decodeReminders(prefs[keyReminders]).toMutableList()
            list.add(
                Reminder(
                    id = "rem-" + UUID.randomUUID().toString().take(8),
                    title = title.trim(),
                    time = time.trim(),
                )
            )
            prefs[keyReminders] = encodeReminders(list)
        }
    }

    suspend fun removeReminder(id: String) {
        store.edit { prefs ->
            val list = decodeReminders(prefs[keyReminders]).filterNot { it.id == id }
            prefs[keyReminders] = encodeReminders(list)
        }
    }

    suspend fun saveWidgetSnapshot(state: WidgetState) {
        store.edit { prefs -> prefs[keyWidgetState] = state.toJsonString() }
    }
}

private fun decodeReminders(raw: String?): List<Reminder> {
    if (raw.isNullOrBlank()) return emptyList()
    val result = mutableListOf<Reminder>()
    try {
        val array = JSONArray(raw)
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val title = item.optString("title", "")
            if (title.isBlank()) continue
            result.add(
                Reminder(
                    id = item.optString("id", "rem-" + index),
                    title = title,
                    time = item.optString("time", ""),
                )
            )
        }
    } catch (e: Exception) {
        return emptyList()
    }
    return result
}

private fun encodeReminders(list: List<Reminder>): String {
    val array = JSONArray()
    for (reminder in list) {
        array.put(
            JSONObject().apply {
                put("id", reminder.id)
                put("title", reminder.title)
                put("time", reminder.time)
            }
        )
    }
    return array.toString()
}
