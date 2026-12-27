package site.litzs.pulse.interests

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt
import site.litzs.pulse.ui.*

/** Pan only over actual image pixels. The letterbox must not become draggable empty space. */
@Stable
internal class BriefZoom {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private var center = Offset.Zero
    private var fitted = Offset.Zero

    fun layout(view: IntSize, width: Int, height: Int) {
        center = Offset(view.width / 2f, view.height / 2f)
        val fit = minOf(center.x / width, center.y / height)
        fitted = Offset(width * fit, height * fit)
        move(1f)
    }

    fun move(factor: Float, focus: Offset = Offset.Unspecified, pan: Offset = Offset.Zero) {
        val next = (scale * factor).coerceIn(1f, 6f)
        val pivot = if (focus == Offset.Unspecified) Offset.Zero else focus - center
        val moved = pivot - (pivot - offset) * (next / scale) + pan
        val bounds = fitted * next - center
        // Offset compares packed float bits. A stationary axis must stay +0f, even
        // when a negative gesture would otherwise clamp to the lower bound -0f.
        fun bounded(value: Float, limit: Float) =
            if (limit <= 0f || value == 0f) 0f else value.coerceIn(-limit, limit)
        offset = Offset(bounded(moved.x, bounds.x), bounded(moved.y, bounds.y))
        scale = next
    }

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    fun toggle(focus: Offset) {
        if (scale > 1f) reset() else move(2.5f, focus)
    }

    fun pan(x: Float, y: Float): Boolean {
        val before = offset
        move(1f, pan = Offset(center.x * x, center.y * y))
        return offset != before
    }
}

@Composable
internal fun BriefImageViewer(
    preview: ImageBitmap, detail: ReaderPicture, description: String, index: Int, close: () -> Unit,
) {
    ReturnDialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val zoom = remember { BriefZoom() }
        val full = detail.bitmap
        val bitmap = full ?: preview
        var viewport by remember { mutableStateOf(IntSize.Zero) }
        LaunchedEffect(viewport, bitmap) { zoom.layout(viewport, bitmap.width, bitmap.height) }
        val gestures = rememberTransformableState { centroid, scale, pan, _ ->
            zoom.move(scale, centroid, pan)
        }
        val percent = (zoom.scale * 100).roundToInt().toString() + "%"
        Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()
            .testTag("brief-viewer-$index")) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Strong(description, 15, Color.White, Modifier.weight(1f), lines = 2)
                IconButton(close, Modifier.testTag("brief-close-$index")) {
                    Glyph(Mark.CLOSE, Color.White, 20.dp, "关闭大图")
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                Image(bitmap, description, Modifier.fillMaxSize().testTag("brief-zoom-$index")
                    .onSizeChanged { viewport = it }
                    .semantics {
                        stateDescription = "缩放 $percent"
                        if (zoom.scale > 1f) customActions = listOf(
                            CustomAccessibilityAction("查看左侧") { zoom.pan(1f, 0f) },
                            CustomAccessibilityAction("查看右侧") { zoom.pan(-1f, 0f) },
                            CustomAccessibilityAction("查看上方") { zoom.pan(0f, 1f) },
                            CustomAccessibilityAction("查看下方") { zoom.pan(0f, -1f) },
                        )
                    }
                    .pointerInput(zoom) { detectTapGestures(onDoubleTap = zoom::toggle) }
                    .transformable(gestures)
                    .graphicsLayer {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.offset.x
                        translationY = zoom.offset.y
                    }, contentScale = ContentScale.Fit)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                val status = when {
                    full != null -> "${full.width} × ${full.height} 像素"
                    detail.busy -> "正在载入大图…"
                    else -> "大图暂时不可用，当前为预览"
                }
                Small(status, Color.White, Modifier.weight(1f).testTag("brief-resolution-$index")
                    .semantics { liveRegion = LiveRegionMode.Polite })
                if (full == null && !detail.busy) {
                    TextButton(detail::load, Modifier.heightIn(min = 48.dp).testTag("brief-retry-$index")) {
                        Text("重试", color = Color.White)
                    }
                } else Small(percent, Color.White)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton({ zoom.move(1 / 1.5f) }, Modifier.heightIn(min = 48.dp), enabled = zoom.scale > 1f) {
                    Text("缩小", color = if (zoom.scale > 1f) Color.White else Color.LightGray)
                }
                TextButton(zoom::reset, Modifier.heightIn(min = 48.dp).testTag("brief-fit-$index")) {
                    Text("还原", color = Color.White)
                }
                TextButton({ zoom.move(1.5f) }, Modifier.heightIn(min = 48.dp).testTag("brief-plus-$index"),
                    enabled = zoom.scale < 6f) {
                    Text("放大", color = if (zoom.scale < 6f) Color.White else Color.LightGray)
                }
            }
            Small("双击或双指缩放，放大后可拖动查看", Color.LightGray,
                Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 16.dp).padding(bottom = 8.dp))
        }
    }
}
