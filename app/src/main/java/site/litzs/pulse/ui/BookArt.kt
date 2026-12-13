package site.litzs.pulse.ui

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

/** A small, seeded woodcut for books without a publisher's jacket. */
@Composable
internal fun BookLandscape(seed: Int, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val colors =
            listOf(
                    listOf(0xff284040, 0xff42635a, 0xff81a188, 0xffffce91, 0xff193634),
                    listOf(0xff24375b, 0xff425d89, 0xff879db6, 0xffffdc9a, 0xff152540),
                    listOf(0xff624237, 0xffaa604a, 0xffdd9369, 0xfff6d68f, 0xff352d31),
                    listOf(0xff3c374e, 0xff735f80, 0xffab8997, 0xffffcb95, 0xff30293f),
                    listOf(0xff34515c, 0xff477180, 0xff8cbab6, 0xfff5d2a4, 0xff173845),
                )[seed.mod(5)]
                .map { Color(it) }
        val rng = kotlin.random.Random(seed)
        drawRect(Brush.verticalGradient(listOf(colors[0], colors[1], colors[2])))
        val x = w * (.44f + rng.nextFloat() * .35f)
        val y = h * .64f
        drawCircle(colors[3], min(h, w) * .145f, Offset(x, y))
        for (i in 0..6) {
            val yy = y + h * (i - 2) * .027f
            val xx = x + w * rng.nextFloat() * .22f
            drawLine(
                colors[3].copy(.36f),
                Offset(xx - w * .19f, yy),
                Offset(xx + w * .20f, yy),
                .65.dp.toPx(),
            )
        }
        repeat(3) { i ->
            val phase = rng.nextFloat() * 6.3f
            fun height(p: Float): Float =
                h *
                    (.662f +
                        i * .105f +
                        .070f * sin(p * 7 + phase) +
                        .022f * sin(p * 12 - phase) +
                        .008f * cos(p * 33 + phase))
            val hill =
                Path().apply {
                    moveTo(0f, h)
                    for (n in 0..72) lineTo(
                        w * n / 72f,
                        height(n / 72f) + h * rng.nextFloat() * .009f,
                    )
                    lineTo(w, h)
                    close()
                }
            drawPath(hill, colors[if (i == 2) 4 else 2 - i])
            if (i == 1) {
                repeat(22) {
                    val xx = w * rng.nextFloat()
                    val yy = height(xx / w) + h * .02f
                    val height = h * (.025f + rng.nextFloat() * .067f)
                    val tree =
                        Path().apply {
                            moveTo(xx, yy - height)
                            lineTo(xx - height * .19f, yy)
                            lineTo(xx + height * .15f, yy)
                            close()
                        }
                    drawPath(tree, colors[1])
                }
            }
        }
        repeat(4) { i ->
            val dx = w * (.24f + i * .073f)
            val dy = h * (.52f + rng.nextFloat() * .08f)
            val u = min(h, w) * .021f
            val wing =
                Path().apply {
                    moveTo(dx - u, dy)
                    quadraticTo(dx - u * .3f, dy, dx, dy + u * .55f)
                    quadraticTo(dx + u * .35f, dy - u * .3f, dx + u, dy - u * .35f)
                }
            drawPath(wing, colors[3].copy(.8f), style = Stroke(.8.dp.toPx()))
        }
        repeat(280) {
            val xx = w * rng.nextFloat()
            val yy = h * rng.nextFloat()
            drawLine(
                Color.White.copy(.1f),
                Offset(xx, yy),
                Offset(xx + w * .015f, yy),
                .45.dp.toPx(),
            )
        }
    }
}

@Composable
internal fun CoverBook(v: Volume, modifier: Modifier) {
    val c = LocalContext.current
    val poster by
        produceState<android.graphics.Bitmap?>(null, v.id, v.cover, v.customCover, v.at) {
            value = BookFiles.cover(c, v, 430)
        }
    val shape = RoundedCornerShape(3.dp, 10.dp, 10.dp, 3.dp)
    Box(modifier.shadow(4.dp, shape).clip(shape)) {
        val pic = poster
        if (pic != null)
            Image(
                pic.asImageBitmap(),
                v.title,
                Modifier.fillMaxSize(),
                contentScale = if (v.kind == "PDF") ContentScale.FillWidth else ContentScale.Crop,
                alignment = Alignment.TopCenter,
            )
        else {
            BookLandscape(
                (v.id + v.title).hashCode() +
                    when (v.kind) {
                        "EPUB" -> 2
                        "MD" -> 1
                        else -> 0
                    },
                Modifier.matchParentSize(),
            )
            Column(
                Modifier.fillMaxSize().padding(start = 12.dp, end = 8.dp, top = 13.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    v.title,
                    color = Color.White,
                    fontFamily = WenKai,
                    fontWeight = FontWeight.Medium,
                    fontSize = 17.sp,
                    lineHeight = 22.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (v.author.isNotBlank())
                    Text(
                        v.author,
                        color = Color.White.copy(.8f),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
        }
        Box(
            Modifier.width(10.dp)
                .fillMaxHeight()
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Black.copy(.27f),
                            Color.White.copy(.15f),
                            Color.Black.copy(.13f),
                            Color.Transparent,
                        )
                    )
                )
        )
    }
}
