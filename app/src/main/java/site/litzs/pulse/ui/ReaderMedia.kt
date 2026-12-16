package site.litzs.pulse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

// Send one paragraph at a time. Cancellation or leaving the foreground always
// closes the speech engine, including while its service is still connecting.
private suspend fun speak(c: Context, lines: List<ReaderBlock>, speed: Float, first: Int, progress: (Int) -> Unit) {
    val started = CompletableDeferred<Int>()
    val engine = TextToSpeech(c.applicationContext) { started.complete(it) }
    val signals = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
    try {
        check(withTimeoutOrNull(12000) { started.await() } == TextToSpeech.SUCCESS)
        val hasHan = lines.asSequence().flatMap { it.runs.asSequence() }.take(16).any { run ->
            run.text.any { it in '\u3400'..'\u9fff' }
        }
        val languages = listOf(if (hasHan) "zh" else "en", Locale.getDefault().language).distinct()
        val voices = engine.voices.orEmpty().filter {
            !it.isNetworkConnectionRequired && "notInstalled" !in it.features.orEmpty()
        }
        val voice = languages.firstNotNullOfOrNull { lang ->
            voices.filter { it.locale.language == lang }.maxByOrNull { it.quality }
        } ?: voices.firstOrNull()
        check(voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS &&
            engine.voice?.isNetworkConnectionRequired == false)
        check(engine.setSpeechRate(speed) == TextToSpeech.SUCCESS)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) { signals.trySend(utteranceId to true) }
            @Deprecated("Required by UtteranceProgressListener")
            override fun onError(utteranceId: String) { signals.trySend(utteranceId to false) }
            override fun onStop(utteranceId: String, interrupted: Boolean) { signals.trySend(utteranceId to false) }
        })
        for (index in first..lines.lastIndex) {
            currentCoroutineContext().ensureActive()
            val line = lines[index].runs.joinToString("") { it.text }.trim()
            if (line.isEmpty()) continue
            progress(index)
            val id = index.toString()
            check(engine.speak(line, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS)
            var result = signals.receive()
            while (result.first != id) result = signals.receive()
            check(result.second)
        }
    } finally {
        signals.close()
        engine.stop()
        engine.shutdown()
    }
}

@Composable
internal fun ReaderVoice(
    lines: List<ReaderBlock>?, style: ReadingStyle, first: () -> Int,
    notice: (String) -> Unit, progress: (Int?) -> Unit,
) {
    val c = LocalContext.current
    val jobs = rememberCoroutineScope()
    var reading by remember { mutableStateOf<Job?>(null) }
    var paragraph by remember { mutableIntStateOf(-1) }
    var confirm by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(false) }
    val readable = remember(lines) {
        lines.orEmpty().indices.filter { i -> lines?.get(i)?.runs?.any { it.text.isNotBlank() } == true }
    }
    fun stop() {
        reading?.cancel()
        reading = null
        paragraph = -1
        progress(null)
        controls = false
    }
    fun play(from: Int) {
        val text = lines ?: return
        if (readable.isEmpty()) return
        val start = readable.firstOrNull { it >= from } ?: readable.last()
        reading?.cancel()
        paragraph = start
        notice("")
        controls = false
        val job = jobs.launch(start = CoroutineStart.LAZY) {
            try {
                speak(c, text, style.readSpeed, start) {
                    paragraph = it
                    progress(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice("无法朗读，请检查系统语音引擎及离线语音包。")
            } finally {
                if (reading === coroutineContext.job) stop()
            }
        }
        reading = job
        job.start()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stop(); confirm = false }
    DisposableEffect(lines, style.readSpeed) { onDispose { stop() } }
    Box {
        IconButton({
            if (paragraph < 0) confirm = true else controls = true
        }, enabled = readable.isNotEmpty()) {
            Glyph(if (reading != null) Mark.PAUSE else Mark.HEADSET, style.foreground, 21.dp,
                if (paragraph >= 0) "朗读控制" else "朗读正文")
        }
        if (paragraph >= 0) DropdownMenu(controls, { controls = false }) {
            val n = readable.indexOf(paragraph)
            Small("朗读 · 第 " + (n + 1) + " / " + readable.size + " 段", Tide, Modifier.padding(16.dp))
            DropdownMenuItem(text = { Text(if (reading != null) "暂停朗读" else "从本段继续") }, onClick = {
                if (reading == null) play(paragraph)
                else {
                    val paused = reading
                    reading = null
                    paused?.cancel()
                    controls = false
                }
            })
            DropdownMenuItem(text = { Text("上一段") }, enabled = n > 0, onClick = { play(readable[n - 1]) })
            DropdownMenuItem(text = { Text("下一段") }, enabled = n in 0 until readable.lastIndex,
                onClick = { play(readable[n + 1]) })
            DropdownMenuItem(text = { Text("停止朗读") }, onClick = ::stop)
        }
    }
    if (confirm && readable.isNotEmpty()) AlertDialog({ confirm = false },
        title = { Text("从当前段落朗读？") },
        text = { Text("只用已安装的离线声音。可暂停或跳到相邻段落，切换文章或离开应用就停止。") },
        confirmButton = { TextButton({ confirm = false; play(first()) }) { Text("开始朗读") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

// A small in-memory album is scoped to the displayed story. No background prefetch or disk cache.
internal class ReaderAlbum(val urls: List<String>) {
    var index by mutableIntStateOf(-1)
    var loaded by mutableStateOf<Map<String, ImageBitmap>>(emptyMap())
        private set

    suspend fun load(url: String, session: ReaderSession) {
        require(url in urls && readerFigure("image", url, "") != null)
        val data = session.image(url)
        val picture = withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            require(options.outWidth in 1..50000 && options.outHeight in 1..50000)
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) {
                options.inSampleSize *= 2
            }
            requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options)).asImageBitmap()
        }
        currentCoroutineContext().ensureActive()
        loaded = (loaded - url).entries.lastOrNull()?.let { mapOf(it.key to it.value, url to picture) }
            ?: mapOf(url to picture)
    }
}

@Composable
internal fun ReaderInlineFigure(
    ref: ReaderFigure, album: ReaderAlbum, session: ReaderSession, style: ReadingStyle,
) {
    val c = LocalContext.current
    val jobs = rememberCoroutineScope()
    var request by remember(ref) { mutableStateOf<Job?>(null) }
    var error by remember(ref) { mutableStateOf("") }
    var confirm by remember(ref) { mutableStateOf(false) }
    val host = ref.url.toHttpUrlOrNull()?.host ?: return
    val image = ref.type == "image"
    val kind = when (ref.type) { "audio" -> "音频"; "video" -> "视频"; else -> "图片" }
    val picture = album.loaded[ref.url]
    val label = ref.label.ifEmpty { kind }
    Column(Modifier.fillMaxWidth().padding(horizontal = style.picturePadding.dp)
        .padding(bottom = style.gap.dp).clip(RoundedCornerShape(style.pictureCorners.dp))
        .background(style.accent.copy(alpha = .07f)),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (image && picture != null) {
            Image(picture, label, Modifier.fillMaxWidth().heightIn(max = 600.dp)
                .clickable(onClickLabel = "放大图片") { album.index = album.urls.indexOf(ref.url) },
                contentScale = if (style.maximize) ContentScale.FillWidth else ContentScale.Fit)
        } else {
            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph(if (image) Mark.EYE else Mark.PLAY, style.accent, 22.dp)
                Column(Modifier.weight(1f)) {
                    Strong(label, 15, style.foreground, lines = 2)
                    Small(if (image) "点按后从 " + host + " 载入" else host, style.muted, lines = 2)
                }
                if (request != null) TextButton({ request?.cancel() }) { Text("取消", color = style.accent) }
                else TextButton({
                    if (!image) confirm = true
                    else request = jobs.launch {
                        error = ""
                        try {
                            album.load(ref.url, session)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = rssMessage(e)
                        } finally { request = null }
                    }
                }) { Text(if (image) if (error.isEmpty()) "载入图片" else "重试" else "打开" + kind, color = style.accent) }
            }
            if (request != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) Small(error, style.accent, Modifier.padding(12.dp), lines = 3)
        }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("在外部应用打开" + kind + "？") },
        text = { Text("媒体来自 " + host + "，将交给系统选择的应用播放。") },
        confirmButton = { TextButton({ confirm = false; visit(c, ref.url) }) { Text("打开") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

@Composable
internal fun ReaderPictures(urls: List<String>, session: ReaderSession, style: ReadingStyle) {
    val album = remember(urls) { ReaderAlbum(urls.filter { readerFigure("image", it, "") != null }) }
    if (album.urls.isEmpty()) return
    TextButton({ album.index = 0 }) { Text("图片 · " + album.urls.size, color = style.accent) }
    ReaderGallery(album, session, style)
}

@Composable
internal fun ReaderGallery(album: ReaderAlbum, session: ReaderSession, style: ReadingStyle) {
    val urls = album.urls
    val index = album.index
    val url = urls.getOrNull(index)
    if (url == null) return
    Dialog({ album.index = -1 }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        key(url) {
            val c = LocalContext.current
            val scope = rememberCoroutineScope()
            var request by remember { mutableIntStateOf(0) }
            val bitmap = album.loaded[url]
            var error by remember { mutableStateOf("") }
            var saved by remember { mutableStateOf("") }
            val output = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
                val image = bitmap
                if (uri != null && image != null) scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            require(uri.scheme == "content")
                            requireNotNull(c.contentResolver.openOutputStream(uri, "wt")).use {
                                check(image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        }
                        saved = "已保存显示的图片"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { saved = "未能保存，请更换目标位置" }
                }
            }
            LaunchedEffect(request) {
                if (request == 0) return@LaunchedEffect
                try {
                    error = ""
                    album.load(url, session)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = rssMessage(e) }
            }
            Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Small((index + 1).toString() + " / " + urls.size, Color.White, Modifier.weight(1f))
                    if (bitmap != null) TextButton({ output.launch("Litz-image.png") }) { Text("保存图片", color = Foam) }
                    IconButton({ album.index = -1 }) { Glyph(Mark.CLOSE, Color.White, 20.dp, "关闭图片") }
                }
                if (saved.isNotBlank()) Small(saved, Cloud, Modifier.padding(horizontal = 18.dp))
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val picture = bitmap
                    if (picture != null) {
                        var zoom by remember { mutableFloatStateOf(1f) }
                        var shift by remember { mutableStateOf(Offset.Zero) }
                        var center by remember { mutableStateOf(Offset.Zero) }
                        val transform = rememberTransformableState { centroid, scale, pan, _ ->
                            val next = (zoom * scale).coerceIn(1f, 6f)
                            val pivot = if (centroid == Offset.Unspecified) Offset.Zero else centroid - center
                            val moved = pivot - (pivot - shift) * (next / zoom) + pan
                            val bounds = center * (next - 1f)
                            shift = Offset(moved.x.coerceIn(-bounds.x, bounds.x), moved.y.coerceIn(-bounds.y, bounds.y))
                            zoom = next
                        }
                        Image(picture, "正文图片", Modifier.fillMaxSize().padding(horizontal = style.picturePadding.dp)
                            .clip(RoundedCornerShape(style.pictureCorners.dp))
                            .onSizeChanged { center = Offset(it.width / 2f, it.height / 2f) }
                            .transformable(transform).graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = shift.x.coerceIn(-size.width * (zoom - 1) / 2, size.width * (zoom - 1) / 2)
                            translationY = shift.y.coerceIn(-size.height * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                        }, contentScale = if (style.maximize) ContentScale.FillWidth else ContentScale.Fit)
                    } else if (request == 0 || error.isNotBlank()) {
                        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Strong("载入这张图片？", 20, Color.White)
                            Small("会直连 " + url.toHttpUrlOrNull()?.host + "，仅供本次浏览，最大 5 MiB。", Cloud, lines = 4)
                            if (error.isNotBlank()) Small(error, Apricot, lines = 3)
                            Button({ request++ }) { Text(if (request == 0) "载入图片" else "重试") }
                        }
                    } else CircularProgressIndicator(color = Color.White)
                }
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    IconButton({ album.index-- }, enabled = index > 0) {
                        Glyph(Mark.BACK, if (index > 0) Color.White else Quiet, 18.dp, "上一张")
                    }
                    IconButton({ album.index++ }, enabled = index < urls.lastIndex) {
                        Glyph(Mark.NEXT, if (index < urls.lastIndex) Color.White else Quiet, 18.dp, "下一张")
                    }
                }
            }
        }
    }
}
