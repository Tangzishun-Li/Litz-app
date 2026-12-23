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
        val kind = intent.getIntExtra("kind", 0).coerceIn(0, 2)
        val book = intent.getStringExtra("book").orEmpty().take(32)
        val note = intent.getStringExtra("note").orEmpty().take(64)
        val detail = intent.getBooleanExtra("detail", false)
        BookWidgets.save(c, id, ReadingFace(kind, book, note, detail))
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
    BoxWithConstraints(
        Modifier.fillMaxWidth().aspectRatio(320f / 136)
            .clip(RoundedCornerShape(19.dp))
            .testTag("reading-widget-preview")
    ) {
        val w=maxWidth.value
        val h=maxHeight.value
        val image=remember(g,tick,face,w,h) {
            val data=BookWidgets.current(ctx,face,g)
            Board.render(ctx,w,h,950000) { reading(ctx,face,data) }
        }
        Image(image.asImageBitmap(),face.label,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
    }
}

@Composable
internal fun EditReadingWidget(id: Int, close: () -> Unit, done: (ReadingFace) -> Unit) {
    val c = LocalContext.current
    val books by produceState(emptyList<Volume>()) { value = ReaderStore.books(c) }
    val original = remember(id) { BookWidgets.face(c, id) }
    var mode by remember { mutableIntStateOf(original.kind) }
    var key by remember { mutableStateOf(original.id) }
    var mark by remember { mutableStateOf(original.annotation) }
    var detail by remember { mutableStateOf(original.detail) }
    val chosen = books.find { it.id == key }
    LaunchedEffect(chosen?.id) {
        chosen?.let {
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
            0 -> ReadingFace(0, chosen?.id.orEmpty(), detail = detail)
            1 -> ReadingFace(1, key, mark, detail = detail)
            else -> ReadingFace(2, detail = detail)
        }
    val valid = mode != 1 || entries.any { it.first.id == key && it.second.id == mark }
    LibrarySheet(if (id > 0) "编辑阅读卡" else "添加阅读卡", close) {
        ChoiceRow(BookWidgets.names, mode) { mode = it }
        BookSwitch("增量信息", detail, "空间足够时显示上次阅读、更多摘录行或七日合计") { detail = it }
        ReadingPreview(face)
        Spacer(Modifier.height(10.dp))
        when (mode) {
            0 -> {
                Small("点桌面卡直接续读。多张卡可以各自固定不同的书。", lines = 2)
                LazyColumn(Modifier.weight(1f)) {
                    item {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { key = "" }
                                .padding(vertical = 15.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Strong("跟随最近阅读", 16, Tide, Modifier.weight(1f))
                            if (chosen == null) Glyph(Mark.DONE, Tide)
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
            }
            1 -> {
                Small("只展示选中的原文。点击卡片可回到对应段落。", lines = 2)
                if (entries.isEmpty()) Notice("还没有摘录。阅读文字书时长按选字，选择「划线」或「笔记」。")
                LazyColumn(Modifier.weight(1f)) {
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
            }
            else -> {
                Small("按阅读时间画出近七天的柱状图，最右侧是今天。退出阅读时更新，点击打开书房。", lines = 4)
                Spacer(Modifier.weight(1f))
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
