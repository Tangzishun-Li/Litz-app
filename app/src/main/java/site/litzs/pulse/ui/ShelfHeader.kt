package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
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

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.json.JSONObject

@Composable
private fun RowScope.ShelfAction(label:String,icon:Mark,stacked:Boolean,primary:Boolean=false,open:()->Unit) {
    val modifier=Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
        .background(if(primary)Tide else Color.Transparent)
        .clickable(role=Role.Button,onClick=open).heightIn(min=if(stacked)56.dp else 48.dp)
    val ink=if(primary)Color.White else Print
    val tint=if(primary)Color.White else Tide
    if(stacked) {
        Column(modifier,horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
            Glyph(icon,tint,17.dp)
            Strong(label,14,ink)
        }
    } else {
        Row(modifier,verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(6.dp,Alignment.CenterHorizontally)) {
            Glyph(icon,tint,18.dp)
            Strong(label,16,ink)
        }
    }
}

@Composable
internal fun ShelfHeader(
    inventory:List<Volume>,shown:List<Volume>,category:String,tabs:List<String>,options:ShelfOptions,
    style:FolderStyle,managing:Boolean,sorting:Boolean,selected:List<String>,keywords:Boolean,query:String,unlocked:Boolean,
    select:(List<String>)->Unit,manage:()->Unit,sortMode:()->Unit,categoryChange:(String)->Unit,
    show:(ShelfPanel)->Unit,keyword:(Boolean)->Unit,search:(String)->Unit,update:(ShelfOptions)->Unit,
    unlock:()->Unit,recent:Volume?,read:(Volume)->Unit,
    folders:List<String> = emptyList(),refinement:ShelfFilter=ShelfFilter(),
    reviewing:Boolean=false,review:()->Unit={},
) {
    var menu by remember {mutableStateOf(false)}
    val web by site.litzs.pulse.reader.cast.WebLibrary.status.collectAsState()
    var range by remember {mutableStateOf(false)}
    var choose by rememberSaveable {mutableStateOf(false)}
    val viewport=LocalWindowInfo.current.containerSize
    val density=LocalDensity.current
    val width=with(density){ viewport.width.toDp() }
    val low=with(density){ viewport.height.toDp() < 480.dp }
    val large=density.fontScale>1.25f || width<350.dp
    val cloud=!large && width>=370.dp
    val showImportLabel=width>=360.dp || (width>=320.dp && density.fontScale<=1.5f)
    val keys=remember(shown){shown.map {it.id}}
    val visibleIds=remember(keys,managing){if(managing)keys.toHashSet() else emptySet()}
    val outside=remember(visibleIds,selected) {selected.count {it !in visibleIds}}
    val folder=category.startsWith(FOLDER) || category.startsWith(SERIES)
    @Composable fun searchBox() {
        OutlinedTextField(query,search,Modifier.fillMaxWidth().testTag("shelf-query"),
            singleLine=true,placeholder={Text("书名、作者、标签或系列",maxLines=1)},shape=RoundedCornerShape(18.dp),
            trailingIcon={if(query.isNotEmpty())IconButton({search("")}){Glyph(Mark.CLOSE,Quiet,17.dp,"清除书架关键词")}})
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp),
            verticalAlignment=Alignment.CenterVertically) {
            FilterChip(refinement.active,{show(ShelfPanel.FILTER)},label={
                Text(if(refinement.active)"筛选 · "+refinement.choices.size else "筛选")
            })
            Small((if(managing)"当前 " else "书架  ")+shown.size+" 本",Tide)
            if(!managing && category!="私密" && category!="已下架")
                FilterChip(false,{show(ShelfPanel.REMOTE)},label={Text("已选书源")})
            if(!managing)TextButton({show(ShelfPanel.SEARCH)}) {Text("正文查找")}
            if(refinement.active)Small(refinement.choices.joinToString(" · "),Tide,lines=1)
        }
    }
    Column(Modifier.fillMaxWidth().testTag("shelf-header").semantics { paneTitle = "书房" }
        .padding(horizontal=15.dp)) {
        if(managing) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                IconButton(manage){Glyph(Mark.CLOSE,desc="退出多选")}
                Column(Modifier.weight(1f)) {
                    Strong(if(sorting)"拖动排序" else "已选 "+selected.size,17)
                    if(!reviewing && outside>0)Small("含筛选外 "+outside+" 本",Copper,lines=1)
                }
                if(!sorting) {
                    if(!reviewing)IconButton({keyword(!keywords)}) {
                        Glyph(if(keywords)Mark.CLOSE else Mark.SEARCH,desc=if(keywords)"收起筛选" else "筛选选书")
                    }
                    FilterChip(reviewing,review,enabled=reviewing || selected.isNotEmpty(),
                        label={Text(if(reviewing)"返回选书" else "查看已选")})
                    TextButton({select(emptyList())},enabled=selected.isNotEmpty()){Text("清空")}
                }
            }
            if(keywords && !sorting && !reviewing) searchBox()
            else if(!low)Small(when {
                sorting -> "长按封面拖放，保存为本组手动顺序"
                reviewing -> "按勾选顺序排列，点封面可取消勾选"
                else -> "长按滑动连续选书，切换书组会清空选择"
            },Tide)
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                if(!sorting) {
                    if(!reviewing) {
                        TextButton({select(ShelfLogic.selectVisible(selected,keys))},enabled=keys.isNotEmpty()){Text("全选")}
                        TextButton({select(ShelfLogic.selectVisible(selected,keys,true))},enabled=keys.isNotEmpty()){Text("反选")}
                    }
                    TextButton({show(ShelfPanel.GROUP)},enabled=selected.isNotEmpty()){Text("分组")}
                    Button({show(ShelfPanel.BATCH)},enabled=selected.isNotEmpty()){Text("批量操作")}
                    if(!reviewing)TextButton({range=true},enabled=keys.isNotEmpty()){Text("区间")}
                    TextButton({show(ShelfPanel.SERIES)},enabled=selected.isNotEmpty()){Text("系列")}
                }
                if(!sorting && options.layout!=4) FilterChip(options.titleDetails,
                    {update(options.copy(titleDetails=!options.titleDetails))},{Text("书名进详情")})
                if(!reviewing)TextButton(sortMode,enabled=sorting || (keys.size>1 && query.isBlank() && !refinement.active)){
                    Text(if(sorting)"完成排序" else "拖动排序")
                }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp),verticalAlignment=Alignment.CenterVertically) {
                val summary=when {
                    category=="私密" -> "仅本机"
                    large -> "${inventory.size} 本"
                    else -> "${inventory.size} 本藏书"
                }
                Strong(summary,14,Quiet,Modifier.weight(1f))
                if(cloud)IconButton({show(ShelfPanel.SYNC)}){Glyph(Mark.CLOUD,Quiet,21.dp,"云端书库")}
                IconButton({keyword(!keywords)}) { Glyph(if(keywords)Mark.CLOSE else Mark.SEARCH,desc="搜索书架") }
                IconButton(manage) {Glyph(Mark.EDIT,desc="管理书架")}
                Row(Modifier.clip(RoundedCornerShape(14.dp)).clickable(role=Role.Button){show(ShelfPanel.ADD)}
                    .sizeIn(minWidth=48.dp,minHeight=48.dp).padding(horizontal=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
                    Glyph(Mark.ADD,Tide,18.dp,"添加书籍")
                    if(showImportLabel) {
                        Spacer(Modifier.width(3.dp))
                        Strong("导入",15,Tide)
                    }
                }
                Box {
                    IconButton({menu=true}){Glyph(Mark.MORE,desc="书架菜单")}
                    DropdownMenu(menu,{menu=false}) {
                        fun action(next:ShelfPanel){menu=false;show(next)}
                        DropdownMenuItem(text={Text("网页书架")},onClick={action(ShelfPanel.WEB_LIBRARY)},
                            leadingIcon={Glyph(Mark.PC, Tide, 21.dp)})
                        if(!cloud)DropdownMenuItem(text={Text("云端书库")},onClick={action(ShelfPanel.SYNC)})
                        DropdownMenuItem(text={Text("切换书组")},onClick={menu=false;choose=true})
                        DropdownMenuItem(text={Text("管理文件夹")},onClick={action(ShelfPanel.FOLDERS)})
                        DropdownMenuItem(text={Text("书架显示")},onClick={action(ShelfPanel.ORDER)})
                        DropdownMenuItem(text={Text("连载查更")},onClick={action(ShelfPanel.CHECK)})
                        DropdownMenuItem(text={Text("离线缓存")},onClick={action(ShelfPanel.CACHE)})
                        DropdownMenuItem(text={Text("书库备份")},onClick={action(ShelfPanel.BACKUP)})
                        DropdownMenuItem(text={Text("书架日志")},onClick={action(ShelfPanel.JOURNAL)})
                        DropdownMenuItem(text={Text("系列")},onClick={menu=false;categoryChange("系列")})
                        DropdownMenuItem(text={Text("已下架")},onClick={menu=false;categoryChange("已下架")})
                        DropdownMenuItem(text={Text("私密书架")},onClick={menu=false;unlock()})
                        if(unlocked)DropdownMenuItem(text={Text("立即锁定")},onClick={menu=false;PrivateShelf.lock()})
                    }
                }
            }
            if (web.running) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(SoftSea)
                    .clickable(role = Role.Button) { show(ShelfPanel.WEB_LIBRARY) }
                    .heightIn(min = 46.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(Mark.PC, Tide, 19.dp)
                    Spacer(Modifier.width(9.dp))
                    Text(if (web.paired) "网页书架已连接" else "等待浏览器连接",
                        Modifier.weight(1f), color = Tide)
                    Text("管理", color = Tide)
                }
            }
            if(keywords) {
                searchBox()
            } else {
                Row(Modifier.fillMaxWidth().padding(top=4.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    ShelfAction("找书",Mark.SEARCH,large,true){show(ShelfPanel.REMOTE)}
                    Row(Modifier.weight(3f).clip(RoundedCornerShape(16.dp)).background(Panel)) {
                        ShelfAction("书源",Mark.LIBRARY,large){show(ShelfPanel.SOURCES)}
                        ShelfAction("订阅",Mark.BOOKMARK,large){show(ShelfPanel.RULES)}
                        ShelfAction("足迹",Mark.CLOCK,large){show(ShelfPanel.HISTORY)}
                    }
                }
                if(recent!=null && !options.collapsed && category=="全部" && !low) {
                    Spacer(Modifier.height(9.dp))
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(Navy)
                        .clickable {read(recent)}.padding(start=12.dp,end=6.dp),verticalAlignment=Alignment.CenterVertically) {
                        Glyph(Mark.READ,Color(0xffe1c491),19.dp)
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f).padding(vertical=7.dp)) {
                            Strong(recent.title,16,Color.White)
                            Small(recent.pages.getOrNull(recent.page)?.title.orEmpty(),Color(0xffd3e2df),lines=1)
                        }
                        Small("续读  "+recent.progress+"%",Color(0xfff6d69b))
                        IconButton({update(options.copy(collapsed=true))},Modifier.size(37.dp)){Glyph(Mark.CLOSE,Color.White,14.dp,"收起续读")}
                    }
                }
            }
        }
        val order=if(style.sort>=0)style.sort else options.sort
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            if (folder || category in setOf("私密","已下架")) {
                IconButton({categoryChange(if(category.startsWith(SERIES))"系列" else if(options.folders)"文件夹" else "全部")},Modifier.size(36.dp)) {
                    Glyph(Mark.BACK,Tide,19.dp,"返回书架首页")
                }
            }
            Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .clickable(role=Role.Button) {choose=true}.heightIn(min=50.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Strong(category.removePrefix(FOLDER).removePrefix(SERIES),18,Print,Modifier.weight(1f,fill=false))
                Glyph(Mark.DOWN,Tide,16.dp,"切换书组")
                if(!large && !keywords && !managing) {
                    if(category=="全部" && folders.isNotEmpty())Small(folders.size.toString()+" 个书组",Quiet,lines=1)
                    else if(category !in listOf("全部","文件夹","系列","有声书"))Small(shown.size.toString()+" 本",Quiet,lines=1)
                }
            }
            if(!managing) {
                val sortingBy=shelfSorts.getOrElse(order){shelfSorts.first()}
                Row(Modifier.clip(RoundedCornerShape(12.dp)).clickable(role=Role.Button){show(ShelfPanel.ORDER)}
                    .heightIn(min=48.dp).padding(horizontal=9.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    Glyph(Mark.SORT,Quiet,18.dp,"书架显示 · "+sortingBy)
                    Strong(if(large)"排序" else sortingBy,14,Quiet)
                }
                IconButton({update(options.copy(layout=if(options.layout in setOf(1,3))0 else 1))}) {
                    val list=options.layout in setOf(1,3)
                    Glyph(if(list)Mark.GRID else Mark.LIBRARY,Quiet,20.dp,if(list)"切换封面墙" else "切换列表")
                }
            }
        }
    }
    if(choose) {
        val choices=remember(tabs,folders) {
            if("文件夹" in tabs)listOf("文件夹","全部")+folders.map {FOLDER+it}+tabs.filterNot {it=="全部" || it=="文件夹"}
            else tabs
        }
        ShelfChooser(inventory,choices,category,{choose=false},
            {choose=false;categoryChange(it)},{choose=false;show(ShelfPanel.FOLDERS)})
    }
    if(range) {
        var first by remember {mutableStateOf("1")}
        var last by remember {mutableStateOf(keys.size.toString())}
        val from=first.toIntOrNull() ?: 0
        val end=last.toIntOrNull() ?: 0
        AlertDialog(onDismissRequest={range=false},title={Text("选择区间")},text={
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(first,{first=it.filter(Char::isDigit).take(6)},Modifier.weight(1f),singleLine=true,label={Text("从第几本")})
                OutlinedTextField(last,{last=it.filter(Char::isDigit).take(6)},Modifier.weight(1f),singleLine=true,label={Text("到第几本")})
            }
        },confirmButton={TextButton({select((selected+ShelfLogic.range(keys,from-1,end-1)).distinct());range=false},
            enabled=from in 1..keys.size && end in 1..keys.size){Text("选中 "+(abs(end-from)+1)+" 本")}},
            dismissButton={TextButton({range=false}){Text("取消")}})
    }
}

@Composable
internal fun BatchActions(
    books:List<Volume>,category:String,close:()->Unit,show:(ShelfPanel)->Unit,
    check:()->Unit,authenticate:(()->Unit)->Unit,done:(String)->Unit,
) {
    val c=LocalContext.current
    val count=books.size
    var confirm by remember {mutableStateOf(false)}
    fun change(key:String,on:Boolean) {
        ShelfFolders.flags(c,books,key,on)
        done("已更新 "+count+" 本")
    }
    LibrarySheet("批量操作",close,"本次将影响 "+count+" 本书") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(category=="已下架") {
                Shortcut(Mark.BOOKMARK,"重新上架","恢复分组、进度和笔记"){change("archived",false)}
            } else {
                Shortcut(Mark.FOLDER,"管理分组","加入、移出或移动至其他分组"){show(ShelfPanel.GROUP)}
                Shortcut(Mark.LIBRARY,"整理系列","调整分册顺序，保留原组关系"){show(ShelfPanel.SERIES)}
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton({change("favorite",true)}){Text("收藏")}
                    TextButton({change("favorite",false)}){Text("取消收藏")}
                    TextButton({change("finished",true)}){Text("标为已读")}
                    TextButton({change("finished",false)}){Text("恢复在读")}
                }
                Shortcut(Mark.SEND,"批量导出","预览格式、章节、书签与保存位置"){show(ShelfPanel.EXPORT)}
                if(books.none {it.secret})Shortcut(Mark.BOOKMARK,"分享书单","仅书目，不含书籍、进度与笔记"){show(ShelfPanel.LISTS)}
                if(books.any {it.online}) {
                    if(books.any {it.online && !it.secret})Shortcut(Mark.FOLDER,"缓存与清理所选书","按范围加入队列，清理时保留目录和书签"){show(ShelfPanel.CACHE)}
                    Shortcut(Mark.REFRESH,"检查所选连载","只请求已选的网络书",click=check)
                    Shortcut(Mark.LIBRARY,"批量换源","按作者与章节匹配，选定后逐本切换"){show(ShelfPanel.EDITIONS)}
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({change("noWatch",true)}){Text("暂停自动查更")}
                        TextButton({change("noWatch",false)}){Text("恢复自动查更")}
                    }
                }
                if(category=="私密")
                    Shortcut(Mark.EYE,"移回普通书架","仍在私密分组中的书继续隐藏，需另行移出该组"){authenticate {change("private",false)}}
                else Shortcut(Mark.EYE,"转入私密书架","需系统锁屏验证。隐藏于首页、桌面卡、普通搜索及后续同步。"){authenticate {change("private",true)}}
                Shortcut(Mark.CLOSE,"临时下架","保留本机副本和笔记，在书架菜单的「已下架」恢复",Copper,SoftOrange){confirm=true}
            }
            TextButton({show(ShelfPanel.REMOVE)}) { Text("删除 "+count+" 本的本机副本与笔记",color=Copper) }
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("临时下架 "+count+" 本？")},
        text={Text("保留文件、分组和笔记，后续可恢复。不会更改其他设备上的原件。")},
        confirmButton={TextButton({change("archived",true)}){Text("下架")}},dismissButton={TextButton({confirm=false}){Text("取消")}})
}

/** One searchable index for built-ins and folders, independent of the number of groups. */
@Composable
private fun ShelfChooser(
    inventory:List<Volume>,tabs:List<String>,category:String,close:()->Unit,
    select:(String)->Unit,manage:()->Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val context=LocalContext.current
    val counts by produceState(emptyMap<String,Int>(),inventory,tabs) {
        value=withContext(Dispatchers.Default) {
            val groups=inventory.asSequence().flatMap {it.groups.asSequence()}.groupingBy {it}.eachCount()
            tabs.associateWith {key->when {
                key.startsWith(FOLDER)->groups[key.removePrefix(FOLDER)]?:0
                key=="有声书"->AudioBooks.ids(context).size
                key=="系列"->inventory.count {it.series.isNotBlank()}
                key=="文件夹"->inventory.size
                else->inventory.count {ShelfLogic.matches(it,key)}
            }}
        }
    }
    val custom=remember(tabs){tabs.count {it.startsWith(FOLDER)}}
    var kind by rememberSaveable {mutableIntStateOf(0)}
    val shown=remember(tabs,query,kind) {
        val needle=query.trim()
        tabs.filter {group->
            (custom==0 || kind==0 || (kind==1)==group.startsWith(FOLDER)) &&
                group.removePrefix(FOLDER).contains(needle,true)
        }
    }
    val state=rememberLazyListState()
    LaunchedEffect(query,kind) {state.scrollToItem(0)}
    LibrarySheet("切换书组",close,"各组独立保留浏览位置") {
        Row(verticalAlignment=Alignment.CenterVertically) {
            OutlinedTextField(query,{query=it.take(50)},Modifier.weight(1f).testTag("shelf-group-query"),singleLine=true,
                leadingIcon={Glyph(Mark.SEARCH,Quiet,18.dp)},placeholder={Text("筛选书组")},
                trailingIcon={if(query.isNotEmpty())IconButton({query=""}){Glyph(Mark.CLOSE,Quiet,16.dp,"清空书组关键词")}},
                shape=RoundedCornerShape(18.dp))
            TextButton(manage){Text("管理文件夹")}
        }
        if(custom>0)Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf("全部书组","自建 "+custom,"系统分类").forEachIndexed {i,label->
                FilterChip(kind==i,{kind=i},label={Text(label)})
            }
        }
        if(shown.isEmpty())Notice("没有符合条件的分组。隐藏的分组可以在管理文件夹里重新显示。")
        LazyColumn(Modifier.weight(1f),state=state,contentPadding=PaddingValues(vertical=9.dp),
            verticalArrangement=Arrangement.spacedBy(5.dp)) {
            items(shown,key={it}) {group->
                val on=group==category
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
                    .background(if(on)SoftSea else Color.Transparent).clickable {select(group)}
                    .padding(horizontal=14.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    Glyph(when {
                        on->Mark.DONE
                        group.startsWith(FOLDER) || group=="文件夹"->Mark.FOLDER
                        group=="系列"->Mark.LIBRARY
                        group=="有声书"->Mark.MUSIC
                        else->Mark.READ
                    },if(on)Tide else Quiet,18.dp)
                    Strong(group.removePrefix(FOLDER),16,if(on)Tide else Print,Modifier.weight(1f),lines=2)
                    counts[group]?.let {Small("$it 本",if(on)Tide else Quiet)}
                }
            }
        }
    }
}
