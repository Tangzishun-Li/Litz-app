package site.litzs.pulse.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt
import kotlin.math.sqrt
import site.litzs.pulse.R

internal const val SLEEVE_MAX_EDGE = 320

internal fun sleevePlan(width: Int, height: Int, fontScale: Float, detail: Boolean): RecordCardPlan {
    // Wide: (width - 24) * .59 - 10 must fit the three 48dp controls.
    // Compact: the queue position moves down next to the controls, freeing a text row.
    val compact = width < 288
    val showDetail = detail && height >= 120
    val twoLinesAt = (if (compact) 138 else 150) + (if (showDetail) 16 else 0)
    val lines = if (height >= twoLinesAt) 2 else 1
    val title = if (compact) 18f else 21f
    val sub = if (compact) 13f else 14f
    val badge = 11f
    val extra = 12f
    val rows = title * lines + sub + (if (compact) 0f else badge) + (if (showDetail) extra else 0f)
    val available = height - 48f - 6f - (if (showDetail) 6f else 4f)
    val scale = WidgetSizing.textScale(fontScale)
    val fit = (available / (rows * 1.36f * scale)).coerceIn(.32f, 1f)
    return RecordCardPlan(
        compact = compact,
        showSub = true,
        showBadge = true,
        showPrevious = true,
        showDetail = showDetail,
        titleMaxLines = lines,
        titleSizeSp = title * fit,
        subSizeSp = sub * fit,
        badgeSizeSp = if (compact) badge * minOf(1f, 1.2f / scale) else badge * fit,
        detailSizeSp = extra * fit,
    )
}

internal fun sleeveBadge(plan: RecordCardPlan, position: Int, total: Int): String = when {
    !plan.compact -> "LP   ${position.toString().padStart(2, '0')} / $total"
    total >= 100 -> "$position/$total"
    else -> "$position / $total"
}

/**
 * One shared bitmap per decoded cover. Coordinates follow sleeve_art's 160 × 128
 * viewport. Leave the record, the cardboard edges and the shadows outside the print.
 */
internal fun albumSleeve(context: Context, cover: Bitmap): Bitmap? {
    if (cover.isRecycled || cover.config == Bitmap.Config.HARDWARE) return null
    val jacket = context.getDrawable(R.drawable.sleeve_art) ?: return null
    val pixels = widgetPixels(context, WidgetSizing.MAX_VARIANTS)
    val unit = minOf(SLEEVE_MAX_EDGE / 5, sqrt(pixels / 20.0).toInt())
    if (unit < 1) return null
    val result = Bitmap.createBitmap(unit * 5, unit * 4, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    canvas.scale(result.width / 160f, result.height / 128f)
    jacket.setBounds(0, 0, 160, 128)
    jacket.draw(canvas)

    // Keep the entire print, including lettering near the edge of non-square covers.
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    paint.color = 0xff1a2227.toInt()
    canvas.drawRect(6f, 9f, 116f, 119f, paint)
    val scale = 110f / maxOf(cover.width, cover.height)
    val halfW = cover.width * scale / 2f
    val halfH = cover.height * scale / 2f
    val print = RectF(61f - halfW, 64f - halfH, 61f + halfW, 64f + halfH)
    canvas.drawBitmap(cover, null, print, paint)
    paint.shader = LinearGradient(
        6f, 9f, 116f, 9f,
        intArrayOf(0x35000000, 0x19ffffff, 0x22000000, 0x00ffffff, 0x00ffffff, 0x16000000),
        floatArrayOf(0f, .016f, .034f, .06f, .97f, 1f),
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(6f, 9f, 116f, 119f, paint)
    return result
}

/** Same XML and type sizes as the launcher, without session data or PendingIntents. */
@Composable
internal fun AlbumSleevePreview() {
    BoxWithConstraints(Modifier.fillMaxWidth().height(150.dp).testTag("record-widget-preview-ALBUM")) {
        val plan = sleevePlan(maxWidth.value.roundToInt(), 150, LocalDensity.current.fontScale, false)
        val layout = if (plan.compact) R.layout.card_sleeve_compact else R.layout.card_sleeve
        key(plan) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    RemoteViews(context.packageName, layout).apply {
                        applyRecordType(plan)
                        setTextViewText(R.id.playback_title, "潮汐信笺")
                        setTextViewText(R.id.playback_sub, "十二月的回声 · 海岸三重奏")
                        setTextViewText(R.id.music_badge, sleeveBadge(plan, 1, 6))
                    }.apply(context, FrameLayout(context))
                },
            )
        }
    }
}
