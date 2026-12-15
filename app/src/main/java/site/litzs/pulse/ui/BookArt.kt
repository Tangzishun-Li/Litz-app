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
import androidx.compose.ui.geometry.Size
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

/** Cached, seeded woodcut for books without a jacket. Keep draw work independent of
 * the number of grain strokes and avoid rebuilding paths on every invalidation. */
@Composable
internal fun BookLandscape(seed: Int, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@drawWithCache onDrawBehind { }
        val ink=woodcut(seed,w,h)
        onDrawBehind(ink)
    })
}

private val skies = listOf(
            listOf(0xff284040, 0xff42635a, 0xff81a188, 0xffffce91, 0xff193634),
            listOf(0xff24375b, 0xff425d89, 0xff879db6, 0xffffdc9a, 0xff152540),
            listOf(0xff624237, 0xffaa604a, 0xffdd9369, 0xfff6d68f, 0xff352d31),
            listOf(0xff3c374e, 0xff735f80, 0xffab8997, 0xffffcb95, 0xff30293f),
            listOf(0xff34515c, 0xff477180, 0xff8cbab6, 0xfff5d2a4, 0xff173845),
        ).map { palette->palette.map { Color(it) } }

private fun Density.woodcut(seed:Int,w:Float,h:Float):DrawScope.()->Unit {
        val colors=skies[seed.mod(skies.size)]
        if (seed.floorDiv(5).mod(5)!=0) return jacketScene(seed,w,h,colors)
        val rng = kotlin.random.Random(seed)
        val sky = Brush.verticalGradient(colors.take(3))
        val x = w * (.44f + rng.nextFloat() * .35f)
        val y = h * .64f
        val rays = FloatArray(7 * 4)
        repeat(7) { n ->
            val yy = y + h * (n - 2) * .027f
            val xx = x + w * rng.nextFloat() * .22f
            val k = n * 4
            rays[k] = xx - w * .19f
            rays[k + 1] = yy
            rays[k + 2] = xx + w * .20f
            rays[k + 3] = yy
        }
        val trees = Path()
        val hills = List(3) { i ->
            val phase = rng.nextFloat() * 6.3f
            fun height(p: Float): Float =
                h * (.662f + i * .105f + .070f * sin(p * 7 + phase) +
                    .022f * sin(p * 12 - phase) + .008f * cos(p * 33 + phase))
            val hill = Path().apply {
                moveTo(0f, h)
                for (n in 0..72) lineTo(w * n / 72f, height(n / 72f) + h * rng.nextFloat() * .009f)
                lineTo(w, h)
                close()
            }
            if (i == 1) repeat(22) {
                val xx = w * rng.nextFloat()
                val yy = height(xx / w) + h * .02f
                val length = h * (.025f + rng.nextFloat() * .067f)
                trees.moveTo(xx, yy - length)
                trees.lineTo(xx - length * .19f, yy)
                trees.lineTo(xx + length * .15f, yy)
                trees.close()
            }
            hill
        }
        val birds = Path()
        repeat(4) { i ->
            val dx = w * (.24f + i * .073f)
            val dy = h * (.52f + rng.nextFloat() * .08f)
            val u = min(h, w) * .021f
            birds.moveTo(dx - u, dy)
            birds.quadraticTo(dx - u * .3f, dy, dx, dy + u * .55f)
            birds.quadraticTo(dx + u * .35f, dy - u * .3f, dx + u, dy - u * .35f)
        }
        val grain = FloatArray(280 * 4)
        repeat(280) { i ->
            val dx = w * rng.nextFloat()
            val dy = h * rng.nextFloat()
            val k = i * 4
            grain[k] = dx
            grain[k + 1] = dy
            grain[k + 2] = dx + w * .015f
            grain[k + 3] = dy
        }
        fun ink(tint: Color, width: Dp) = Paint().apply {
            color = tint
            style = PaintingStyle.Stroke
            strokeWidth = width.toPx()
            isAntiAlias = true
        }
        val sunlight = ink(colors[3].copy(.36f), .65.dp)
        val texture = ink(Color.White.copy(.1f), .45.dp)
        val outline = Stroke(.8.dp.toPx())
        return {
            drawRect(sky)
            drawCircle(colors[3], min(h, w) * .145f, Offset(x, y))
            drawIntoCanvas { it.drawRawPoints(PointMode.Lines, rays, sunlight) }
            drawPath(hills[0], colors[2])
            drawPath(hills[1], colors[1])
            drawPath(trees, colors[1])
            drawPath(hills[2], colors[4])
            drawPath(birds, colors[3].copy(.8f), style = outline)
            drawIntoCanvas { it.drawRawPoints(PointMode.Lines, grain, texture) }
        }
}

/** Books without a jacket share a finite set of landscapes. Their letters, author,
 * status and progress remain native text. No per-book bitmap or disk lookup for TXT. */
internal object ShelfLandscapes {
    const val count=25
    // Pick from two independent portions of the immutable content id. Retitling,
    // reordering or changing a folder must not change an unassigned print.
    fun automatic(id:String):Int {
        if(id.length!=32)return id.hashCode().mod(count)
        val palette=id.take(6).toIntOrNull(16)?:return id.hashCode().mod(count)
        val subject=id.takeLast(6).toIntOrNull(16)?:return id.hashCode().mod(count)
        return subject.mod(5)*5 + palette.mod(5)
    }
    private val images=android.util.LruCache<Int,ImageBitmap>(count)
    private val queue=Dispatchers.Default.limitedParallelism(1)
    fun peek(id:Int)=images.get(id.mod(count))
    suspend fun get(id:Int):ImageBitmap=peek(id)?:withContext(queue) {
        val seed=id.mod(count)
        peek(id)?:ImageBitmap(240,336).also {bitmap->
            val density=Density(2f)
            val render=density.woodcut(seed,240f,336f)
            CanvasDrawScope().draw(density,LayoutDirection.Ltr,Canvas(bitmap),Size(240f,336f),render)
            bitmap.prepareToDraw()
            images.put(seed,bitmap)
        }
    }
}

@Composable
internal fun JacketArt(seed:Int,modifier:Modifier){
    val artId=seed.mod(ShelfLandscapes.count)
    val available=remember(artId){ShelfLandscapes.peek(artId)}
    val pic=available ?: key(artId){
        produceState<ImageBitmap?>(null,artId){
            value=ShelfLandscapes.get(artId)
        }.value
    }
    if(pic!=null)Image(pic,null,modifier,contentScale=ContentScale.FillBounds)
    else Spacer(modifier.background(skies[artId.mod(skies.size)][0]))
}

@Composable
internal fun CoverBook(v: Volume, modifier: Modifier) {
    val c = LocalContext.current
    val pic=if(v.plate>=0 || v.cover.isEmpty() && !v.customCover && !v.online && v.kind!="PDF")null else {
        val revision by BookFiles.coverVersion.collectAsState()
        key(v.id,v.cover,v.customCover,revision){
            produceState<android.graphics.Bitmap?>(null) {
                value=BookFiles.shelfCover(c,v,350)
            }.value
        }
    }
    val shape=RoundedCornerShape(3.dp,10.dp,10.dp,3.dp)
    Box(modifier.shadow(3.dp,shape,clip=true)) {
        if (pic != null)
            Image(
                pic.asImageBitmap(),
                v.title,
                Modifier.fillMaxSize(),
                contentScale = if (v.kind == "PDF") ContentScale.FillWidth else ContentScale.Crop,
                alignment = Alignment.TopCenter,
            )
        else {
            JacketArt(
                v.plate.takeIf {it>=0}?:ShelfLandscapes.automatic(v.id),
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
