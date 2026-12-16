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
    var confirm by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { reading?.cancel() }
    DisposableEffect(lines, style.readSpeed) {
        onDispose { reading?.cancel() }
    }
    IconButton({
        if (reading == null) confirm = true else reading?.cancel()
    }, enabled = !lines.isNullOrEmpty()) {
        Glyph(if (reading != null) Mark.PAUSE else Mark.HEADSET, style.foreground, 21.dp,
            if (reading != null) "停止朗读" else "朗读正文")
    }
    if (confirm && !lines.isNullOrEmpty()) AlertDialog({ confirm = false },
        title = { Text("从当前段落朗读？") },
        text = { Text("正文会交给系统语音引擎。只选已安装的离线声音，切换文章或离开应用就停止。") },
        confirmButton = {
            TextButton({
                confirm = false
                notice("")
                val start = first().coerceIn(0, lines.lastIndex)
                reading = jobs.launch {
                    try {
                        speak(c, lines, style.readSpeed, start, progress)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice("无法朗读，请检查系统语音引擎及离线语音包。") }
                    finally { progress(null); reading = null }
                }
            }) { Text("开始朗读") }
        }, dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

@Composable
internal fun ReaderPictures(urls: List<String>, session: ReaderSession, style: ReadingStyle) {
    var index by remember(urls) { mutableIntStateOf(-1) }
    val url = urls.getOrNull(index)
    TextButton({ index = 0 }) { Text("图片 · " + urls.size, color = style.accent) }
    if (url == null) return
    Dialog({ index = -1 }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        key(url) {
            val c = LocalContext.current
            val scope = rememberCoroutineScope()
            var request by remember { mutableIntStateOf(0) }
            var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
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
                    val data = session.image(url)
                    bitmap = withContext(Dispatchers.Default) {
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
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { error = rssMessage(e) }
            }
            Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Small((index + 1).toString() + " / " + urls.size, Color.White, Modifier.weight(1f))
                    if (bitmap != null) TextButton({ output.launch("Litz-image.png") }) { Text("保存图片", color = Foam) }
                    IconButton({ index = -1 }) { Glyph(Mark.CLOSE, Color.White, 20.dp, "关闭图片") }
                }
                if (saved.isNotBlank()) Small(saved, Cloud, Modifier.padding(horizontal = 18.dp))
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val picture = bitmap
                    if (picture != null) {
                        var zoom by remember { mutableFloatStateOf(1f) }
                        var shift by remember { mutableStateOf(Offset.Zero) }
                        val transform = rememberTransformableState { scale, pan, _ ->
                            zoom = (zoom * scale).coerceIn(1f, 6f)
                            shift = if (zoom == 1f) Offset.Zero else shift + pan
                        }
                        Image(picture, "正文图片", Modifier.fillMaxSize().padding(horizontal = style.picturePadding.dp)
                            .clip(RoundedCornerShape(style.pictureCorners.dp)).graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = shift.x.coerceIn(-size.width * (zoom - 1) / 2, size.width * (zoom - 1) / 2)
                            translationY = shift.y.coerceIn(-size.height * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                        }.transformable(transform), contentScale = if (style.maximize) ContentScale.FillWidth else ContentScale.Fit)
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
                    IconButton({ index-- }, enabled = index > 0) {
                        Glyph(Mark.BACK, if (index > 0) Color.White else Quiet, 18.dp, "上一张")
                    }
                    IconButton({ index++ }, enabled = index < urls.lastIndex) {
                        Glyph(Mark.NEXT, if (index < urls.lastIndex) Color.White else Quiet, 18.dp, "下一张")
                    }
                }
            }
        }
    }
}
