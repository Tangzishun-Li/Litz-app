package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.*
import kotlinx.coroutines.flow.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

internal object PageAnchor {
    fun offset(point:Pointer,width:Int):Int {
        val old=point.cfi.takeIf {it.startsWith("strip/")}?.substringAfter('/')?.toIntOrNull()
        if(old==null || old !in 120..24000 || width !in 120..24000)return point.offset.coerceAtLeast(0)
        return (point.offset.toLong()*width/old).coerceIn(0L,50_000_000L).toInt()
    }
    fun spreadStart(section:Int,spread:Int)=section/spread*spread
    fun keepPage(start:Int,spread:Int,at:Int,count:Int)=
        at.takeIf {it in start until minOf(start+spread,count)}?:start.coerceIn(0,count-1)
}

@Composable
internal fun PicturePages(r: ReadingSession) {
    DisposableEffect(r) { onDispose { r.clearImages() } }
    val s = r.style
    val n = r.count
    val initial = r.position.section.coerceIn(0, n - 1)
    val windowWidth=LocalWindowInfo.current.containerSize.width.coerceAtLeast(1)
    val spread = if (s.pair && !s.strip) 2 else 1
    fun update(i: Int, y: Int = 0,focus:Int=r.position.section) {
        val start=i.coerceIn(0,n-1)
        val section=PageAnchor.keepPage(start,spread,focus,n)
        val last = min(start + spread, n)
        val current =
            if (spread == 2 && last > start + 1) "${start+1}–$last" else last.toString()
        r.position =
            Pointer(
                section,
                percent = last * 100 / n,
                title = r.book.pages[section].title,
                offset = y,
                cfi=if(s.strip)"strip/"+windowWidth else "",
                counter = "$current / $n",
            )
    }
    key(s.strip, spread,windowWidth) {
        if (s.strip) {
            val origin=remember {initial}
            val initialY=remember {PageAnchor.offset(r.position,windowWidth)}
            val strip = rememberLazyListState(initial, initialY)
            LaunchedEffect(strip) {
                snapshotFlow { strip.firstVisibleItemIndex to strip.firstVisibleItemScrollOffset }
                    .distinctUntilChanged()
                    .collect { (i, y) -> update(i, y) }
            }
            LaunchedEffect(r.jumping) {
                val j = r.jumping ?: return@LaunchedEffect
                strip.scrollToItem(j.section, PageAnchor.offset(j,windowWidth))
                r.jumping = null
            }
            LazyColumn(Modifier.fillMaxSize(), state = strip) {
                items(n, key = { it }) { i -> PageImage(r, i, Modifier.fillMaxWidth(), true, if(origin==i)initialY else 0) }
            }
        } else {
            val pager =
                rememberPagerState(initial / spread, pageCount = { (n + spread - 1) / spread })
            LaunchedEffect(pager) {
                snapshotFlow { pager.settledPage }
                    .distinctUntilChanged()
                    .collect { update(it * spread) }
            }
            LaunchedEffect(r.jumping) {
                val j = r.jumping ?: return@LaunchedEffect
                if (s.animate && abs(pager.currentPage - j.section / spread) <= 1)
                    pager.animateScrollToPage(j.section / spread, animationSpec = androidx.compose.animation.core.tween(s.turnMs))
                else pager.scrollToPage(j.section / spread)
                update(PageAnchor.spreadStart(j.section,spread),focus=j.section)
                r.jumping = null
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxSize(),
                reverseLayout = s.reverse,
                beyondViewportPageCount = if (spread == 2) 0 else 1,
            ) { k ->
                val pair = (k * spread until min(n, (k + 1) * spread)).toList()
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                    for (i in if (s.reverse) pair.reversed() else pair) key(i) {
                        PageImage(r, i, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
    }
}

@Composable
private fun PageImage(r: ReadingSession, i: Int, modifier: Modifier, strip: Boolean = false,initialY:Int=0) {
    val s = r.style
    val width = LocalWindowInfo.current.containerSize.width.coerceIn(480, 2000)
    var reload by remember { mutableIntStateOf(0) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(i, done, r.position.section, r.version) {
        if (
            done &&
                r.book.online &&
                i == r.position.section &&
                r.pendingSection < 0 &&
                !File(ReaderStore.folder(r.context, r.book.id), r.book.pages[i].src).exists()
        )
            r.pendingSection = i
    }
    val src by
        produceState<android.graphics.Bitmap?>(null, i, width, reload, r.version) {
            done = false
            value =
                r.image(
                    r.book.pages[i].src,
                    if (r.book.kind == "PDF") (width * 1.68).toInt() else (width * 1.4).toInt(),
                )
            done = true
        }
    val image = src
    if (image == null) {
        Box(
            modifier.then(if (strip) Modifier.height(250.dp+with(LocalDensity.current){initialY.coerceIn(0,40000).toDp()}) else Modifier).clickable {
                r.visible = true
            },
            contentAlignment = Alignment.Center,
        ) {
            if (!done) CircularProgressIndicator(Modifier.size(28.dp), color = Foam)
            else
                TextButton(onClick = { if (r.book.online) r.pendingSection = i else reload++ }) {
                    Text(
                        if (r.book.online) "第 " + (i + 1) + " 页 · 重新取回" else "第 " + (i + 1) + " 页加载失败 · 重试",
                        color = Color.White,
                    )
                }
        }
        return
    }
    var scale by remember(i, s.fit) { mutableFloatStateOf(1f) }
    var offset by remember(i, s.fit) { mutableStateOf(Offset.Zero) }
    val crop = 1f / (1f - s.crop / 50f)
    val color =
        remember(s.invert, s.mono) {
            val matrix = ColorMatrix()
            if (s.mono) matrix.setToSaturation(0f)
            if (s.invert)
                matrix *=
                    ColorMatrix(
                        floatArrayOf(
                            -1f,
                            0f,
                            0f,
                            0f,
                            255f,
                            0f,
                            -1f,
                            0f,
                            0f,
                            255f,
                            0f,
                            0f,
                            -1f,
                            0f,
                            255f,
                            0f,
                            0f,
                            0f,
                            1f,
                            0f,
                        )
                    )
            if (s.invert || s.mono) ColorFilter.colorMatrix(matrix) else null
        }
    val ratio = image.width.toFloat() / image.height
    val adjusted = if (strip) modifier.aspectRatio(ratio) else modifier
    Box(
        adjusted
            .clipToBounds()
            .pointerInput(i, strip, s.fit, s.crop) {
                detectTapGestures(
                    onTap = { pt ->
                        val x =
                            if (!strip && s.pair && i + 1 < r.count + (i % 2))
                                ((if (s.reverse) 1 - i % 2 else i % 2) + pt.x / size.width) / 2
                            else pt.x / size.width
                        r.tap(x, pt.y / size.height)
                    },
                    onDoubleTap = { pt ->
                        if (scale > 1.01f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.4f
                            offset = (Offset(size.width / 2f, size.height / 2f) - pt) * (scale - 1)
                        }
                    },
                    onLongPress = {
                        r.draft =
                            Jot(
                                r.position.copy(section = i, title = r.book.pages[i].title),
                                bookmark = false,
                            )
                    },
                )
            }
            .pointerInput(i, strip, s.fit, s.crop) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    val adjustedFit = if (strip) 0 else s.fit
                    val base =
                        when (adjustedFit) {
                            1 -> w / image.width
                            2 -> h / image.height
                            else -> min(w / image.width, h / image.height)
                        }
                    fun limit(v: Offset, z: Float): Offset {
                        val maxX = max(0f, (base * image.width * z * crop - w) / 2)
                        val maxY = max(0f, (base * image.height * z * crop - h) / 2)
                        return Offset(v.x.coerceIn(-maxX, maxX), v.y.coerceIn(-maxY, maxY))
                    }
                    var dragging = false
                    do {
                        val event = awaitPointerEvent()
                        val changes = event.changes.filter { it.pressed && it.previousPressed }
                        if (changes.isEmpty()) continue
                        val old = scale
                        val z = (scale * event.calculateZoom()).coerceIn(1f, 6f)
                        val pan = event.calculatePan()
                        val center = event.calculateCentroid() - Offset(w / 2, h / 2)
                        val wanted = limit((offset - center) * (z / old) + center + pan, z)
                        if (
                            changes.size >= 2 ||
                                dragging ||
                                ((z > 1.01f || offset != wanted) &&
                                    (changes.first().position - down.position).getDistance() >
                                        viewConfiguration.touchSlop)
                        ) {
                            dragging = true
                            scale = z
                            offset = wanted
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        Image(
            image.asImageBitmap(),
            r.book.pages[i].title,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale * crop
                scaleY = scale * crop
                translationX = offset.x
                translationY = offset.y
            },
            contentScale =
                when {
                    strip -> ContentScale.Fit
                    s.fit == 1 -> ContentScale.FillWidth
                    s.fit == 2 -> ContentScale.FillHeight
                    else -> ContentScale.Fit
                },
            filterQuality = FilterQuality.Medium,
            colorFilter = color,
        )
    }
}
