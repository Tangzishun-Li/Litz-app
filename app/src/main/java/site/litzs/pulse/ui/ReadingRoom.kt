package site.litzs.pulse.ui

import android.content.Intent
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

@Composable
internal fun ReadingRoom(back: () -> Unit, widgetId: Int = 0) {
    val c = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var book by remember { mutableStateOf<Volume?>(null) }
    LaunchedEffect(c, widgetId) {
        book = if (widgetId > 0) site.litzs.pulse.widget.BookWidgets.target(c, widgetId)
            else ReaderStore.current(c)
        book?.let { BookFiles.thumbnail(c, it) }
        loading = false
    }
    val unlocked by site.litzs.pulse.reader.PrivateShelf.unlocked.collectAsState()
    val v = book
    if(v!=null && v.secret && !unlocked) {
        LaunchedEffect(v.id) { back() }
        return
    }
    if (v == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (loading) CircularProgressIndicator()
            else
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (widgetId > 0) "这张阅读卡已失效" else "这本书不在书架上了")
                    TextButton(onClick = back) { Text(if (widgetId > 0) "返回" else "返回书架") }
                }
        }
        return
    }
    val scope = rememberCoroutineScope()
    val r = remember(v.id) { ReadingSession(c, v, scope) }
    ReaderLifecycle(r)
    val density=androidx.compose.ui.platform.LocalDensity.current
    val layoutDirection=androidx.compose.ui.platform.LocalLayoutDirection.current
    val system=WindowInsets.systemGestures
    val width=androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.coerceAtLeast(1)
    val margin=with(density){16.dp.toPx()}
    val left=maxOf(margin,system.getLeft(density,layoutDirection).toFloat())/width
    val right=maxOf(margin,system.getRight(density,layoutDirection).toFloat())/width
    SideEffect {r.leftReserve=left.coerceAtMost(.12f);r.rightReserve=right.coerceAtMost(.12f)}
    LaunchedEffect(r.busy) {
        val request = LibraryRequest.query
        if (!r.busy && r.error.isEmpty() && request?.first == v.id) {
            LibraryRequest.query = null
            r.query = request.second
            r.searchHere = true
            r.search()
            r.page = ReaderSheet.LOOKUP
        }
    }
    val settings = remember { c.getSharedPreferences("reader_settings", 0) }
    LaunchedEffect(r.busy, r.version) {
        if (r.busy) {
            delay(22000)
            if (r.busy) {
                r.busy = false
                r.error = "排版超时。请更新 Android System WebView 或重新打开。"
            }
        } else if (r.error.isBlank() && !settings.getBoolean("hint4", false)) {
            r.message(if (v.fixed) "轻点中间打开菜单 · 双击或双指缩放" else "轻点两边翻页，中间打开菜单 · 长按文字做笔记")
            settings.edit().putBoolean("hint4", true).apply()
        }
    }
    LaunchedEffect(r.notice) {
        if (r.notice.isNotBlank()) {
            delay(2800)
            r.notice = ""
        }
    }
    ReaderSurface(r,back)
    if (v.online) SerialReader(r)
    ReadingPanels(r)
    ReadingCompanion(r)
    r.filterSeed?.let { FilterDesk(r,it){ r.filterSeed=null } }
}

private enum class ReaderReturn { INSPECT, PICTURE, SELECTION, AUTO, RESULTS, CONTROLS }

@Composable
internal fun ReaderSurface(r:ReadingSession,back:()->Unit) {
    val v=r.book
    val action = when {
        r.inspecting -> ReaderReturn.INSPECT
        r.viewingPicture -> ReaderReturn.PICTURE
        r.selection != null -> ReaderReturn.SELECTION
        r.auto -> ReaderReturn.AUTO
        !r.visible && r.browsingResults -> ReaderReturn.RESULTS
        r.visible -> ReaderReturn.CONTROLS
        else -> null
    }
    val preview = rememberLocalReturn(action != null, action ?: Unit) {
        when (action) {
            ReaderReturn.INSPECT -> r.inspecting = false
            ReaderReturn.PICTURE -> r.port.send("close-picture")
            ReaderReturn.SELECTION -> r.endSelection()
            ReaderReturn.AUTO -> r.auto = false
            ReaderReturn.RESULTS -> r.finishResults(true)
            ReaderReturn.CONTROLS -> r.visible = false
            null -> Unit
        }
    }
    // Preserve text, selection and the live reading position throughout an overlay preview.
    val overPage = action == ReaderReturn.CONTROLS || action == ReaderReturn.RESULTS ||
        action == ReaderReturn.SELECTION && !r.visible
    val paper = if (overPage) null else preview
    Box(Modifier.fillMaxSize().localReturn(paper).background(r.background).systemBarsPadding().readingKeys(r)) {
        Column(Modifier.fillMaxSize()) {
            if (r.style.heading!=0 && !v.fixed) RunningHead(r, false)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                BookmarkPull(r) {
                if(v.fixed) PicturePages(r)
                else if(r.native && r.error.isBlank()) key(r.version){NativePaper(r)}
                else if (r.error.isEmpty())
                    key(r.version) {
                        val config = remember { r.config() }
                        val viewBook=remember {r.displayCopy()}
                        val dx=r.style.side-r.style.rightInset
                        val dy=r.style.margin-r.style.bottomInset
                        PaperView(viewBook, config, r.port, Modifier.fillMaxSize().absolutePadding(
                            left=max(dx,0).dp,top=max(dy,0).dp,right=max(-dx,0).dp,bottom=max(-dy,0).dp
                        ), r::event)
                    }
                }
                if (r.style.ruler && !v.fixed && !r.visible && !r.viewingPicture) FocusBar(r)
                if (r.busy)
                    Box(
                        Modifier.fillMaxSize().background(r.background),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            Modifier.size(26.dp),
                            color = r.foreground,
                            strokeWidth = 2.dp,
                        )
                    }
                if (r.error.isNotBlank())
                    Column(
                        Modifier.fillMaxSize().padding(26.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Glyph(Mark.READ, r.foreground, 44.dp)
                        Spacer(Modifier.height(22.dp))
                        Text(r.error, color = r.foreground)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { r.reload(r.fallback) }) { Text("重新打开") }
                        if(v.online)TextButton({r.swap()}){Text("换源")}
                        if (v.kind == "EPUB")
                            TextButton(onClick = { r.reload(!r.fallback) }) {
                                Text(
                                    if (r.fallback) "恢复原书排版" else "用兼容文字模式打开",
                                    color = r.foreground,
                                )
                            }
                        TextButton(onClick = back) { Text("返回", color = r.foreground) }
                    }
            }
            if (r.style.showFooter) ReadingMusic(r)
        }
        if (!r.visible && !r.viewingPicture && r.currentMark != null) {
            Canvas(Modifier.align(Alignment.TopEnd).padding(end = 19.dp).size(14.dp, 26.dp)) {
                val path =
                    Path().apply {
                        moveTo(0f, 0f)
                        lineTo(size.width, 0f)
                        lineTo(size.width, size.height)
                        lineTo(size.width * .5f, size.height * .76f)
                        lineTo(0f, size.height)
                        close()
                    }
                drawPath(path, Color(0xffbc6041))
            }
        }
        if (r.visible && !r.inspecting) Box(Modifier.matchParentSize().clipToBounds()) {
            Controls(r, back, if (action == ReaderReturn.CONTROLS) preview else null)
        }
        if(r.browsingResults && !r.visible && r.selection==null && r.page==null && r.error.isBlank() && !r.viewingPicture)
            SearchNavigator(r,Modifier.align(Alignment.BottomCenter)
                .localReturn(if (action == ReaderReturn.RESULTS) preview else null))
        if (r.selection != null && !r.visible)
            SelectionTools(r, Modifier.align(Alignment.BottomCenter)
                .localReturn(if (action == ReaderReturn.SELECTION) preview else null))
        if (r.notice.isNotBlank() && r.page == null && r.selection == null) {
            Text(
                r.notice,
                Modifier.align(Alignment.BottomCenter)
                    .padding(horizontal = 18.dp, vertical = if (r.visible) 200.dp else 52.dp)
                    .background(Navy.copy(alpha = .95f), RoundedCornerShape(17.dp))
                    .padding(horizontal = 17.dp, vertical = 11.dp),
                Color.White,
                fontSize = 14.sp,
                lineHeight = 21.sp,
                textAlign = TextAlign.Center,
            )
        }
        if(r.inspecting) {
            Box(Modifier.fillMaxSize().semantics {contentDescription="返回试调"}.clickable {r.inspecting=false},
                contentAlignment=Alignment.TopCenter) {
                var hint by remember {mutableStateOf(true)}
                LaunchedEffect(Unit){delay(1800);hint=false}
                if(hint)Text("轻点返回试调",Modifier.padding(top=8.dp)
                    .background(Navy.copy(alpha=.88f),CircleShape).padding(horizontal=13.dp,vertical=7.dp),
                    color=Color.White,fontSize=14.sp)
            }
        }
    }
}

@Composable
internal fun RunningHead(r: ReadingSession, bottom: Boolean, end:@Composable RowScope.()->Unit={}) {
    val s=r.style
    val p=r.position
    var now by remember {mutableStateOf("")}
    if(bottom && s.showTime)LaunchedEffect(Unit) {
        val format=DateTimeFormatter.ofPattern("HH:mm")
        while(isActive) {
            val clock=LocalTime.now()
            now=clock.format(format)
            delay((60-clock.second)*1000L)
        }
    }
    PageFolio(s,bottom,r.foreground,s.headingText(r.book.title,p.title),
        if(r.book.fixed)p.counter else "本节  "+p.counter,p.percent,now,r.auto) {
        if(!bottom) {
            if(r.pace.comments && !r.book.fixed) {
                val n=remember(r.notes,p.section){r.chapterComments().size}
                Text("段评 "+n,Modifier.clickable {r.auto=false;r.page=ReaderSheet.COMMENTS}.padding(horizontal=6.dp),
                    color=r.foreground,fontSize=s.folioSize.sp,maxLines=1)
            }
            if(r.fallback)Text("兼容文字",color=r.foreground.copy(alpha=.64f),fontSize=11.sp,maxLines=1)
        }
        end()
    }
}

@Composable
internal fun PageFolio(s:ReadingStyle,bottom:Boolean,ink:Color,title:String,counter:String,percent:Int,
    time:String,auto:Boolean=false,end:@Composable RowScope.()->Unit={}) {
    val color=ink.copy(alpha=.64f)
    Column(Modifier.fillMaxWidth().absolutePadding(left=s.side.coerceAtLeast(16).dp,right=s.rightInset.coerceAtLeast(16).dp)) {
        if(s.rules && bottom)HorizontalDivider(color=ink.copy(alpha=.18f))
        Row(Modifier.fillMaxWidth().heightIn(min=if(bottom)31.dp else 33.dp),
            verticalAlignment=Alignment.CenterVertically) {
            if(!bottom) {
                Text(title,Modifier.weight(1f),color,fontSize=s.folioSize.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            } else {
                if(s.showTime || auto)Text((if(auto)"自动  " else "")+if(s.showTime)time else "",
                    color=color,fontSize=(s.folioSize-1).sp,fontFamily=FontFamily.SansSerif,maxLines=1)
                if(s.showPage)Text(counter,Modifier.weight(1f),color,fontSize=s.folioSize.sp,
                    textAlign=TextAlign.Center,maxLines=1,overflow=TextOverflow.Ellipsis)
                else Spacer(Modifier.weight(1f))
                if(s.showProgress)Text("$percent%",color=color,fontSize=s.folioSize.sp,
                    fontFamily=FontFamily.SansSerif,maxLines=1)
            }
            end()
        }
        if(s.rules && !bottom)HorizontalDivider(color=ink.copy(alpha=.18f))
    }
}

@Composable
private fun FocusBar(r: ReadingSession) {
    var y by remember { mutableFloatStateOf(360f) }
    var height by remember { mutableIntStateOf(1500) }
    Box(Modifier.fillMaxSize().onSizeChanged { height = it.height }) {
        Box(
            Modifier.offset { IntOffset(0, y.roundToInt()) }
                .fillMaxWidth()
                .height((r.style.line * r.style.size / 100 + 8).dp)
                .background(Color(0x2883b799))
                .pointerInput(height) {
                    detectVerticalDragGestures { change, dy ->
                        change.consume()
                        y = (y + dy).coerceIn(0f, (height - size.height).coerceAtLeast(0).toFloat())
                    }
                }
        )
    }
}

// Keep these panels opaque. Text below a translucent control is hard to read, and moving
// only the controls lets the reader keep their place. Both follow a single reversible frame.
private fun Modifier.readerControlReturn(motion: ReturnMotion?, top: Boolean): Modifier {
    if (motion == null) return this
    return graphicsLayer {
        val f = motion.fraction
        translationY = (if (top) -size.height else size.height) * f
        translationX = motion.edge * 8.dp.toPx() * f * (1f - f)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoxScope.Controls(r: ReadingSession, back: () -> Unit, preview: ReturnMotion?) {
    val dark = r.background.luminance() < .4f
    val panel = if (dark) Color(0xff222934) else Color(0xfffcfbf7)
    val text = if (dark) Color(0xffeeeeeb) else Color(0xff2a3735)
    val faint = text.copy(alpha = .67f)
    val accent = if (dark) Foam else Iris
    val fixed = r.book.fixed
    Surface(
        Modifier.fillMaxWidth().align(Alignment.TopCenter).readerControlReturn(preview, top = true),
        color = panel,
        shadowElevation = 6.dp,
    ) {
        Row(
            Modifier.padding(horizontal = 5.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = back) { Glyph(Mark.BACK, text, 22.dp, "退出阅读") }
            Column(Modifier.weight(1f).clickable { r.page = ReaderSheet.INFO }) {
                Strong(r.book.title, 17, text)
                Small(r.position.title, faint, lines = 1)
            }
            if (r.cast.active) IconButton({r.offerCast()}) { Glyph(Mark.PC, accent, 22.dp, "正在投屏") }

            if (!r.book.comic)
                IconButton(onClick = { r.page = ReaderSheet.LOOKUP }) {
                    Glyph(Mark.SEARCH, text, 22.dp, "书内搜索")
                }
            val marked = r.currentMark != null
            IconButton(onClick = r::mark) {
                Glyph(
                    Mark.BOOKMARK,
                    if (marked) Copper else text,
                    23.dp,
                    if (marked) "移除书签" else "添加书签",
                )
            }
        }
    }
    var slide by remember { mutableStateOf<Float?>(null) }
    Surface(
        Modifier.fillMaxWidth().align(Alignment.BottomCenter).readerControlReturn(preview, top = false),
        color = panel,
        shadowElevation = 7.dp,
    ) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 13.dp)) {
            ReadingMusic(r,inControls=true)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if(r.browsingResults)TextButton({r.finishResults(true)}){Text("回到查找前",color=accent)}
                else if (r.history && !fixed)
                    TextButton(
                        onClick = {
                            r.previousLocation()
                            r.visible = false
                        }
                    ) {
                        Text("回到跳转前", color = accent)
                    }
                else TextButton(onClick = { r.visible = false }) { Text("收起", color = accent) }
                Row(
                    Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                        .toggleable(r.style.volume, role = Role.Switch) { enabled ->
                            r.set(r.style.copy(volume = enabled))
                            r.visible = false
                            r.message(if (enabled) VOLUME_PAGE_HINT else "音量键已恢复调音量")
                        }.padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("音量键翻页", color = text, fontSize = 14.sp)
                    Switch(r.style.volume, null)
                }
                Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Small(if (fixed) r.position.counter else "本节 " + r.position.counter, faint)
                    Spacer(Modifier.width(13.dp))
                    Text(
                        ((slide ?: r.position.percent.toFloat()).roundToInt()).toString() + "%",
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 14.sp,
                        color = text,
                    )
                }
            }
            val previous = r.adjacentChapter(false)
            val following = r.adjacentChapter(true)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Text(
                    if (fixed) "上页" else "上节",
                    Modifier.clickable(enabled = previous != null) { r.goChapter(previous) }.padding(5.dp),
                    if (previous != null) text else faint,
                    fontSize = 14.sp,
                )
                Slider(
                    value = (slide ?: r.position.percent.toFloat()).coerceIn(0f,r.lastPercent),
                    onValueChange = { slide = it },
                    valueRange = 0f..r.lastPercent,
                    modifier = Modifier.weight(1f),
                    onValueChangeFinished = {
                        slide?.let { r.seek(it.roundToInt()) }
                        slide = null
                    },
                    colors =
                        SliderDefaults.colors(
                            thumbColor = accent,
                            activeTrackColor = accent,
                            inactiveTrackColor = faint.copy(alpha = .15f),
                        ),
                )
                Text(
                    if (fixed) "下页" else "下节",
                    Modifier.clickable(enabled = following != null) { r.goChapter(following) }.padding(5.dp),
                    if (following != null) text else faint,
                    fontSize = 14.sp,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = faint.copy(alpha = .18f))
            Row {
                @Composable
                fun RowScope.action(icon:Mark,label:String,status:String="",click:()->Unit) {
                    Column(
                        Modifier.weight(1f)
                            .clip(RoundedCornerShape(13.dp))
                            .clickable(role=Role.Button,onClick=click)
                            .padding(vertical=6.dp),
                        horizontalAlignment=Alignment.CenterHorizontally,
                        verticalArrangement=Arrangement.spacedBy(4.dp),
                    ) {
                        Box(Modifier.height(22.dp),contentAlignment=Alignment.Center) {
                            if(status.isEmpty())Glyph(icon,text,22.dp)
                            else Small(status,accent,lines=1)
                        }
                        Small(label,text,lines=1)
                    }
                }
                action(Mark.SORT,"目录") { r.page=ReaderSheet.CONTENTS }
                if(r.book.online) {
                    val status=when {
                        r.editions.running -> "搜索中"
                        r.editions.choices.isNotEmpty() -> r.editions.choices.size.toString()+" 个版本"
                        else -> ""
                    }
                    action(Mark.REFRESH,"换源",status) { r.swap() }
                } else action(if(r.auto)Mark.PAUSE else Mark.PLAY,if(r.auto)"暂停翻页" else "自动翻页") {
                    r.auto=!r.auto
                    r.visible=false
                }
                action(Mark.SETTINGS,if(fixed)"画面" else "排版") { r.page=ReaderSheet.SETTINGS }
                action(Mark.GRID,"更多") { r.page=ReaderSheet.TOOLS }
            }
        }
    }
}

@Composable
private fun SelectionTools(r: ReadingSession, modifier: Modifier) {
    val selected = r.selection ?: return
    Row(
        modifier
            .padding(12.dp)
            .background(Navy, RoundedCornerShape(20.dp))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = {
                r.save(
                    r.notes.filterNot { !it.bookmark && it.point.cfi == selected.point.cfi } +
                        selected
                )
                r.message("已划线")
            }
        ) {
            Text("划线", color = Apricot)
        }
        TextButton(onClick = { r.draft = selected }) { Text("笔记", color = Foam) }
        if(r.book.kind in listOf("TXT","连载"))TextButton({
            r.endSelection()
            r.filterSeed=selected.text
        }){Text("替换", color=Foam)}
        TextButton(
            onClick = {
                r.query = selected.text.take(120)
                r.endSelection()
                r.page = ReaderSheet.LOOKUP
                r.search()
            }
        ) {
            Text("搜全书", color = Color.White)
        }
        TextButton(
            onClick = {
                val it =
                    Intent(Intent.ACTION_PROCESS_TEXT)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_PROCESS_TEXT, selected.text)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                runCatching {
                        check(it.resolveActivity(r.context.packageManager) != null)
                        r.context.startActivity(Intent.createChooser(it, "查词"))
                    }
                    .onFailure { r.message("请安装支持系统查词的词典") }
            }
        ) {
            Text("查词", color = Color.White)
        }
        IconButton(onClick = r::endSelection) { Glyph(Mark.CLOSE, Color.White, 18.dp, "结束选择") }
    }
}

@Composable
private fun SearchNavigator(r:ReadingSession,modifier:Modifier) {
    val count=r.results.size
    val index=r.resultIndex
    val panel=if(r.background.luminance() < .4f)Color(0xff222934) else Color(0xfffcfbf7)
    val ink=if(r.background.luminance() < .4f)Foam else Tide
    Surface(modifier.navigationBarsPadding().padding(horizontal=10.dp,vertical=12.dp)
        .widthIn(max=440.dp),color=panel,shadowElevation=5.dp,shape=RoundedCornerShape(26.dp)){
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically) {
            IconButton({r.stepResult(-1)},enabled=index>0) {
                Glyph(Mark.BACK,if(index>0)ink else Quiet,17.dp,"上一处")
            }
            TextButton({r.page=ReaderSheet.LOOKUP}){Text("${index+1} / $count",color=ink,maxLines=1)}
            IconButton({r.stepResult(1)},enabled=index<count-1) {
                Glyph(Mark.NEXT,if(index<count-1)ink else Quiet,17.dp,"下一处")
            }
            TextButton({r.finishResults(true)}){Text("回到原段",color=ink)}
            IconButton({r.finishResults()}){Glyph(Mark.CLOSE,ink,15.dp,"留在本处")}
        }
    }
}
