package site.litzs.pulse

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.lang.reflect.Proxy
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Deck
import site.litzs.pulse.data.Track
import site.litzs.pulse.rss.ReaderCards
import site.litzs.pulse.widget.Board
import site.litzs.pulse.widget.ReadingUpdate
import site.litzs.pulse.widget.ReadingUpdates
import site.litzs.pulse.widget.RecordCards
import site.litzs.pulse.widget.RecordStyle
import site.litzs.pulse.widget.readingFollow

@Composable
internal fun WidgetsPreview542() {
    val base = LocalContext.current
    BoxWithConstraints(
        Modifier.fillMaxSize().testTag("widgets-preview-542")
            .background(Color(0xffdce7e6)).padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        val w = maxWidth.value.roundToInt()
        val total = (maxHeight.value - 144f).roundToInt().coerceIn(440, 660)
        val articleH = (total * .34f).roundToInt()
        val followH = (total * .39f).roundToInt()
        val albumH = total - articleH - followH
        val cards = remember(base, w, total) {
            val previewContext = WidgetsContext542(base)
            val article = widgetBitmap542(previewContext, ReaderCards.preview(previewContext, w, articleH), w, articleH)
            val books = listOf(
                ReadingUpdate("a", "风从群岛来", "第 128 章  灯塔以北的回信", 3, false),
                ReadingUpdate("b", "白鹭穿过旧车站", "第 76 章  雨后开放的月台", 1, false),
                ReadingUpdate("c", "星图保管人", "第 215 章  夏季大三角", 6, false),
                ReadingUpdate("d", "明天去远行", "第 42 章  逆着潮水靠岸", 2, false),
            )
            val follow = Board.render(previewContext, w.toFloat(), followH.toFloat(), 950_000) {
                readingFollow(previewContext, true, ReadingUpdates(books, books.size))
            }
            val track = Track("demo-2", "日落航线", "南岸乐队", "橘色海面", "本机", 234, "song", "", "", 0L, "")
            val queue = Deck(
                listOf(track.copy(key = "demo-1", name = "渡口"), track,
                    track.copy(key = "demo-3", name = "晚风入港")),
                index = 1, playing = true,
            )
            val album = RecordCards.content(previewContext, RecordStyle.ALBUM, 54201, w, queue, emptyList(), 0,
                sunsetCover542(), albumH)
            listOf(
                Triple("最新文章", articleH, article),
                Triple("阅读追更", followH, follow),
                Triple("唱片封面", albumH, widgetBitmap542(previewContext, album, w, albumH)),
            )
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
            cards.forEach { (name, height, image) ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, modifier = Modifier.padding(start = 4.dp), color = Color(0xff213e42),
                        fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
                    Image(image.asImageBitmap(), name, Modifier.fillMaxWidth().height(height.dp),
                        contentScale = ContentScale.FillBounds)
                }
            }
        }
    }
}

// Same inflation path as the instrumentation gallery. No live clickable view is attached.
private fun widgetBitmap542(c: Context, views: RemoteViews, width: Int, height: Int): Bitmap {
    val density = c.resources.displayMetrics.density
    val w = (width * density).roundToInt()
    val h = (height * density).roundToInt()
    val root = views.apply(c, FrameLayout(c))
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }
}

// The real renderers consult preferences. All reads are served from immutable synthetic fixtures.
private class WidgetsContext542(base: Context) : ContextWrapper(base) {
    private val who = "a".repeat(64)
    private val rows = JSONArray().put(JSONObject()
        .put("title", "退潮以后，沿着海岸线寻找候鸟南迁的下一站")
        .put("excerpt", "清晨六点，滩涂上已经聚满了白鹭。观察员沿着旧堤岸走了三公里，在一片芦苇旁重新找到了去年秋天标记的那只小鸟。")
        .put("source", "河岸观察").put("published", 1_798_506_000L).put("unread", true))
    private val reader = mapOf<String, Any>(
        "account" to who, "enabled.$who" to true, "titles.$who" to true,
        "excerpts.$who" to true, "count" to 7, "title" to "未读 7", "display_v2" to rows.toString(),
    )
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val values: Map<String, Any> = when (name) {
            "rss-reader-clock" -> mapOf("selected" to who)
            "rss-reader-glance" -> reader
            "music-controls" -> mapOf("detail-record-54201" to true)
            else -> emptyMap()
        }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            val key = args?.firstOrNull() as? String
            when (method.name) {
                "contains" -> key != null && values.containsKey(key)
                "getAll" -> values
                "getBoolean", "getInt", "getFloat", "getLong", "getString", "getStringSet" ->
                    key?.let(values::get) ?: args?.getOrNull(1)
                else -> error("Read-only widget fixture: " + method.name)
            }
        } as SharedPreferences
    }
}

// Original square artwork only. The jacket, vinyl, labels and controls are all RecordCards.
private fun sunsetCover542(): Bitmap {
    val art = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
    val c = Canvas(art)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.shader = LinearGradient(0f, 0f, 0f, 204f, 0xffba5558.toInt(), 0xffffbd75.toInt(), Shader.TileMode.CLAMP)
    c.drawRect(0f, 0f, 320f, 320f, p)
    p.shader = null
    p.color = 0xffffebad.toInt()
    c.drawCircle(193f, 133f, 76f, p)
    p.color = 0xff934b51.toInt()
    c.drawPath(Path().apply {
        moveTo(0f, 136f)
        cubicTo(86f, 152f, 88f, 188f, 214f, 199f)
        lineTo(0f, 200f)
        close()
    }, p)
    p.shader = LinearGradient(0f, 193f, 0f, 320f, 0xff376871.toInt(), 0xff122f41.toInt(), Shader.TileMode.CLAMP)
    c.drawRect(0f, 193f, 320f, 320f, p)
    p.shader = null
    p.color = 0xffffc47e.toInt()
    for (i in 0..13) {
        val x = 193f + (i * 23 % 19) - 9f
        val y = 197f + i * 7f
        val r = 40f - 2.45f * i
        c.drawOval(x - r, y, x + r, y + 3.2f, p)
    }
    p.color = 0xfffdf0ce.toInt()
    c.drawPath(Path().apply {
        moveTo(52f, 219f)
        lineTo(94f, 153f)
        lineTo(94f, 219f)
        close()
        moveTo(100f, 173f)
        lineTo(120f, 219f)
        lineTo(100f, 219f)
        close()
        moveTo(46f, 224f)
        lineTo(126f, 224f)
        lineTo(112f, 236f)
        lineTo(59f, 236f)
        close()
    }, p)
    return art
}
