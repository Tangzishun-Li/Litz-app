package site.litzs.pulse.widget

import androidx.compose.ui.graphics.Color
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
    val size = (split / 5f).coerceIn(10f, 15f)
    val inset = (split * .15f).coerceIn(6f, 13f)
    line(pad, split, w - pad, split, Cloud.copy(alpha = .23f))
    repeat(2) { i ->
        val node = face.rows.getOrNull(i)
        val mid = split * (i + .5f)
        val current = node != null && face.current(node)
        val accent = if (!current) Cloud else if (i == 0) Foam else Lilac
        val total = face.totalText(node)
        val time = node?.sampled.orEmpty()
        val title = node?.label ?: "暂无采样"
        val left = pad + 10f
        val end = w - pad
        val top = mid - inset
        val bottom = mid + inset
        if (current) circle(pad + 3f, top, 3f, accent)
        else circle(pad + 3f, top, 2.5f, Cloud, 1f)
        if (compact) {
            label(title, left, top, size, if (current) Color.White else Cloud, room * .52f - 10, true)
            right(total, end, top, size + 2f, accent, room * .47f, true)
            if (current && node != null && room >= 150) {
                label("↑" + face.uploadText(node), pad, bottom, 10.5f, Foam, room * .285f)
                label("↓" + face.downloadText(node), pad + room * .29f, bottom, 10.5f, Lilac, room * .29f)
            } else if (node != null && !current) {
                label(if (face.failed) "刷新失败" else "待更新", pad, bottom, 10f, Cloud, room * .48f)
            }
            right(
                if (status.isNotBlank()) status else time,
                end, bottom, 10f, if (status.isNotBlank()) Foam else Cloud,
                room * if (room >= 150) .41f else .5f,
            )
        } else {
            val middle = pad + room * .365f
            val tail = room * .326f
            label(title, left, top, size + 1, if (current) Color.White else Cloud, middle - left - 8, true)
            label(
                if (status.isNotBlank()) status + (if (time.isNotBlank()) " · " + time else "") else time,
                left, bottom, 11f, if (status.isNotBlank()) Foam else Cloud, middle - left - 5,
            )
            if (current && node != null) {
                label("↑", middle, top, size, Foam, 14f, true)
                label("↓", middle, bottom, size, Lilac, 14f, true)
                label(volume(node.upload), middle + 15, top, size - 1, Color.White, room * .30f - 17)
                label(volume(node.download), middle + 15, bottom, size - 1, Color.White, room * .30f - 17)
                right(total, end, top, size + 5, accent, tail, true)
                box(end - tail, bottom - 2, tail, 4f, Cloud.copy(alpha = .18f), 2f)
                if (peak > 0) {
                    val fill = tail * (node.total.toDouble() / peak).toFloat()
                    box(end - tail, bottom - 2, fill, 4f, accent, 2f)
                }
            } else {
                if (node != null) label("待更新", middle, mid, 12f, Cloud, room * .3f)
                right("—", end, mid, 17f, Cloud, tail)
            }
        }
    }
}
