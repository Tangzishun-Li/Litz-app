package site.litzs.pulse.widget

import androidx.compose.ui.graphics.Color
import kotlin.math.min
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

/** The date travels with the numbers even if the launcher delays the expiry redraw. */
internal data class OwnedFace(
    val rows: List<OwnedNode?>,
    val now: Long,
    val failed: Boolean = false,
    val message: String = "",
) {
    fun current(node: OwnedNode) = !failed && node.fresh(now)

    val description: String
        get() {
            val base =
                if (message.isNotEmpty()) message
                else
                    rows.joinToString("。") { node ->
                        when {
                            node == null -> "未收到采样"
                            !current(node) -> node.label + "，等待新采样，上次 " + node.sampled
                            else -> node.label + "，" + node.sampled + "，上行 " +
                                volume(node.upload) + "，下行 " + volume(node.download) +
                                "，合计 " + volume(node.total)
                        }
                    }.ifEmpty { "暂无采样" }
            return base + if (failed) "，最近刷新失败，保留上次记录" else ""
        }

    fun totalText(node: OwnedNode?): String =
        if (node != null && current(node)) volume(node.total) else "—"

    fun uploadText(node: OwnedNode?): String =
        if (node != null && current(node)) volume(node.upload).replace(" ", "") else ""

    fun downloadText(node: OwnedNode?): String =
        if (node != null && current(node)) volume(node.download).replace(" ", "") else ""
}

internal data class OwnedSlotGeometry(
    val slotTop: Float,
    val slotBottom: Float,
    val band: Float,
    val gap: Float,
    val titleY: Float,
    val subY: Float,
    val titleSize: Float,
    val totalSize: Float,
    val subSize: Float,
)

internal fun ownedSlotGeometry(
    height: Float,
    index: Int,
    textScale: Float,
    compact: Boolean,
): OwnedSlotGeometry {
    val split = height / 2f
    val slotTop = split * index
    val slotBottom = slotTop + split
    val pad = min(3f, split * .06f)
    val inner = (split - pad * 2f).coerceAtLeast(1f)
    val gap = min(3f, inner * .08f)
    val band = ((inner - gap) / 2f).coerceAtLeast(0f)
    val base = (split / 5f).coerceIn(10f, 15f)
    val titleDesired = if (compact) base else base + 1f
    val totalDesired = if (compact) base + 2f else base + 5f
    val subDesired = if (compact) 10f else 11f
    return OwnedSlotGeometry(
        slotTop = slotTop,
        slotBottom = slotBottom,
        band = band,
        gap = gap,
        titleY = slotTop + pad + band * .5f,
        subY = slotTop + pad + band + gap + band * .5f,
        titleSize = compactFont(titleDesired, band, textScale),
        totalSize = compactFont(totalDesired, band, textScale),
        subSize = compactFont(subDesired, band, textScale),
    )
}

internal fun Board.owned(face: OwnedFace) {
    if (face.message.isNotEmpty()) {
        dormant(Part.TRAFFIC, face.message)
        return
    }
    base(Navy)
    val peak = face.rows.filterNotNull().filter(face::current).maxOfOrNull { it.total } ?: 0
    val split = h / 2
    val compact = WidgetCards.ownedCompact(w, h, textScale)
    val status = notice?.takeIf { it.visible }?.short.orEmpty()
    line(pad, split, w - pad, split, Cloud.copy(alpha = .23f))
    repeat(2) { i ->
        val node = face.rows.getOrNull(i)
        val current = node != null && face.current(node)
        val accent = if (!current) Cloud else if (i == 0) Foam else Lilac
        val total = face.totalText(node)
        val time = node?.sampled.orEmpty()
        val title = node?.label ?: "暂无采样"
        val left = pad + 10f
        val end = w - pad
        val slot = ownedSlotGeometry(h, i, textScale, compact)
        if (current) circle(pad + 3f, slot.titleY, 3f, accent)
        else circle(pad + 3f, slot.titleY, 2.5f, Cloud, 1f)
        if (compact) {
            label(
                title, left, slot.titleY, slot.titleSize,
                if (current) Color.White else Cloud, room * .52f - 10, true,
            )
            right(total, end, slot.titleY, slot.totalSize, accent, room * .47f, true)
            if (current && node != null && room >= 150) {
                label("↑" + face.uploadText(node), pad, slot.subY, slot.subSize, Foam, room * .285f)
                label(
                    "↓" + face.downloadText(node), pad + room * .29f, slot.subY,
                    slot.subSize, Lilac, room * .29f,
                )
            } else if (!current) {
                label(
                    if (face.failed) "刷新失败" else "待更新", pad, slot.subY,
                    slot.subSize, Cloud, room * .48f,
                )
            }
            right(
                if (status.isNotBlank()) status else time,
                end, slot.subY, slot.subSize, if (status.isNotBlank()) Foam else Cloud,
                room * if (room >= 150) .41f else .5f,
            )
        } else {
            val middle = pad + room * .365f
            val tail = room * .326f
            label(
                title, left, slot.titleY, slot.titleSize,
                if (current) Color.White else Cloud, middle - left - 8, true,
            )
            label(
                if (status.isNotBlank()) status + (if (time.isNotBlank()) " · " + time else "") else time,
                left, slot.subY, slot.subSize,
                if (status.isNotBlank()) Foam else Cloud, middle - left - 5,
            )
            if (current && node != null) {
                label("↑", middle, slot.titleY, slot.titleSize, Foam, 14f, true)
                label("↓", middle, slot.subY, slot.subSize, Lilac, 14f, true)
                label(
                    volume(node.upload), middle + 15, slot.titleY, slot.titleSize,
                    Color.White, room * .30f - 17,
                )
                label(
                    volume(node.download), middle + 15, slot.subY, slot.subSize,
                    Color.White, room * .30f - 17,
                )
                right(total, end, slot.titleY, slot.totalSize, accent, tail, true)
                val barY = (slot.subY + slot.band * .5f - 4f).coerceAtMost(slot.slotBottom - 4f)
                box(end - tail, barY, tail, 4f, Cloud.copy(alpha = .18f), 2f)
                if (peak > 0) {
                    val fill = tail * (node.total.toDouble() / peak).toFloat()
                    box(end - tail, barY, fill, 4f, accent, 2f)
                }
            } else {
                if (node != null || face.failed)
                    label(
                        if (face.failed) "刷新失败" else if (node != null) "待更新" else "暂无采样",
                        middle, slot.subY, slot.subSize, Cloud, room * .3f,
                    )
                right("—", end, slot.titleY, slot.totalSize, Cloud, tail)
            }
        }
    }
}
