package site.litzs.pulse.widget

import android.content.Context
import android.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import kotlin.math.*
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

internal enum class RefreshPhase { IDLE, REFRESHING, SUCCESS, FAILED, STALE, MISSING }

internal data class RefreshNotice(
    val phase: RefreshPhase,
    val label: String,
    val dataAt: Long = 0L,
) {
    val visible: Boolean
        get() = phase == RefreshPhase.REFRESHING || phase == RefreshPhase.FAILED ||
            phase == RefreshPhase.STALE || phase == RefreshPhase.MISSING
    val short: String
        get() = when (phase) {
            RefreshPhase.REFRESHING -> "更新中"
            RefreshPhase.FAILED -> "刷新失败"
            RefreshPhase.STALE, RefreshPhase.MISSING -> "待更新"
            else -> ""
        }
}

/** Bounded refresh feedback: explicit result or this card's changed data, never another card's update. */
internal object WidgetRefresh {
    const val PENDING_SECONDS = 20L
    const val FAILURE_SECONDS = 60L
    private const val STORE = "widget-refresh"
    private fun prefs(c: Context) = c.getSharedPreferences(STORE, 0)

    fun classify(
        now: Long,
        dataAt: Long,
        pendingAt: Long = 0L,
        doneAt: Long = 0L,
        doneOk: Boolean? = null,
        failed: Boolean = false,
        staleAfter: Long = 6 * 3600L,
        dataAdvanced: Boolean = false,
        pendingSeconds: Long = PENDING_SECONDS,
    ): RefreshNotice {
        if (pendingAt > 0L) {
            if (doneAt >= pendingAt) {
                if (doneOk == true && !failed) return RefreshNotice(RefreshPhase.SUCCESS, "", dataAt)
                if (doneOk == false) {
                    if (!failed && dataAdvanced) return RefreshNotice(RefreshPhase.SUCCESS, "", dataAt)
                    if (now <= doneAt + FAILURE_SECONDS) {
                        return RefreshNotice(RefreshPhase.FAILED, "刷新失败", dataAt)
                    }
                    // Once the short failure notice expires, show the cached value state again.
                }
            } else {
                if (!failed && dataAdvanced) return RefreshNotice(RefreshPhase.SUCCESS, "", dataAt)
                if (now >= pendingAt && now - pendingAt <= pendingSeconds.coerceAtLeast(1L)) {
                    return RefreshNotice(RefreshPhase.REFRESHING, "更新中", dataAt)
                }
                val timeoutAt = pendingAt + pendingSeconds.coerceAtLeast(1L)
                if (now <= timeoutAt + FAILURE_SECONDS) {
                    return RefreshNotice(RefreshPhase.FAILED, "刷新失败", dataAt)
                }
                // A timed-out pending click also auto-recovers to the cached state.
            }
        }
        if (failed) return RefreshNotice(RefreshPhase.FAILED, "上次记录", dataAt)
        if (dataAt <= 0L) return RefreshNotice(RefreshPhase.MISSING, "待更新", 0L)
        if (now > dataAt && now - dataAt > staleAfter) return RefreshNotice(RefreshPhase.STALE, "待更新", dataAt)
        return RefreshNotice(RefreshPhase.IDLE, "", dataAt)
    }

    fun beginAllowed(now: Long, pendingAt: Long, doneAt: Long, pendingSeconds: Long): Boolean {
        if (pendingAt <= 0L) return true
        if (doneAt >= pendingAt) return true
        if (now < pendingAt) return true
        return now - pendingAt > pendingSeconds.coerceAtLeast(1L)
    }

    fun matchesAttempt(current: Long, attempt: Long?): Boolean =
        attempt == null || current == attempt

    @Synchronized
    fun begin(
        c: Context,
        key: String,
        now: Long,
        pendingSeconds: Long = PENDING_SECONDS,
        dataAt: Long = -1L,
        dataToken: String? = null,
        explicitCompletion: Boolean = false,
    ): Boolean {
        val p = prefs(c)
        val pending = p.getLong("$key.pending", 0L)
        val done = p.getLong("$key.done", 0L)
        val window = p.getLong("$key.window", PENDING_SECONDS)
        if (!beginAllowed(now, pending, done, window)) return false
        val attempt = p.getLong("$key.attempt", 0L) + 1L
        val edit = p.edit()
            .putLong("$key.attempt", attempt)
            .remove("$key.monitorFailure")
            .putLong("$key.pending", now)
            .putLong("$key.done", 0L)
            .putLong("$key.ok", -1L)
            .putLong("$key.window", pendingSeconds.coerceAtLeast(1L))
            .putLong("$key.baseAt", dataAt)
        if (dataToken != null) edit.putString("$key.baseToken", dataToken)
        else edit.remove("$key.baseToken")
        if (explicitCompletion) edit.putBoolean("$key.explicit", true)
        else edit.remove("$key.explicit")
        edit.apply()
        return true
    }

    @Synchronized
    fun currentAttempt(c: Context, key: String): Long = prefs(c).getLong("$key.attempt", 0L)

    // A click takes this counter before suspending for DataStore. The repository
    // advances it under the fleet commit gate on every authorization transition.
    @Synchronized
    fun invalidateDevices(c: Context) {
        clear(c, "DEVICES")
        prefs(c).edit().putLong("DEVICES.attempt", currentAttempt(c, "DEVICES") + 1L).apply()
    }

    data class DeviceAttempt(val id: Long, val previous: Map<String, Any?>)

    @Synchronized
    fun beginDevices(c: Context, expected: Long, token: String, window: Long): DeviceAttempt? {
        if (currentAttempt(c, "DEVICES") != expected) return null
        val before = snapshot(c, "DEVICES")
        if (!begin(c, "DEVICES", System.currentTimeMillis() / 1000, window,
                dataToken = token, explicitCompletion = true)) return null
        return DeviceAttempt(currentAttempt(c, "DEVICES"), before)
    }

    @Synchronized
    fun active(
        c: Context,
        key: String,
        attempt: Long?,
        now: Long = System.currentTimeMillis() / 1000,
    ): Boolean {
        val p = prefs(c)
        val pending = p.getLong("$key.pending", 0L)
        if (pending <= 0L) return false
        val current = p.getLong("$key.attempt", 0L)
        if (!matchesAttempt(current, attempt)) return false
        val done = p.getLong("$key.done", 0L)
        // Completed display state stays readable until notice clears it.
        if (done >= pending) return true
        val window = p.getLong("$key.window", PENDING_SECONDS)
        val explicit = p.getBoolean("$key.explicit", false)
        if (!refreshActiveAttempt(current, attempt, explicit)) return false
        if (refreshPendingExpired(pending, window, now)) {
            clear(c, key)
            return false
        }
        return true
    }

    fun snapshot(c: Context, key: String): Map<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        for ((name, value) in prefs(c).all) {
            if (name.startsWith("$key.") && name != "$key.attempt") result[name] = value
        }
        return result
    }

    @Synchronized
    fun restore(c: Context, key: String, snapshot: Map<String, Any?>, attempt: Long? = null) {
        if (attempt != null && !active(c, key, attempt)) return
        if (attempt != null && snapshot["$key.monitorFailure"] == true && FleetWrites.failedReceipt.value == null) {
            clear(c, key)
            return
        }
        val p = prefs(c)
        val currentAttempt = p.getLong("$key.attempt", 0L)
        val edit = p.edit()
        for (name in p.all.keys.filter { it.startsWith("$key.") && it != "$key.attempt" }) {
            edit.remove(name)
        }
        for ((name, value) in snapshot) {
            if (name == "$key.attempt") continue
            when (value) {
                is String -> edit.putString(name, value)
                is Long -> edit.putLong(name, value)
                is Int -> edit.putInt(name, value)
                is Boolean -> edit.putBoolean(name, value)
                is Float -> edit.putFloat(name, value)
                is Set<*> -> edit.putStringSet(name, value.filterIsInstance<String>().toSet())
            }
        }
        // The attempt counter is monotonic: restoring display state must never
        // make an older request's attempt match again.
        edit.putLong("$key.attempt", currentAttempt)
        edit.apply()
    }

    @Synchronized
    fun abandon(c: Context, key: String, attempt: Long?) {
        val p = prefs(c)
        if (!matchesAttempt(p.getLong("$key.attempt", 0L), attempt)) return
        clear(c, key)
    }

    @Synchronized
    fun complete(c: Context, key: String, ok: Boolean, now: Long, attempt: Long? = null,
                 monitorFailure: Boolean = false) {
        val p = prefs(c)
        val pending = p.getLong("$key.pending", 0L)
        if (pending <= 0L) return
        val done = p.getLong("$key.done", 0L)
        if (done >= pending) return
        if (!refreshCompletionAttempt(p.getLong("$key.attempt", 0L), attempt)) return
        val window = p.getLong("$key.window", PENDING_SECONDS)
        if (refreshPendingExpired(pending, window, now)) {
            clear(c, key)
            return
        }
        val edit = p.edit().putLong("$key.done", now).putLong("$key.ok", if (ok) 1L else 0L)
        if (!ok && monitorFailure) edit.putBoolean("$key.monitorFailure", true)
        edit.apply()
    }

    // A newer reading supersedes an earlier monitor error, never an in-flight
    // click or the result of an independent on-demand PC sample.
    @Synchronized
    fun clearMonitorFailure(c: Context) {
        if (prefs(c).getBoolean("DEVICES.monitorFailure", false)) clear(c, "DEVICES")
    }

    @Synchronized
    fun clear(c: Context, key: String) {
        prefs(c).edit().remove("$key.pending").remove("$key.done").remove("$key.ok")
            .remove("$key.window").remove("$key.baseAt").remove("$key.baseToken")
            .remove("$key.explicit").remove("$key.monitorFailure").apply()
    }

    @Synchronized
    fun notice(
        c: Context,
        key: String,
        now: Long,
        dataAt: Long,
        failed: Boolean = false,
        staleAfter: Long = 6 * 3600L,
        dataToken: String? = null,
    ): RefreshNotice {
        val p = prefs(c)
        val pending = p.getLong("$key.pending", 0L)
        val done = p.getLong("$key.done", 0L)
        val okRaw = p.getLong("$key.ok", -1L)
        val window = p.getLong("$key.window", PENDING_SECONDS)
        val baseAt = p.getLong("$key.baseAt", -1L)
        val baseToken = p.getString("$key.baseToken", null)
        val explicitCompletion = p.getBoolean("$key.explicit", false)
        val ok = when (okRaw) {
            1L -> true
            0L -> false
            else -> null
        }
        val dataAdvanced =
            refreshDataAdvanced(baseAt, dataAt, baseToken, dataToken, explicitCompletion)
        val result = classify(
            now, dataAt, pending, done, ok, failed, staleAfter, dataAdvanced,
            pendingSeconds = window,
        )
        if (pending > 0L) {
            val expiredFailure =
                (done >= pending && ok == false && now > done + FAILURE_SECONDS) ||
                    (done < pending && now > pending + window.coerceAtLeast(1L) + FAILURE_SECONDS)
            if (result.phase == RefreshPhase.SUCCESS || expiredFailure) clear(c, key)
        }
        return result
    }
}

internal data class WidgetVariant(val width: Float, val height: Float)

/**
 * Intermediate provider redraws may advance unrelated data, but an action that
 * commits its own result (device sample/fleet) only completes through its
 * attempt-guarded complete/abandon call.
 */
internal fun refreshDataAdvanced(
    baseAt: Long,
    dataAt: Long,
    baseToken: String?,
    dataToken: String?,
    explicitCompletion: Boolean,
): Boolean =
    !explicitCompletion &&
        ((baseAt >= 0L && dataAt > baseAt) ||
            (baseToken != null && dataToken != null && dataToken != baseToken))

/** Timeout boundary: a pending request may complete through pending + window. */
internal fun refreshPendingExpired(pendingAt: Long, pendingSeconds: Long, now: Long): Boolean =
    pendingAt > 0L && now > pendingAt + pendingSeconds.coerceAtLeast(1L)

/** A completion must carry the live non-null attempt; null is never a wildcard. */
internal fun refreshCompletionAttempt(current: Long, attempt: Long?): Boolean =
    attempt != null && current == attempt

/** Explicit actions require a matching non-null attempt even for active checks. */
internal fun refreshActiveAttempt(
    current: Long,
    attempt: Long?,
    explicitCompletion: Boolean,
): Boolean =
    if (explicitCompletion) attempt != null && current == attempt
    else attempt == null || current == attempt

internal fun refreshCanComplete(
    pendingAt: Long,
    pendingSeconds: Long,
    now: Long,
    currentAttempt: Long,
    attempt: Long?,
): Boolean =
    pendingAt > 0L &&
        !refreshPendingExpired(pendingAt, pendingSeconds, now) &&
        refreshCompletionAttempt(currentAttempt, attempt)

internal fun refreshCanBeActive(
    pendingAt: Long,
    pendingSeconds: Long,
    now: Long,
    currentAttempt: Long,
    attempt: Long?,
    explicitCompletion: Boolean,
): Boolean =
    pendingAt > 0L &&
        !refreshPendingExpired(pendingAt, pendingSeconds, now) &&
        refreshActiveAttempt(currentAttempt, attempt, explicitCompletion)

internal fun widgetDataToken(raw: String?): String = raw.orEmpty().hashCode().toString()

internal enum class ShelfRefreshOutcome { SUCCESS, UNCHANGED, FAILED }

internal fun shelfRefreshOutcome(
    workSucceeded: Boolean,
    paired: Boolean,
    hasData: Boolean,
    failedState: Boolean,
    changed: Boolean,
): ShelfRefreshOutcome = when {
    !workSucceeded || !paired || !hasData || failedState -> ShelfRefreshOutcome.FAILED
    changed -> ShelfRefreshOutcome.SUCCESS
    else -> ShelfRefreshOutcome.UNCHANGED
}

internal fun fleetRefreshOk(pairingAvailable: Boolean, updated: Boolean): Boolean =
    pairingAvailable && updated

internal fun fleetRefreshCommitAllowed(
    moduleEnabled: Boolean,
    identityMatches: Boolean,
    revisionMatches: Boolean,
    attemptActive: Boolean,
): Boolean =
    moduleEnabled && identityMatches && revisionMatches && attemptActive

internal fun sampleRefreshOk(pairingAvailable: Boolean, queued: Boolean): Boolean =
    pairingAvailable && queued

internal fun compactDeviceTitle(
    title: String,
    count: Int,
    compact: Boolean,
    shown: Int = count,
): String =
    if (compact && title.isNotEmpty() && count > 1) {
        val badge = if (shown in 1 until count) "$shown/$count" else count.toString()
        "$title · ${badge}台"
    } else title

internal data class ShelfBands(
    val padY: Float,
    val gap: Float,
    val headerBand: Float,
    val headerY: Float,
    val headerSize: Float,
    val mainTop: Float,
    val mainBottom: Float,
    val mainBand: Float,
    val mainY: Float,
    val mainSize: Float,
    val statsBand: Float,
    val statsY: Float,
    val statsSize: Float,
)

internal fun shelfBands(
    height: Float,
    textScale: Float,
    headerDesired: Float,
    mainDesired: Float,
    statsDesired: Float,
): ShelfBands {
    val padY = min(12f, height * .08f)
    val gap = min(4f, height * .04f)
    val headerBand =
        min(headerDesired * 1.35f * textScale, height * .24f).coerceAtLeast(0f)
    val statsBand =
        min(statsDesired * 1.35f * textScale, height * .22f).coerceAtLeast(0f)
    val mainTop = padY + headerBand + gap
    val mainBottom = height - padY - statsBand - gap
    val mainBand = (mainBottom - mainTop).coerceAtLeast(0f)
    return ShelfBands(
        padY = padY,
        gap = gap,
        headerBand = headerBand,
        headerY = padY + headerBand * .5f,
        headerSize = compactFont(headerDesired, headerBand, textScale),
        mainTop = mainTop,
        mainBottom = mainBottom,
        mainBand = mainBand,
        mainY = (mainTop + mainBottom) * .5f,
        mainSize = compactFont(mainDesired, mainBand, textScale),
        statsBand = statsBand,
        statsY = height - padY - statsBand * .5f,
        statsSize = compactFont(statsDesired, statsBand, textScale),
    )
}

internal data class ShelfSidePlan(
    val rows: Int,
    val band: Float,
    val gap: Float,
    val fontSize: Float,
)

internal fun shelfSidePlan(count: Int, bandHeight: Float, textScale: Float): ShelfSidePlan {
    if (count <= 0 || bandHeight <= 0f) return ShelfSidePlan(0, 0f, 0f, 0f)
    val gap = min(4f, bandHeight * .08f)
    val minLine = 8.1f * textScale.coerceAtLeast(1f)
    if (bandHeight < minLine) return ShelfSidePlan(0, 0f, 0f, 0f)
    val maxRows = ((bandHeight + gap) / (minLine + gap)).toInt().coerceIn(1, 4)
    val rows = minOf(count, maxRows, 3)
    val band = ((bandHeight - gap * (rows - 1)) / rows).coerceAtLeast(0f)
    return ShelfSidePlan(rows, band, gap, compactFont(10.5f, band, textScale))
}

internal object WidgetSizing {
    const val MAX_VARIANTS = 4

    fun normalize(width: Float, height: Float): WidgetVariant? {
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return null
        return WidgetVariant(width.coerceIn(60f, 920f), height.coerceIn(40f, 730f))
    }

    fun fallback(minWidth: Int, minHeight: Int, maxWidth: Int, maxHeight: Int): List<WidgetVariant> {
        val portrait = normalize(
            if (minWidth > 0) minWidth.toFloat() else 285f,
            if (maxHeight > 0) maxHeight.toFloat() else 136f,
        ) ?: WidgetVariant(285f, 136f)
        val landscape = normalize(
            if (maxWidth > 0) maxWidth.toFloat() else portrait.width,
            if (minHeight > 0) minHeight.toFloat() else portrait.height,
        ) ?: WidgetVariant(portrait.width, portrait.height)
        return if (landscape == portrait) listOf(portrait) else listOf(landscape, portrait)
    }

    fun variants(
        raw: List<WidgetVariant>,
        fallback: List<WidgetVariant>,
        maxVariants: Int = MAX_VARIANTS,
    ): List<WidgetVariant> {
        val limit = maxVariants.coerceAtLeast(1)
        val clean = raw.mapNotNull { normalize(it.width, it.height) }.distinct().take(limit)
        if (clean.isNotEmpty()) return clean
        val fb = fallback.mapNotNull { normalize(it.width, it.height) }.distinct().take(limit)
        return fb.ifEmpty { listOf(WidgetVariant(285f, 136f)) }
    }

    fun pixels(widthPixels: Int, heightPixels: Int, variants: Int): Int {
        val area = (widthPixels.coerceAtLeast(0).toLong() * heightPixels.coerceAtLeast(0).toLong())
            .coerceIn(1L, 4_500_000L)
        return (area / variants.coerceAtLeast(1)).coerceIn(1L, 2_000_000L).toInt()
    }

    fun textScale(fontScale: Float): Float =
        if (!fontScale.isFinite()) 1f else fontScale.coerceIn(.94f, 2f)
}

/** Pure breakpoint helpers shared by renderers and JVM checks. */
internal object WidgetCards {
    fun countText(available: Boolean, count: Int): String =
        if (available && count >= 0) count.toString() else "—"

    fun deviceCells(count: Int, room: Float, height: Float, face: Face, fontScale: Float): Int {
        val big = fontScale > 1.22f
        return when {
            count <= 0 -> 1
            count <= 3 -> count
            count == 4 && room >= (if (big) 300f else 275f) &&
                height < room * (if (big) .78f else .68f) &&
                face != Face.BLOCKS -> count
            count == 4 -> 2
            else -> 3
        }
    }

    fun quotaColumns(n: Int, available: Float, room: Float, fontScale: Float): Int {
        val big = fontScale > 1.25f
        return when {
            n <= 1 -> 1
            !big && available > 158f && n >= 4 -> (n + 1) / 2
            !big && available > 128f && n >= 6 -> (n + 1) / 2
            !big && available > 118f && room / n < 57f -> (n + 1) / 2
            else -> n
        }
    }

    fun quotaCompact(cellH: Float, cellWidth: Float, fontScale: Float): Boolean {
        val limitH = if (fontScale > 1.25f) 84f else 62f
        val limitW = if (fontScale > 1.25f) 62f else 46f
        return cellH < limitH || cellWidth < limitW
    }

    fun quotaSingleDetails(available: Float, fontScale: Float): Boolean =
        available >= 130f && fontScale <= 1.25f

    fun quotaHeaderSize(height: Float, textScale: Float): Float =
        compactFont(min(14f, height * .15f), height * .22f, textScale)

    fun quotaCompactPlan(
        count: Int,
        available: Float,
        room: Float,
        textScale: Float,
    ): QuotaCompactPlan {
        val n = count.coerceAtLeast(1)
        val big = textScale > 1.25f
        val columns = if (!big && n >= 4 && room > 225f) 2 else 1
        val gap = min(4f, available.coerceAtLeast(0f) * .05f)
        val minLine = 8.1f * textScale.coerceAtLeast(1f)
        val maxRows = ((available + gap) / (minLine + gap)).toInt().coerceAtLeast(1)
        val rowsWanted = (n + columns - 1) / columns
        val rows = minOf(rowsWanted, maxRows).coerceAtLeast(1)
        val shown = minOf(n, rows * columns)
        val actualRows = (shown + columns - 1) / columns
        val rowBand = ((available - gap * (actualRows - 1)) / actualRows).coerceAtLeast(1f)
        return QuotaCompactPlan(
            shown = shown,
            columns = columns,
            rows = actualRows,
            rowBand = rowBand,
            rowGap = gap,
            fontSize = compactFont(14f, rowBand, textScale),
            cellWidth = room / columns,
            totalHeight = rowBand * actualRows + gap * (actualRows - 1),
        )
    }

    fun quotaDetailBands(
        available: Float,
        textScale: Float,
        mainDesired: Float,
        hintDesired: Float,
    ): QuotaDetailBands {
        val gap = min(4f, available.coerceAtLeast(0f) * .06f)
        val hintBand =
            min(hintDesired * 1.35f * textScale, available * .26f).coerceAtLeast(0f)
        val hintY = available - hintBand * .5f
        val mainBand = (available - hintBand - gap).coerceAtLeast(0f)
        return QuotaDetailBands(
            gap = gap,
            mainBand = mainBand,
            mainY = mainBand * .5f,
            mainSize = compactFont(mainDesired, mainBand, textScale),
            hintBand = hintBand,
            hintY = hintY,
            hintSize = compactFont(hintDesired, hintBand, textScale),
        )
    }

    fun trafficOthers(width: Float, height: Float, fontScale: Float): Int =
        if (width < 203f || height < 176f || fontScale > 1.25f) 0
        else ((height - 134f) / 34f).toInt().coerceIn(0, 3)

    fun trafficGroupMaxRows(height: Float, header: Float, fontScale: Float): Int {
        val base = if (height < 108f) 2 else ((height - header - 6f) / 41f).toInt().coerceIn(2, 6)
        return if (fontScale > 1.25f) base.coerceAtMost(3) else base
    }

    fun trafficGroupColumns(width: Float, count: Int, maxRows: Int, height: Float, fontScale: Float): Int =
        if (fontScale <= 1.25f && width >= 263f && (count > maxRows || (count == 2 && height >= 104f))) 2
        else 1

    fun shelfRssDetail(width: Float, height: Float, fontScale: Float): Boolean =
        height >= 186f && width >= 205f && fontScale <= 1.22f

    fun ownedCompact(width: Float, height: Float, fontScale: Float): Boolean =
        width < 262f || height < 96f || fontScale > 1.25f

    fun deviceCompactPlan(
        face: Face,
        count: Int,
        textScale: Float,
        usable: Float,
    ): CompactDevicePlan {
        val n = count.coerceIn(0, 6)
        if (n == 0) return CompactDevicePlan(0, 1, 1)
        if (face == Face.TABLE) {
            val cols = if (n <= 3) 1 else 2
            val rows = (n + cols - 1) / cols
            return CompactDevicePlan(n, cols, rows)
        }
        val colsIfAll = when {
            n <= 3 -> n
            n == 4 -> 2
            else -> 3
        }
        val rowsIfAll = (n + colsIfAll - 1) / colsIfAll
        val minCell = (8f + 7f) * textScale.coerceAtLeast(1f) * 1.3f + 6f
        val maxRows = (usable / minCell).toInt().coerceIn(1, 2)
        if (rowsIfAll <= maxRows) return CompactDevicePlan(n, colsIfAll, rowsIfAll)
        val shown = minOf(n, 3)
        return CompactDevicePlan(shown, shown, 1)
    }
}

internal data class CompactDevicePlan(val shown: Int, val columns: Int, val rows: Int)

internal data class QuotaCompactPlan(
    val shown: Int,
    val columns: Int,
    val rows: Int,
    val rowBand: Float,
    val rowGap: Float,
    val fontSize: Float,
    val cellWidth: Float,
    val totalHeight: Float,
)

internal data class QuotaDetailBands(
    val gap: Float,
    val mainBand: Float,
    val mainY: Float,
    val mainSize: Float,
    val hintBand: Float,
    val hintY: Float,
    val hintSize: Float,
)

internal fun redactMusicGlimpse(g: Glimpse, hidden: Boolean): Glimpse =
    if (hidden) g.copy(title = "") else g

internal fun musicCardTitle(g: Glimpse, hidden: Boolean): String =
    if (hidden) "已隐藏曲名" else g.title.ifEmpty { g.note.ifEmpty { "打开选曲" } }

internal class Board(val c: Canvas, val w: Float, val h: Float, val textScale: Float = 1f) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    var literary: Typeface? = null
    var notice: RefreshNotice? = null
    var editVisible: Boolean = false
    var refreshEnabled: Boolean = true
    var musicHidden: Boolean = false
    var endInset: Float = 0f
    var timeMaxWidth: Float? = null
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val heavy = Typeface.create("sans-serif", Typeface.BOLD)
    val pad = min(18f, max(10f, w * .05f))
    val room = w - 2 * pad

    private fun paint(color: Color, stroke: Float = 0f): Paint {
        p.color = color.toArgb()
        p.style = if (stroke == 0f) Paint.Style.FILL else Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = stroke
        return p
    }

    fun box(x: Float, y: Float, width: Float, height: Float, color: Color, r: Float = 0f) {
        if (width > 0 && height > 0)
            c.drawRoundRect(x, y, x + width, y + height, r, r, paint(color))
    }

    fun line(x: Float, y: Float, x1: Float, y1: Float, color: Color, thick: Float = 1f) {
        c.drawLine(x, y, x1, y1, paint(color, thick))
    }

    fun circle(x: Float, y: Float, r: Float, color: Color, stroke: Float = 0f) {
        if (r > 0) c.drawCircle(x, y, r, paint(color, stroke))
    }

    fun linePath(path: Path, color: Color, stroke: Float) {
        c.drawPath(path, paint(color, stroke))
    }

    fun arc(x: Float, y: Float, r: Float, start: Float, sweep: Float, color: Color, stroke: Float) {
        if (r > 0 && sweep > 0)
            c.drawArc(x - r, y - r, x + r, y + r, start, sweep, false, paint(color, stroke))
    }

    fun label(
        str: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        max: Float,
        bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT,
    ) {
        if (str.isEmpty() || max <= 3f) return
        paint(color)
        p.typeface = literary ?: if (bold) heavy else medium
        p.textSize = size.coerceAtLeast(6f) * textScale
        p.textAlign = align
        val measured = p.measureText(str)
        if (measured > max)
            p.textSize *=
                if (str.contains("%")) (max / measured * .98f).coerceAtLeast(.55f)
                else max(.8f, max / measured)
        val fits = p.measureText(str) <= max
        val text =
            if (fits) str
            else
                str.take(
                    p.breakText(str, true, (max - p.measureText("…")).coerceAtLeast(0f), null)
                ) + "…"
        c.drawText(text, x, y - (p.ascent() + p.descent()) / 2, p)
    }

    fun center(
        s: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        width: Float,
        bold: Boolean = false,
    ) = label(s, x, y, size, color, width, bold, Paint.Align.CENTER)

    fun measure(str: String, size: Float, bold: Boolean = false): Float {
        if (str.isEmpty()) return 0f
        paint(Color.Black)
        p.typeface = literary ?: if (bold) heavy else medium
        p.textSize = size.coerceAtLeast(6f) * textScale
        return p.measureText(str)
    }

    fun right(
        s: String,
        x: Float,
        y: Float,
        size: Float,
        color: Color,
        width: Float,
        bold: Boolean = false,
    ) = label(s, x, y, size, color, width, bold, Paint.Align.RIGHT)

    fun time(y: Float, at: Long?, tint: Color) {
        val x = w - max(pad + 6f, endInset + 4f)
        val state = notice?.takeIf { it.visible }
        if (refreshEnabled) {
            val checkpoint = c.save()
            c.translate(x - 8f, y - 8f)
            c.scale(2f / 3f, 2f / 3f)
            linePath(refreshShape().asAndroidPath(), tint, 2f)
            c.restoreToCount(checkpoint)
        }
        if (state != null) {
            val old =
                if (endInset <= 0f && state.phase != RefreshPhase.REFRESHING &&
                    state.phase != RefreshPhase.MISSING && at != null && at > 0 && w > 250
                ) " · " + minuteTime(at)
                else ""
            val label = when (state.phase) {
                RefreshPhase.REFRESHING -> "更新中"
                RefreshPhase.FAILED -> "刷新失败"
                RefreshPhase.STALE, RefreshPhase.MISSING -> "待更新"
                else -> ""
            }
            right(
                label + old,
                if (refreshEnabled) x - 12 else x,
                y,
                if (w > 202) 10.6f else 9.3f,
                if (state.phase == RefreshPhase.FAILED) Apricot
                else if (state.phase == RefreshPhase.STALE) Copper else tint,
                timeMaxWidth ?: (if (w > 202) (if (endInset > 0f) 88f else 104f) else 58f),
                state.phase == RefreshPhase.FAILED || state.phase == RefreshPhase.REFRESHING,
            )
        } else if (w > 202) {
            right(
                if (at != null && at > 0) minuteTime(at) else "待更新",
                x - 12,
                y,
                10.6f,
                tint,
                timeMaxWidth ?: 74f,
            )
        }
    }

    fun wave(values: List<Float>, x: Float, y: Float, width: Float, height: Float, tint: Color) {
        if (width < 9 || height < 5) return
        if (values.isEmpty()) {
            line(x, y + height * .5f, x + width, y + height * .5f, tint.copy(alpha = .28f), 1.1f)
            return
        }
        val hi = max(8f, (values.maxOrNull() ?: 0f) * 1.1f)
        val path = Path()
        var end = 0f
        values.forEachIndexed { i, v ->
            val xx = x + width * i / (values.size - 1).coerceAtLeast(1)
            end = y + height * (1 - (v / hi).coerceIn(0f, 1f))
            if (i == 0) path.moveTo(xx, end) else path.lineTo(xx, end)
        }
        linePath(path, tint, min(2.6f, max(1.5f, height * .034f)))
        if (values.size > 1) {
            path.lineTo(x + width, y + height)
            path.lineTo(x, y + height)
            path.close()
            linePath(path, tint.copy(alpha = .135f), 0f)
            circle(x + width, end, 2.1f, tint)
        }
    }

    fun base(color: Color) {
        val r = min(24f, h * .19f)
        c.clipPath(Path().apply { addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW) })
        c.drawColor(color.toArgb())
    }

    fun dormant(part: Part, msg: String = "已关闭") {
        base(Navy)
        center(part.title, w * .5f, h * .38f, 16f, Color.White, room, true)
        center(msg, w * .5f, h * .65f, 12f, Cloud, room)
    }

    fun shelf(part: Part, g: Glimpse) {
        if (part == Part.TRAFFIC) {
            traffic(g)
            return
        }
        val reader = part == Part.READER
        val music = part == Part.MUSIC
        val bg =
            when (part) {
                Part.READER -> Color(0xffede6f6)
                Part.MUSIC -> Color(0xfff5dfd1)
                else -> Color(0xff153d3a)
            }
        val ink = if (reader || music) Print else Color.White
        val tint =
            when (part) {
                Part.READER -> Plum
                Part.MUSIC -> Copper
                else -> Foam
            }
        val small = w < 205f
        val top = min(22f, h * .19f)
        val big = h >= 116f
        val noticeActive = notice?.visible == true
        val largeText = textScale > 1.22f
        base(bg)
        if (reader) {
            val a = if (small) w * .72f else w * .67f
            for (i in 0..5) {
                val x = a + i * (w - a) / 7
                val t = h * (.14f + .04f * (i % 3))
                val color =
                    listOf(Plum, Color(0xff51699a), Color(0xffb3665c), Color(0xff527779))[i % 4]
                val bw = (w - a) / 8.3f
                c.save()
                if (i == 4) c.rotate(-9f, x, h * .8f)
                box(x, t, bw, h * .85f - t, color, bw * .22f)
                if (i % 2 == 0) box(x + bw * .17f, t + 6, bw * .66f, 2f, bg, 1f)
                box(x + bw * .18f, h * .77f, bw * .64f, 2f, bg, 1f)
                c.restore()
            }
            val l = a - pad - 10
            label("继续阅读", pad, top, 12f, Plum, l, true)
            label(g.title.ifBlank { "打开书架" }, pad, h * .44f, min(21f, h * .17f), ink, l, true)
            if (big) label(g.note, pad, h * .60f, 11f, tint, l)
            label(if (g.at == 0L) "导入电子书" else "已读 " + g.a + "%", pad, h * .77f, 12f, tint, l, true)
            box(pad, h * .89f, room, 3.5f, tint.copy(alpha = .17f), 4f)
            box(pad, h * .89f, room * g.a / 100f, 3.5f, tint, 4f)
        } else if (music) {
            val bands =
                shelfBands(
                    h, textScale,
                    headerDesired = 12.5f,
                    mainDesired = min(22f, h * .18f),
                    statsDesired = 11.5f,
                )
            val r =
                if (largeText) min(h * .27f, w * .19f)
                else min(h * .39f, w * .234f)
            val x = w - .87f * r
            val y =
                max(h * .655f, bands.headerY + bands.headerBand * .5f + r + 2f)
                    .coerceAtMost((h - r).coerceAtLeast(bands.headerY))
            circle(x, y, r, Navy)
            for (i in 0..13) circle(
                x,
                y,
                r * (.43f + i * .04f),
                Color.White.copy(alpha = .16f),
                .6f,
            )
            circle(x, y, .38f * r, Apricot)
            circle(x, y, .08f * r, Navy)
            arc(x, y, r * .60f, 183f, 54f, Color.White.copy(alpha = .08f), .43f * r)
            val l = w - pad - r * 1.95f
            val hasData = g.at > 0
            val timeReserve =
                when {
                    noticeActive -> if (w > 202f) 104f else 58f
                    else -> if (w > 202f) 74f else 0f
                }
            val headerMax = max(18f, room - timeReserve - 21f)
            val headerText =
                if (measure("音乐库", bands.headerSize, true) <= headerMax) "音乐库" else "音乐"
            label(headerText, pad, bands.headerY, bands.headerSize, tint, headerMax, true)
            time(bands.headerY, if (hasData) g.at else null, tint)
            val count = WidgetCards.countText(true, g.b + g.a)
            val fullMain = if (hasData) "$count 首待入库" else "—"
            val mainText =
                if (hasData && measure(fullMain, bands.mainSize, true) > l) "$count 首" else fullMain
            label(
                mainText,
                pad, bands.mainY, bands.mainSize, ink, l, true,
            )
            val fullStats =
                if (hasData) {
                    "已入库 " + g.c + (if (g.d > 0) "  ·  失败 " + g.d else "")
                } else {
                    "打开音乐管理"
                }
            val statsText =
                when {
                    !hasData -> fullStats
                    measure(fullStats, bands.statsSize) <= l -> fullStats
                    g.d > 0 -> "失败 " + g.d
                    else -> "已入库 " + g.c
                }
            label(
                statsText,
                pad, bands.statsY, bands.statsSize,
                if (g.d > 0) Apricot else tint,
                l,
            )
            if (big && !largeText) {
                val mainLine = bands.mainSize * 1.35f * textScale
                val titleLine = 12f * 1.35f * textScale
                val titleY = bands.mainY + mainLine * .5f + bands.gap + titleLine * .5f
                if (titleY + titleLine * .5f <= bands.statsY - bands.statsBand * .5f - bands.gap)
                    label(musicCardTitle(g, musicHidden), pad, titleY, 12f, ink, l)
            }
        } else {
            val detail = WidgetCards.shelfRssDetail(w, h, textScale)
            val available = g.at > 0
            val unavailable = g.note == "订阅源不可用"
            val main = WidgetCards.countText(available, g.a)
            val stats =
                when {
                    !available -> "打开订阅维护"
                    unavailable -> "订阅源不可用 · 上次数据"
                    else -> g.d.toString() + " 组  ·  " + g.c + " 源  ·  " + g.b + " 异常"
                }
            val vals = g.values
            val high = vals.firstOrNull()?.coerceAtLeast(1) ?: 1
            if (detail) {
                label(
                    "FreshRSS", pad, top, 13f, ink,
                    if (noticeActive) max(24f, room - 58f) else room * .6f, true,
                )
                time(top, g.at, tint)
                label(main, pad, h * .278f, min(h * .206f, 54f), ink, room * .51f, true)
                label("未读文章", pad, h * .427f, 12f, tint, room * .46f)
                val start = pad + room * .5f
                val length = w - pad - start
                label(
                    when {
                        unavailable -> "订阅源不可用"
                        g.services > 0 -> "服务  " + g.ready + " / " + g.services
                        else -> "服务器"
                    },
                    start,
                    h * .235f,
                    13f,
                    if (unavailable || g.ready < g.services) Apricot else tint,
                    length,
                    true,
                )
                label(
                    g.note.ifBlank { g.videoCount.toString() + " 个视频源" },
                    start,
                    h * .379f,
                    12f,
                    ink,
                    length,
                )
                val n = vals.size.coerceAtMost(if (h > 253) 4 else 3)
                if (n == 0) label("同步后查看分类未读", pad, h * .65f, 12f, tint, room)
                for (i in 0 until n) {
                    val yy = h * (.5f + .33f * (i + .5f) / n)
                    val x = pad + room * .375f
                    val len = room * .466f
                    val color = if (i == 0) Apricot else Foam
                    val th = min(8f, h * .025f)
                    label(
                        g.labels.getOrNull(i) ?: "分类 " + (i + 1),
                        pad,
                        yy,
                        11.8f,
                        ink,
                        room * .342f,
                    )
                    box(x, yy - th / 2, len, th, ink.copy(alpha = .12f), 6f)
                    box(x, yy - th / 2, len * vals[i] / high, th, color, 6f)
                    right(vals[i].toString(), w - pad, yy, 12.5f, color, room * .15f, true)
                }
                label(stats, pad, h * .916f, 11.8f, if (g.b > 0 || unavailable) Apricot else tint, room)
            } else {
                val bands =
                    shelfBands(
                        h,
                        textScale,
                        headerDesired = 13f,
                        mainDesired = min(38f, h * .264f),
                        statsDesired = 11.6f,
                    )
                val timeReserve =
                    when {
                        noticeActive -> if (w > 202f) 104f else 58f
                        else -> if (w > 202f) 74f else 0f
                    }
                val headerMax =
                    if (noticeActive) max(24f, room - timeReserve - 21f)
                    else max(24f, min(room * .6f, room - timeReserve - 21f))
                label("FreshRSS", pad, bands.headerY, bands.headerSize, ink, headerMax, true)
                time(bands.headerY, g.at, tint)
                val start = if (small) w * .56f else w * .44f
                val width = w - pad - start
                label(main, pad, bands.mainY, bands.mainSize, ink, start - pad - 4f, true)
                if (big && !largeText) {
                    val mainLine = bands.mainSize * 1.35f * textScale
                    val capLine = 11f * 1.35f * textScale
                    val capY = bands.mainY + mainLine * .5f + bands.gap + capLine * .5f
                    if (capY + capLine * .5f <= bands.statsY - bands.statsBand * .5f - bands.gap)
                        label("未读文章", pad, capY, 11f, tint, start - pad - 4f)
                }
                val sideCount = minOf(vals.size, if (small) 0 else 3)
                if (sideCount > 0) {
                    val sidePlan = shelfSidePlan(sideCount, bands.mainBand, textScale)
                    val rows = minOf(sidePlan.rows, vals.size)
                    if (rows > 0) {
                        val totalH = sidePlan.band * rows + sidePlan.gap * (rows - 1)
                        val firstY = bands.mainTop + (bands.mainBand - totalH) * .5f + sidePlan.band * .5f
                        if (g.labels.size >= rows) {
                            for (i in 0 until rows) {
                                val yy = firstY + i * (sidePlan.band + sidePlan.gap)
                                val color = if (i == 0) Apricot else Foam
                                label(g.labels[i], start, yy, sidePlan.fontSize, ink, width * .45f)
                                val x = start + width * .5f
                                box(x, yy - 2.4f, width * .3f, 4.8f, ink.copy(alpha = .12f), 3f)
                                box(
                                    x, yy - 2.4f, width * .3f * vals[i] / high, 4.8f, color, 3f,
                                )
                                right(
                                    vals[i].toString(), w - pad, yy, sidePlan.fontSize, color,
                                    width * .19f, true,
                                )
                            }
                        } else if (!largeText) {
                            val bar = width / min(9, vals.size)
                            vals.take(9).forEachIndexed { i, v ->
                                val ratio = (v.toFloat() / high).coerceIn(0f, 1f)
                                val height = 2f + bands.mainBand * .35f * ratio
                                box(
                                    start + bar * i,
                                    bands.mainBottom - height,
                                    min(19f, bar * .64f),
                                    height,
                                    if (i == 0) Apricot else Foam,
                                    3f,
                                )
                            }
                        }
                    }
                }
                label(
                    stats,
                    pad, bands.statsY, bands.statsSize,
                    if (g.b > 0 || unavailable) Apricot else tint,
                    room,
                )
            }
        }
    }

    companion object {
        fun render(
            context: Context,
            width: Float,
            height: Float,
            budget: Int,
            notice: RefreshNotice? = null,
            editVisible: Boolean = false,
            refreshEnabled: Boolean = true,
            endInset: Float = 0f,
            draw: Board.() -> Unit,
        ): Bitmap {
            val w = width.coerceIn(75f, 920f)
            val h = height.coerceIn(52f, 730f)
            val scale =
                min(
                    context.resources.displayMetrics.density,
                    sqrt(budget.coerceAtLeast(5000) / (w * h)),
                )
            val b =
                Bitmap.createBitmap(
                    max(1, (w * scale).roundToInt()),
                    max(1, (h * scale).roundToInt()),
                    Bitmap.Config.ARGB_8888,
                )
            val c = Canvas(b)
            c.scale(b.width / w, b.height / h)
            Board(c, w, h, WidgetSizing.textScale(context.resources.configuration.fontScale)).also {
                it.notice = notice
                it.editVisible = editVisible
                it.refreshEnabled = refreshEnabled
                it.musicHidden = MusicRoutes.prefs(context).getBoolean("hide-song", false)
                it.endInset = endInset
            }.draw()
            return b
        }
    }
}
