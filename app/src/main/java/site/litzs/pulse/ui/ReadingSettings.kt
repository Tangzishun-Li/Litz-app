package site.litzs.pulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.io.File
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

@Composable
internal fun BookSwitch(
    label: String,
    on: Boolean,
    explain: String = "",
    showFullText: Boolean = false,
    changed: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(15.dp))
            .toggleable(value=on,role=Role.Switch,onValueChange=changed)
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            val textWidth = if (showFullText) Modifier.fillMaxWidth() else Modifier
            Strong(label, 16, modifier = textWidth, lines = if (showFullText) Int.MAX_VALUE else 1)
            if (explain.isNotBlank()) {
                Small(explain, modifier = textWidth, lines = if (showFullText) Int.MAX_VALUE else 3)
            }
        }
        Switch(on, null)
    }
}

@Composable
internal fun StepSetting(
    label: String,
    value: Int,
    range: IntRange,
    unit: String = "",
    step: Int = 1,
    format: ((Int)->String)? = null,
    change: (Int) -> Unit,
) {
    var sliding by remember(value) { mutableFloatStateOf(value.toFloat()) }
    val num = sliding.roundToInt().coerceIn(range)
    val display=format?.invoke(num) ?: (num.toString()+unit)
    Row(Modifier.fillMaxWidth().heightIn(min=52.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(min = 76.dp,max=108.dp)) {
            Strong(label, 15)
            Small(display,Tide,lines=1)
        }
        TextButton(
            onClick = { change((value - step).coerceIn(range)) },
            enabled=value>range.first,
            modifier = Modifier.size(44.dp).semantics {contentDescription="减小"+label},
            contentPadding = PaddingValues(0.dp),
        ) {
            Text("−", fontSize = 22.sp)
        }
        Slider(
            value = sliding,
            onValueChange = { sliding = it },
            onValueChangeFinished = { change(sliding.roundToInt().coerceIn(range)) },
            modifier = Modifier.weight(1f).semantics {contentDescription=label;stateDescription=display},
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
        TextButton(
            onClick = { change((value + step).coerceIn(range)) },
            enabled=value<range.last,
            modifier = Modifier.size(44.dp).semantics {contentDescription="增大"+label},
            contentPadding = PaddingValues(0.dp),
        ) {
            Text("+", fontSize = 21.sp)
        }
    }
}

@Composable
private fun Palette(r: ReadingSession) {
    val s = r.style
    var choose by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        stocks.forEachIndexed { i, p ->
            val selected = s.stock == p
            Column(
                Modifier.width(63.dp).clip(RoundedCornerShape(15.dp)).clickable {
                    r.set(s.copy(paper = i, paperColor = "", inkColor = ""))
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(61.dp, 57.dp)
                        .background(p.background, RoundedCornerShape(15.dp))
                        .border(
                            if (selected) 2.dp else 1.dp,
                            if (selected) Tide else Line,
                            RoundedCornerShape(15.dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("文", color = p.foreground, fontFamily = WenKai, fontSize = 24.sp)
                }
                Small(p.title, if (selected) Tide else Quiet)
            }
        }
    }
    Section("纸张与文字", "自定义颜色") { choose = true }
    if (choose) {
        var paper by remember { mutableStateOf(s.stock.color) }
        var ink by remember { mutableStateOf(s.stock.ink) }
        val valid = paper.matches(Regex("#[0-9a-fA-F]{6}")) && ink.matches(Regex("#[0-9a-fA-F]{6}"))
        AlertDialog(
            onDismissRequest = { choose = false },
            title = { Text("自定义配色") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        paper,
                        { paper = it.take(7) },
                        singleLine = true,
                        label = { Text("纸张 · #RRGGBB") },
                    )
                    OutlinedTextField(
                        ink,
                        { ink = it.take(7) },
                        singleLine = true,
                        label = { Text("文字 · #RRGGBB") },
                    )
                    if (valid) {
                        val demo = PaperStock("", paper, ink)
                        Text(
                            "山色空蒙雨亦奇。",
                            Modifier.fillMaxWidth().background(demo.background).padding(14.dp),
                            color = demo.foreground,
                            fontSize = 20.sp,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        r.set(s.copy(paperColor = paper, inkColor = ink))
                        choose = false
                    },
                    enabled = valid && paper != ink,
                ) {
                    Text("应用")
                }
            },
        )
    }
}

@Composable
private fun DisplaySettings(r: ReadingSession) {
    val s = r.style
    StepSetting("亮度", s.brightness, -1..100, "%", 5,
        format={if(it<0)"跟随系统" else "$it%"}) { r.set(s.copy(brightness = it)) }
    if (s.brightness >= 0)
        TextButton(onClick = { r.set(s.copy(brightness = -1)) }) { Text("恢复系统亮度") }
    BookSwitch("保持亮屏", s.awake, "只在阅读页生效") { r.set(s.copy(awake = it)) }
    BookSwitch("隐藏状态栏和导航栏", s.hideBars) { r.set(s.copy(hideBars = it)) }
    BookSwitch("锁定竖屏", s.portrait) { r.set(s.copy(portrait = it)) }
    if (!r.book.fixed) BookSwitch("阅读尺", s.ruler, "在正文上拖动色带定位当前行") { r.set(s.copy(ruler = it)) }
}

@Composable
private fun TapGrid(r:ReadingSession){
    var selected by rememberSaveable {mutableIntStateOf(-1)}
    val grid=gridValues(r.style.tapZones)
    Small("屏幕左右两侧为系统返回保留，内侧区域响应翻页。",Tide,lines=3)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Strong("轻点格子更换操作", 18, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            selected = -1
            r.set(r.style.copy(tapZones = DEFAULT_GRID))
        }) { ResetLabel() }
    }
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)){
        for(row in 0..2)Row(horizontalArrangement=Arrangement.spacedBy(5.dp)){
            for(x in 0..2){
                val i=row*3+x
                Box(Modifier.weight(1f).height(52.dp).clip(RoundedCornerShape(12.dp))
                    .background(if(grid[i]==0)SoftSea else Paper).clickable{selected=i},contentAlignment=Alignment.Center){
                    Strong(tapNames.getValue(grid[i]),14,if(grid[i]==0)Tide else Print)
                }
            }
        }
    }
    if(selected in grid.indices){
        val locked=grid[selected]==0 && grid.count{it==0}==1
        AlertDialog(onDismissRequest={selected=-1},title={Text("设置点按操作")},text={
            Column(Modifier.verticalScroll(rememberScrollState())){
                if(locked)Small("至少保留一个菜单入口。先把其他格子设为菜单，就能修改这里。",lines=3)
                tapNames.forEach{(id,label)->
                    Row(Modifier.fillMaxWidth().clickable(enabled=!locked||id==0) {
                        val next=grid.toMutableList()
                        next[selected]=id
                        r.set(r.style.copy(tapZones=next.joinToString(",")))
                        selected=-1
                    },verticalAlignment=Alignment.CenterVertically){
                        RadioButton(id==grid[selected],null,enabled=!locked||id==0,modifier=Modifier.padding(12.dp))
                        Text(label,color=if(!locked||id==0)Print else Quiet)
                    }
                }
            }
        },confirmButton={TextButton({selected=-1}){Text("取消")}})
    }
}

internal const val VOLUME_PAGE_HINT = "音量减下一屏，音量加上一屏"

@Composable
private fun PageKeySwitches(s: ReadingStyle, rightToLeft: Boolean, change: (ReadingStyle) -> Unit) {
    BookSwitch("音量键翻页", s.volume, VOLUME_PAGE_HINT, showFullText = true) {
        change(s.copy(volume = it))
    }
    val arrows = if (rightToLeft) "左、下" else "右、下"
    val back = if (rightToLeft) "右、上" else "左、上"
    BookSwitch(
        "方向键与翻页器",
        s.pageKeys,
        "下一屏  $arrows 或 Page Down\n上一屏  $back 或 Page Up",
        showFullText = true,
    ) {
        change(s.copy(pageKeys = it))
    }
}

@Composable
internal fun ReaderSettingsSheet(close: () -> Unit) {
    val context = LocalContext.current
    var style by remember(context) { mutableStateOf(ReadingStyle.load(context)) }
    val windowWidth = LocalWindowInfo.current.containerSize.width
    val initiallyFull = with(LocalDensity.current) {
        windowWidth in 1 until 320.dp.roundToPx() || fontScale >= 1.5f
    }
    LibrarySheet("阅读器设置", close, initiallyFull = initiallyFull) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Section("按键翻页")
            Small(
                "适用于共用排版的文字书。启用「本书单独设置」后，请在正文的「排版 → 翻页」调整。",
                lines = Int.MAX_VALUE,
            )
            PageKeySwitches(style, style.vertical) {
                it.saveKeys(context)
                style = it
            }
            Small("仅在阅读正文时翻页。打开菜单后，音量键照常调音量。", lines = Int.MAX_VALUE)
        }
    }
}

@Composable
private fun PageSettings(r: ReadingSession) {
    val s = r.style
    Section("按键翻页")
    PageKeySwitches(s, if (r.book.fixed) s.reverse && !s.strip else s.vertical && !s.original, r::set)
    Small("空格下一屏，Shift + 空格上一屏。\n长按只翻一屏。打开菜单或输入时暂停。", lines = 4)
    if(!r.individual && !r.previewing)BookSwitch("只改本书翻页效果",r.turnsOnly,
        "独立保存分页或滚动、双页与动画。字体和纸张继续跟随同类书。"){r.separateTurns(it)}
    if (r.book.fixed) {
        Section("阅读方向")
        ChoiceRow(listOf("从左到右", "从右到左", "纵向长条"), if (s.strip) 2 else if (s.reverse) 1 else 0) {
            r.set(s.copy(strip = it == 2, reverse = it == 1))
        }
        if (!s.strip) BookSwitch("并排双页", s.pair, "适合横屏和平板") { r.set(s.copy(pair = it)) }
    } else {
        Section("翻页方式")
        ChoiceRow(listOf("横向分页", "纵向滚动"), if (s.scrolling) 1 else 0) {
            r.set(s.copy(scrolling = it == 1))
        }
        BookSwitch("纵向排字", s.vertical && !s.original, "从右至左，适合古籍和繁体文本") {
            r.set(s.copy(vertical = it, original = false))
        }
    }
    Section("点按区域")
    ChoiceRow(listOf("左右", "上下", "仅菜单", "九宫格"), s.tap) { r.set(s.copy(tap = it)) }
    if(s.tap==3) TapGrid(r)
    if(!r.book.fixed && !s.scrolling) BookSwitch("下拉书签",s.pullMark,"向下拉动正文，松手添加或移除书签"){r.set(s.copy(pullMark=it))}
    if(r.book.kind in setOf("TXT","连载")){
        BookSwitch("原生分页",s.nativePages,if(s.nativePages&&!r.native)"滚动、竖排、简繁转换和净化规则使用兼容排版" else "使用「阅读」的中文断行与分页引擎"){r.set(s.copy(nativePages=it))}
        if(r.native){
            ChoiceRow(listOf("单栏","宽屏双栏"),s.columns-1){r.set(s.copy(columns=it+1))}
        }
    }
    BookSwitch("翻页动画", s.animate) { r.set(s.copy(animate = it)) }
    if (s.animate && !s.strip) {
        ChoiceRow(listOf("轻快", "平滑", "舒缓"), when { s.turnMs <= 100 -> 0; s.turnMs <= 200 -> 1; else -> 2 }) {
            r.set(s.copy(turnMs = listOf(70, 110, 220)[it]))
        }
    }
    Section("自动翻页")
    StepSetting("自动间隔", s.rate, 5..180, " 秒", 5) { r.set(s.copy(rate = it)) }
    if(!r.previewing)Button(
        onClick = {
            r.auto = !r.auto
            r.visible = false
            r.page = null
        }
    ) {
        Text(if (r.auto) "停止自动翻页" else "开始自动翻页")
    }
}

@Composable
internal fun ReadingSettings(r:ReadingSession,settingsTab:MutableIntState,settingsScroll:ScrollState) {
    val s = r.style
    val c = r.context
    var index by settingsTab
    var warning by remember { mutableStateOf("") }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                r.scope.launch {
                    try {
                        BookFiles.font(c, uri)
                        r.set(r.style.copy(family = 5, original = false))
                        r.reload(r.fallback)
                        warning = "已应用自选字体"
                    } catch (e: Exception) {
                        warning = e.message?.take(90) ?: "字体导入失败"
                    }
                }
        }
    val fixed = r.book.fixed
    val groups=if(fixed)listOf("图片","页面","翻页","屏幕","方案") else listOf("字体","间距","页面","纸张","翻页","屏幕","方案")
    PreviewToolbar(r)
    ReadingTabs(groups,index) {index=it}
    key(index) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(settingsScroll)
                .padding(top = 7.dp, bottom = 25.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            val tab = groups[index]
            if(!fixed && index<4)PageSample(s,tab,r.context,warning)
            when (tab) {
                "图片" -> {
                    if (!s.strip) {
                        Section("适配方式")
                        ChoiceRow(listOf("完整页面", "适合宽度", "适合高度"), s.fit) { r.set(s.copy(fit = it)) }
                    }
                    StepSetting("裁边", s.crop, 0..20, "%") { r.set(s.copy(crop = it)) }
                    BookSwitch("反色", s.invert, "适合夜间查看白底 PDF") { r.set(s.copy(invert = it)) }
                    BookSwitch("灰度", s.mono) { r.set(s.copy(mono = it)) }
                    Notice("双击放大或还原，双指缩放后拖动查看细节。长按可为当前页写笔记。")
                }
                "字体" -> {
                    if (r.book.kind !in listOf("TXT", "连载"))
                        BookSwitch("沿用书内排版", s.original, "开启时优先采用原书的字体、字号和间距") {
                            r.set(s.copy(original = it))
                        }
                    StepSetting("字号", s.size, 12..44) { r.set(s.copy(size = it, original = false)) }
                    Section("正文字体", if(r.previewing)"" else "导入 TTF / OTF") { if(!r.previewing)pick.launch(arrayOf("*/*")) }
                    val self = File(c.filesDir, "reader-font").isFile
                    fonts.chunked(2).forEachIndexed { j, pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEachIndexed { k, t ->
                                val i = j * 2 + k
                                val current = i == s.family && !s.original
                                Row(
                                    Modifier.weight(1f)
                                        .heightIn(min = 47.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (current) SoftSea else Paper)
                                        .clickable {
                                            if (i == 5 && !self && r.previewing) warning="结束试调后可导入字体"
                                            else if (i == 5 && !self) pick.launch(arrayOf("*/*"))
                                            else r.set(s.copy(family = i, original = false))
                                        }
                                        .padding(horizontal = 9.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        t,
                                        Modifier.weight(1f),
                                        fontFamily =
                                            when (i) {
                                                0,
                                                1 -> WenKai
                                                3 -> FontFamily.Serif
                                                else -> FontFamily.SansSerif
                                            },
                                        fontWeight =
                                            if (i == 1) FontWeight.Medium else FontWeight.Normal,
                                        fontSize = 15.sp,
                                        color = if (current) Tide else Print,
                                    )
                                    if (current) Glyph(Mark.DONE, Tide, 16.dp)
                                }
                            }
                        }
                    }
                    if (warning != "") Small(warning)
                    BookSwitch("加粗正文", s.bold) { r.set(s.copy(bold = it, original = false)) }
                    Section("简繁转换")
                    ChoiceRow(listOf("保留原文", "转简体", "转繁体"), s.convert) {
                        r.set(s.copy(convert = it))
                    }
                }
                "间距" -> {
                    StepSetting("行高", s.line, 110..260, "%", 5) {
                        r.set(s.copy(line = it, original = false))
                    }
                    StepSetting("段后距", s.gap, 0..200, "%", 5) {
                        r.set(s.copy(gap = it, original = false))
                    }
                    StepSetting("字距", s.spacing, -4..14,format={"${it*4}%"}) {
                        r.set(s.copy(spacing = it, original = false))
                    }
                    StepSetting("首行缩进", s.indent, 0..4, " 字") {
                        r.set(s.copy(indent = it, original = false))
                    }
                    BookSwitch("两端对齐", s.align) { r.set(s.copy(align = it, original = false)) }
                    Section("章标题","试调默认间距") {
                        val base=ReadingStyle()
                        r.preview(s.copy(line=base.line,gap=base.gap,spacing=base.spacing,indent=base.indent,
                            align=base.align,titleScale=base.titleScale,titleGap=base.titleGap,original=false))
                    }
                    StepSetting("标题大小",s.titleScale,100..170,"%",2){r.set(s.copy(titleScale=it,original=false))}
                    StepSetting("标题后距",s.titleGap,0..220,"%",5){r.set(s.copy(titleGap=it,original=false))}
                }
                "页面" -> PageInsets(r)
                "翻页" -> PageSettings(r)
                "纸张" -> Palette(r)
                "屏幕" -> DisplaySettings(r)
                "方案" -> TypeDesk(r)
            }
            HorizontalDivider(color = Line)
            TextButton(onClick = { r.preview(ReadingStyle());index=groups.lastIndex }) {
                Text("预览默认设置")
            }
        }
    }
}

@Composable
internal fun ReadingToolGroup(title:String,content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Strong(title,14,Quiet,Modifier.padding(start=4.dp,top=4.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Paper),content=content)
    }
}

@Composable
internal fun ReadingToolRow(icon:Mark,label:String,detail:String="",checked:Boolean?=null,click:()->Unit) {
    val action=if(checked==null)Modifier.clickable(role=Role.Button,onClick=click)
        else Modifier.toggleable(value=checked,role=Role.Switch){click()}
    Row(Modifier.fillMaxWidth().then(action).heightIn(min=52.dp).padding(horizontal=15.dp,vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Glyph(icon,Tide,20.dp)
        Column(Modifier.weight(1f)) {
            Strong(label,16,lines=2)
            if(detail.isNotBlank())Small(detail,lines=2)
        }
        if(checked==null)Glyph(Mark.BACK,Quiet,16.dp,modifier=Modifier.rotate(180f))
        else Switch(checked,null)
    }
}

@Composable
internal fun ReadingTools(r: ReadingSession) {
    var page by remember { mutableStateOf("") }
    var text by remember { mutableStateOf(r.style.clean) }
    var guide by remember {mutableStateOf(false)}
    var quick by rememberSaveable {mutableStateOf(false)}
    if(guide)AlertDialog(onDismissRequest={guide=false},title={Text("阅读帮助")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(11.dp)){
            Strong("翻页与返回",17)
            Text("轻点中央呼出工具栏，可直接开关音量键翻页。$VOLUME_PAGE_HINT。屏幕两侧边缘留给系统返回。")
            Text("在翻页设置中可开关方向键与翻页器。Page Down 或空格下一屏，Page Up 或 Shift + 空格上一屏。打开菜单、选文或输入时暂停按键翻页。")
            if(r.book.fixed) Text("双指或双击缩放。漫画可切长条模式，PDF 可直接按页码定位。")
            else {
                Strong("摘记与查找",17)
                Text("长按选中文字可以做笔记。点已标记的段落可以编辑。查找后用上下箭头逐条定位，再点回到查找前。")
                if(r.supportsPace)Text("模拟阅读可以按天开放章节。关闭后立即恢复完整目录。")
            }
            if(r.book.online) {
                Strong("连载与离线",17)
                Text("在目录里看缓存与替代章。遇到加载错误，先重试或只换这一章。从书架菜单打开缓存管理可批量下载。")
            }
        }
    },confirmButton={TextButton({guide=false}){Text("知道了")}})
    var compare by remember {mutableStateOf<Volume?>(null)}
    compare?.let {active->BookProgressDesk(active,onPulled=r::acceptProgress){compare=null}}
    var chapterEdit by remember {mutableStateOf(false)}
    if(chapterEdit)LocalChapterEditor(r){chapterEdit=false}
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(bottom = 26.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        val unit = if (r.book.fixed) "页" else "节"
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                page,
                { page = it.filter(Char::isDigit).take(5) },
                Modifier.weight(1f),
                label = { Text("跳至第几" + unit + " · 可读 " + r.available + unit) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                shape = RoundedCornerShape(15.dp),
            )
            Button(
                onClick = { r.jump(Pointer(page.toInt() - 1)) },
                enabled = (page.toIntOrNull() ?: 0) in 1..r.available,
            ) {
                Text("前往")
            }
        }
        if(r.book.online) {
            Strong("书源与目录",14,Quiet,Modifier.padding(start=4.dp,top=4.dp))
            SerialTools(r,false)
        }
        ReadingToolGroup("阅读辅助") {
            ReadingToolRow(if(r.auto)Mark.PAUSE else Mark.PLAY,if(r.auto)"暂停自动翻页" else "自动翻页",
                "每 "+r.style.rate+" 秒翻一屏，点按暂停") {
                r.auto=!r.auto
                r.page=null
                r.visible=false
            }
            ReadingToolRow(Mark.NOTE,"书签与笔记","查看、查找或导出摘记") {
                r.page=ReaderSheet.NOTES
            }
            if(!r.book.fixed)ReadingToolRow(Mark.EYE,"阅读尺","拖动横条逐行定位",r.style.ruler) {
                r.set(r.style.copy(ruler=!r.style.ruler))
            }
            if(r.supportsPace)ReadingToolRow(Mark.CLOCK,"模拟阅读",if(r.paced)r.paceLabel else "按天开放章节") {
                r.page=ReaderSheet.PACE
            }
            if(!r.book.fixed) {
                ReadingToolRow(Mark.NOTE,"显示本章段评","在页眉查看自己的文字笔记",r.pace.comments) {
                    r.setSchedule(r.pace.copy(comments=!r.pace.comments))
                }
                if(r.pace.comments)ReadingToolRow(Mark.READ,"查看本章段评 · "+r.chapterComments().size) {
                    r.page=ReaderSheet.COMMENTS
                }
            }
            ReadingToolRow(Mark.READ,"阅读帮助","手势、按键和常见操作"){guide=true}
        }
        ReadingToolGroup("本书") {
            ReadingToolRow(Mark.PC, "网页投屏", if (r.cast.active) "已连接 · 管理或结束投屏" else "用电脑浏览器接着读") {
                r.offerCast()
            }
            if(ProgressReview.enabled(r.book))ReadingToolRow(Mark.CLOUD,"本书进度","对照手机和服务器的位置") {
                r.auto=false
                r.persist(false)
                compare=ReaderStore.progress(r.context,r.book)
            }
            ReadingToolRow(Mark.CHART,"阅读统计","最近七天与章节用时"){r.page=ReaderSheet.INFO}
            if(r.book.kind=="PDF" && android.os.Build.VERSION.SDK_INT>=35)PdfExtract(r)
            if(r.book.kind in listOf("TXT","连载")){
                ReadingToolRow(Mark.EDIT,"编辑本章内容","修订段落、排序或恢复原文"){chapterEdit=true}
                ReadingToolRow(Mark.SORT,"本书替换","预览和管理本书的替换规则"){r.filterSeed=""}
            }
            if(!r.book.fixed)ReadingToolRow(Mark.NOTE,if(quick)"收起快速替换" else "快速替换","应用于当前排版方案"){quick=!quick}
        }
        if (!r.book.fixed && quick) {
            Section("快速替换 · 当前排版方案")
            Small("每行一条，使用 原词=>新词。右侧留空可隐藏重复文案。仅影响本机文字书的显示和检索，保留原件。", lines = 4)
            OutlinedTextField(
                text,
                { text = it.take(8000) },
                Modifier.fillMaxWidth(),
                placeholder = { Text("错别字=>正确写法") },
                minLines = 3,
                maxLines = 7,
                shape = RoundedCornerShape(16.dp),
            )
            Button(
                onClick = {
                    r.set(r.style.copy(clean = text))
                    r.page = null
                    r.visible = false
                },
                enabled =
                    text
                        .lines()
                        .filter { it.isNotBlank() }
                        .let { it.size <= 100 && it.all { l -> l.indexOf("=>") > 0 } },
            ) {
                Text("应用替换")
            }
        }
    }
}

@Composable
private fun PdfExtract(r: ReadingSession) {
    var open by remember { mutableStateOf(false) }
    var selected by remember { mutableIntStateOf(r.position.section) }
    ReadingToolRow(Mark.NOTE, "提取本页文字", "长按选择片段，复制或存入摘记") {
        selected = r.position.section
        open = true
    }
    if (!open) return
    val raw by
        produceState<String?>(null, selected) {
            value = null
            value =
                try {
                    ReaderStore.content(r.context, r.book, selected)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ""
                }
        }
    var field by remember(raw, selected) { mutableStateOf(TextFieldValue(raw.orEmpty())) }
    val p = selected
    val content =
        field.text.substring(field.selection.min, field.selection.max).ifBlank { field.text }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("PDF 文字 · 第 " + (p + 1) + " 页") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.style.pair && !r.style.strip && r.position.section + 1 < r.count) {
                    ChoiceRow(listOf("前一页", "后一页"), selected - r.position.section) {
                        selected = r.position.section + it
                    }
                }
                when {
                    raw == null -> CircularProgressIndicator(Modifier.size(24.dp))
                    raw.isNullOrBlank() -> Small("本页未提取到文字。扫描图片或没有文字层的 PDF 仍可按页记笔记。", lines = 5)
                    else -> {
                        Small("可长按选择片段，未选择时摘录本页文字。")
                        OutlinedTextField(
                            field,
                            { field = it },
                            readOnly = true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 300.dp),
                            shape = RoundedCornerShape(14.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    open = false
                    r.draft =
                        Jot(
                            Pointer(
                                p,
                                title = r.book.pages[p].title,
                                percent = (p + 1) * 100 / r.count,
                            ),
                            content.trim(),
                        )
                },
                enabled = content.isNotBlank(),
            ) {
                Text(if (field.selection.collapsed) "摘录本页" else "摘录选区")
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
    )
}
