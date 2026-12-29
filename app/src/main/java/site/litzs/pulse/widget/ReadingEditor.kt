package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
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
import site.litzs.pulse.ui.*

class ReadingPin : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
        if (!BookWidgets.owns(c, id) || !Part.READER.enabled(c)) return
        val kind = intent.getIntExtra("kind", 0).takeIf { it in BookWidgets.names.indices } ?: return
        val book = intent.getStringExtra("book").orEmpty().take(32)
        val note = intent.getStringExtra("note").orEmpty().take(64)
        val detail = intent.getBooleanExtra("detail", false)
        BookWidgets.save(c, id, ReadingFace(kind, book, note, detail), this)
    }

    companion object {
        internal fun intent(c: Context, face: ReadingFace): PendingIntent {
            val i =
                Intent(c, ReadingPin::class.java).apply {
                    action = "site.litzs.pulse.READING_PIN"
                    data = Uri.parse("pulse-widget://pin/" + java.util.UUID.randomUUID().toString())
                    putExtra("kind", face.kind)
                    putExtra("book", face.id)
                    putExtra("note", face.annotation)
                    putExtra("detail", face.detail)
                }
            val flags =
                PendingIntent.FLAG_ONE_SHOT or
                    (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            return PendingIntent.getBroadcast(c, 0, i, flags)
        }
    }
}

@Composable
internal fun ReadingPreview(face: ReadingFace) {
    val ctx = LocalContext.current
    val g = rememberHighlight(Part.READER)
    val tick by ReaderStore.rev.collectAsState()
    val updates = if (face.kind == READING_FOLLOW) {
        key(tick) {
            produceState(ReadingUpdates(), ctx) {
                value = withContext(Dispatchers.IO) { ReadingUpdates.load(ctx) }
            }.value
        }
    } else ReadingUpdates()
    BoxWithConstraints(
        Modifier.fillMaxWidth().aspectRatio(320f / 136)
            .clip(RoundedCornerShape(19.dp))
            .testTag("reading-widget-preview")
    ) {
        val w=maxWidth.value
        val h=maxHeight.value
        val image=remember(g,tick,face,w,h,updates) {
            val data=BookWidgets.current(ctx,face,g)
            Board.render(ctx,w,h,950000) { reading(ctx,face,data,updates) }
        }
        val description = if (face.kind == READING_FOLLOW) updates.description(face.detail) else face.label
        Image(image.asImageBitmap(),description,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
    }
}

@Composable
internal fun EditReadingWidget(id: Int, close: () -> Unit, done: (ReadingFace) -> Unit) {
    val c = LocalContext.current
    val original = remember(id) { BookWidgets.face(c, id) }
    var mode by remember(id) { mutableIntStateOf(original.kind) }
    var key by remember(id) { mutableStateOf(original.id) }
    var mark by remember(id) { mutableStateOf(original.annotation) }
    var detail by remember(id) { mutableStateOf(original.detail) }
    var multiple by remember(id) { mutableStateOf(original.kind != READING_FOLLOW || original.detail) }
    val books by produceState(emptyList<Volume>(), mode in 0..1) {
        if (mode in 0..1) value = ReaderStore.books(c).filterNot { it.quiet }
    }
    val chosen = books.find { it.id == key }
    LaunchedEffect(mode, chosen?.id) {
        if (mode == 0) chosen?.let {
            BookFiles.thumbnail(c, it)
            ReaderStore.rev.value++
        }
    }
    val entries by
        produceState(emptyList<Pair<Volume, Jot>>(), books, mode) {
            value =
                if (mode == 1)
                    withContext(Dispatchers.IO) {
                        books
                            .flatMap { book ->
                                Notebook.all(c, book)
                                    .filter { !it.bookmark && it.text.isNotBlank() }
                                    .map { book to it }
                            }
                            .sortedByDescending { it.second.created }
                    }
                else emptyList()
        }
    val face =
        when (mode) {
            0 -> ReadingFace(0, key, detail = detail)
            1 -> ReadingFace(1, key, mark, detail = detail)
            READING_FOLLOW -> ReadingFace(READING_FOLLOW, detail = multiple)
            else -> ReadingFace(2, detail = detail)
        }
    val valid = mode != 1 || entries.any { it.first.id == key && it.second.id == mark }
    LibrarySheet(if (id > 0) "编辑阅读卡" else "添加阅读卡", close) {
        ChoiceRow(BookWidgets.names, mode) { mode = it }
        LazyColumn(Modifier.weight(1f)) {
            item {
                if (mode == READING_FOLLOW) BookSwitch("多本同屏", multiple) { multiple = it }
                else BookSwitch(listOf("显示上次阅读时间", "显示更多摘录", "显示七日合计")[mode], detail) { detail = it }
                ReadingPreview(face)
                Spacer(Modifier.height(10.dp))
            }
            when (mode) {
                0 -> {
                    item {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { key = "" }
                                .padding(vertical = 15.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Strong("跟随最近阅读", 16, Tide, Modifier.weight(1f))
                            if (key.isEmpty()) Glyph(Mark.DONE, Tide)
                        }
                        HorizontalDivider(color = Line)
                    }
                    items(books, key = { it.id }) { v ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { key = v.id }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Strong(v.title)
                                Small(
                                    v.kind +
                                        "  ·  " +
                                        v.progress +
                                        "%  ·  " +
                                        v.pages[v.page].title,
                                    lines = 1,
                                )
                            }
                            if (chosen?.id == v.id) Glyph(Mark.DONE, Tide)
                        }
                    }
                }
                1 -> {
                    if (entries.isEmpty()) item { Notice("还没有摘录") }
                    items(entries, key = { it.first.id + it.second.id }) { (v, n) ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    key = v.id
                                    mark = n.id
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Small(v.title + " · " + n.point.title, Tide)
                                Strong(n.text, 16, lines = 3)
                            }
                            if (face.id == v.id && mark == n.id) Glyph(Mark.DONE, Tide)
                        }
                        HorizontalDivider(color = Line)
                    }
                }
                else -> Unit
            }
        }
        Button(
            onClick = { done(face) },
            enabled = valid,
            modifier = Modifier.fillMaxWidth().padding(vertical = 13.dp)
                .heightIn(min = 48.dp)
                .testTag("reading-widget-save"),
        ) {
            Text(if (id > 0) "保存这张卡" else "添加到桌面")
        }
    }
}
