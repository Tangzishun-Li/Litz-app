package site.litzs.pulse.data

import android.content.Context
import java.security.MessageDigest
import java.util.UUID

/**
 * New private storage for explainable notification records. Existing preference files and
 * keys are left untouched; every read is scoped to one account and module visibility.
 */
internal object AlertRecordStore {
    private const val NAME = "litz-alert-records"
    private val lock = Any()

    fun scope(raw: String): String {
        if (raw.isBlank()) return ""
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun legacyKey(kind: AlertKind) = kind.name.lowercase()

    private fun key(kind: AlertKind, scope: String) =
        "s." + kind.name.lowercase() + "." + scope

    private fun kindPrefix(kind: AlertKind) =
        "s." + kind.name.lowercase() + "."

    fun nowSeconds(): Long = System.currentTimeMillis() / 1000L

    fun append(
        context: Context,
        kind: AlertKind,
        rawScope: String,
        source: String,
        outcome: AlertOutcome,
        detail: String = "",
        dataTime: Long = 0L,
        scheduledTime: Long = 0L,
        attemptTime: Long = nowSeconds(),
        active: (() -> Boolean)? = null,
    ): AlertRecord? {
        val scope = scope(rawScope)
        if (scope.isBlank()) return null
        val record = AlertRecord(
            kind = kind,
            source = source.trim().ifBlank { kind.label },
            outcome = outcome,
            detail = detail.trim(),
            dataTime = dataTime.coerceAtLeast(0L),
            scheduledTime = scheduledTime.coerceAtLeast(0L),
            attemptTime = attemptTime.coerceAtLeast(0L),
            id = UUID.randomUUID().toString(),
        )
        synchronized(lock) {
            // Re-check account/module validity while holding the store lock so a late
            // callback cannot overwrite a newer account or revive cleared records.
            if (active != null && !active()) return null
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            val k = key(kind, scope)
            val existing = prefs.getStringSet(k, emptySet()).orEmpty()
            val legacy = prefs.getStringSet(legacyKey(kind), emptySet()).orEmpty()
                .filter { it.startsWith(scope + "|") }
            val encoded = (existing + legacy + encodeAlertRecord(scope, record)).distinct()
            val next = filterAlertRecords(scope, encoded)
                .take(ALERT_RECORD_LIMIT)
                .mapTo(mutableSetOf()) { encodeAlertRecord(scope, it) }
            val edit = prefs.edit().putStringSet(k, next)
            if (prefs.contains(legacyKey(kind))) {
                val otherLegacy = prefs.getStringSet(legacyKey(kind), emptySet()).orEmpty()
                    .filterNot { it.startsWith(scope + "|") }
                if (otherLegacy.isEmpty()) edit.remove(legacyKey(kind))
                else edit.putStringSet(legacyKey(kind), otherLegacy.toSet())
            }
            edit.commit()
        }
        return record
    }

    fun read(context: Context, kind: AlertKind, rawScope: String, enabled: Boolean = true): List<AlertRecord> {
        val scope = scope(rawScope)
        if (!enabled || scope.isBlank()) return emptyList()
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            val lines = prefs.getStringSet(key(kind, scope), emptySet()).orEmpty() +
                prefs.getStringSet(legacyKey(kind), emptySet()).orEmpty()
                    .filter { it.startsWith(scope + "|") }
            return filterAlertRecords(scope, lines)
        }
    }

    /**
     * Clear stored history. Without [rawScope] this keeps its explicit manual/reset meaning:
     * all scopes of [kind], or the entire alert store when [kind] is null. With [rawScope]
     * only that account's records are removed, leaving every other account untouched.
     */
    fun clear(context: Context, kind: AlertKind? = null, rawScope: String? = null) {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            val edit = prefs.edit()
            if (rawScope == null && kind == null) {
                edit.clear()
            } else if (rawScope == null) {
                val legacy = legacyKey(kind!!)
                val prefix = kindPrefix(kind)
                prefs.all.keys.filter { it == legacy || it.startsWith(prefix) }
                    .forEach { edit.remove(it) }
            } else {
                val scope = scope(rawScope)
                if (scope.isNotBlank()) {
                    val kinds = if (kind == null) AlertKind.entries else listOf(kind)
                    for (item in kinds) {
                        edit.remove(key(item, scope))
                        val legacy = legacyKey(item)
                        if (prefs.contains(legacy)) {
                            val kept = prefs.getStringSet(legacy, emptySet()).orEmpty()
                                .filterNot { it.startsWith(scope + "|") }
                            if (kept.isEmpty()) edit.remove(legacy)
                            else edit.putStringSet(legacy, kept.toSet())
                        }
                    }
                }
            }
            edit.commit()
        }
    }
}
