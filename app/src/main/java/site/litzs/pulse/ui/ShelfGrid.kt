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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import org.json.JSONObject

private data class SectionCard(val key:String,val title:String,val books:List<Volume>,val first:String)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ShelfCell(
    v:Volume,o:ShelfOptions,managing:Boolean,selected:Boolean,checking:Boolean,target:Boolean,
    open:()->Unit,hold:()->Unit,details:()->Unit,retry:(()->Unit)?,
) {
    val row=o.layout==1 || o.layout==3
    val compact=o.layout in 2..3
    val artwork=o.layout==4
    val decoration=if(row || target || selected) Modifier.clip(RoundedCornerShape(if(row)16.dp else 9.dp))
        .background(when {target->SoftOrange;selected->SoftSea;else->Panel}) else Modifier
    val titleAction=if(managing && o.titleDetails)
        Modifier.testTag("shelf-details-"+v.id).clickable(onClickLabel="书籍详情",onClick=details)
    else Modifier
    val base=Modifier.fillMaxWidth().testTag("shelf-volume-"+v.id).then(decoration)
        .combinedClickable(onClick=open,onLongClick=if(managing)null else hold)
        .semantics { if(managing) this.selected=selected }
    @Composable fun icon() {
        if(managing) Checkbox(selected,null,Modifier.padding(horizontal=6.dp))
        else IconButton(details,Modifier.size(32.dp)) {Glyph(Mark.MORE,Quiet,18.dp,"管理"+v.title)}
    }
    @Composable fun status() {
        if(v.failed && v.online && !v.archived && !checking && !managing && retry!=null) {
            Row(Modifier.clip(RoundedCornerShape(10.dp)).background(SoftOrange)
                .clickable(role=Role.Button,onClickLabel="重试查更"+v.title,onClick=retry)
                .heightIn(min=36.dp).padding(horizontal=6.dp,vertical=3.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                Glyph(Mark.REFRESH,Copper,14.dp)
                Strong("重试查更",13,Copper,lines=2)
            }
            return
        }
        val state=when {
            checking -> "正在查更"
            v.failed -> "查更失败"
            v.finished -> "读完"
            v.online -> "未读 "+v.unread+" 章"+if(v.newChapters>0)"  ·  新增 "+v.newChapters else ""
            else -> if(v.fixed)v.kind+" · "+v.pages.size+" 页" else v.kind
        }
        Small(state,if(checking)Tide else if(v.failed || v.newChapters>0) Copper else Quiet,lines=2)
    }
    @Composable fun lines() {
        if(o.author && v.author.isNotBlank())Small(v.author,lines=1)
        if(o.current)Small("读到  "+v.pages.getOrNull(v.page)?.title.orEmpty(),lines=1)
        if(o.newest && v.online)Small("最新  "+v.pages.lastOrNull()?.title.orEmpty(),Tide,lines=1)
        if(o.source && v.sourceName.isNotBlank())Small(v.sourceName,lines=1)
        status()
        if(o.percent && (v.opened>0 || v.progress>0)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Box(Modifier.weight(1f).height(3.dp).background(Line,CircleShape)) {
                    Box(Modifier.fillMaxWidth(v.progress.coerceIn(0,100)/100f).fillMaxHeight().background(Tide,CircleShape))
                }
                Small(""+v.progress+"%",Tide,lines=1)
            }
        }
    }
    if(row) {
        Row(base.padding(horizontal=10.dp,vertical=if(compact)7.dp else 12.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
            if (o.cover) CoverBook(v,if(compact)Modifier.size(43.dp,62.dp) else Modifier.size(67.dp,95.dp))
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(if(compact)1.dp else 4.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Strong(v.title,if(compact)16 else 18,modifier=Modifier.weight(1f).then(titleAction),lines=2)
                    if(v.pinned)Glyph(Mark.BOOKMARK,Tide,15.dp,"已置顶")
                    if(v.favorite)Glyph(Mark.HEART,Copper,15.dp)
                }
                lines()
                if(!compact && v.groups.isNotEmpty()) Small(v.groups.joinToString(" · "),Tide,lines=1)
            }
            icon()
        }
    } else Column(base.padding(horizontal=3.dp,vertical=4.dp)) {
        if(o.cover || artwork) Box {
            CoverBook(v,Modifier.fillMaxWidth().aspectRatio(.715f))
            if(selected || v.favorite || v.pinned || managing || artwork)
                Box(Modifier.align(Alignment.TopEnd).padding(4.dp).background(Panel,CircleShape)
                    .size(if(artwork)32.dp else 23.dp),contentAlignment=Alignment.Center) {
                    if(artwork && !managing) icon()
                    else if(managing) Checkbox(selected,null)
                    else if(v.pinned)Glyph(Mark.BOOKMARK,Tide,14.dp,"已置顶")
                else Glyph(Mark.HEART,Copper,14.dp)
                }
        }
        if(!artwork) {
            Spacer(Modifier.height(5.dp))
            Row(verticalAlignment=Alignment.CenterVertically) {
                Strong(v.title,if(compact)14 else 16,modifier=Modifier.weight(1f).then(titleAction),lines=2)
                if(!managing || !o.cover) icon()
            }
            lines()
        } else if(checking || v.failed || v.newChapters>0) {
            Spacer(Modifier.height(5.dp))
            status()
        }
    }
}

@Composable
private fun GroupCard(card:SectionCard,open:()->Unit) {
    val art=remember(card) {
        val cover=if(card.first.isEmpty())null else card.books.find {it.id==card.first}
        if(cover==null)card.books.take(3)
        else listOf(cover)+card.books.asSequence().filterNot {it.id==cover.id}.take(2).toList()
    }
    val unread=remember(card.books) {card.books.count {ShelfLogic.matches(it,"未读")}}
    val fresh=remember(card.books) {card.books.count {it.newChapters>0}}
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(Panel)
        .clickable(onClick=open).padding(10.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth().height(104.dp).clip(RoundedCornerShape(10.dp))
            .background(if (card.key.startsWith(SERIES)) SoftPlum else SoftSea),contentAlignment=Alignment.Center) {
            if(art.isEmpty()) Glyph(Mark.FOLDER,Tide,33.dp)
            for(i in art.indices.reversed()) {
                val offset=if(i==0)0 else if(i==1)-19 else 19
                CoverBook(art[i],Modifier.offset(offset.dp,if(i==0)0.dp else 4.dp).rotate(offset*.47f).size(52.dp,76.dp))
            }
        }
        Strong(card.title,16,lines=2)
        Small(""+card.books.size+" 本  ·  "+unread+" 本未读",Tide)
        if(fresh>0)Small(""+fresh+" 本有更新",Copper)
    }
}

private fun Modifier.manageDrag(
    state:LazyGridState,keys:List<String>,sorting:Boolean,selected:()->List<String>,onSelect:(List<String>)->Unit,
    hover:(String?)->Unit,move:(Int,Int)->Unit,scope:CoroutineScope,
):Modifier=pointerInput(state,keys,sorting) {
    var start=-1
    var end=-1
    var position=Offset.Zero
    var initial=emptySet<String>()
    var scroll:Job?=null
    fun index(offset:Offset):Int {
        val cell=state.layoutInfo.visibleItemsInfo.firstOrNull {
            offset.x>=it.offset.x && offset.x<it.offset.x+it.size.width &&
                offset.y>=it.offset.y && offset.y<it.offset.y+it.size.height
        } ?: return -1
        return if(keys.getOrNull(cell.index)==cell.key)cell.index else -1
    }
    fun hit() {
        val at=index(position)
        if(start<0 || at<0 || at==end)return
        end=at
        if(sorting)hover(keys[at])
        else {
            val band=ShelfLogic.range(keys,start,end)
            onSelect((if(keys[start] in initial)initial-band else initial+band).toList())
        }
    }
    fun reset() {scroll?.cancel();scroll=null;start=-1;end=-1;hover(null)}
    try {
        detectDragGesturesAfterLongPress(
            onDragStart={ point ->
                position=point;start=index(point);initial=selected().toSet();hit()
                if(start>=0)scroll=scope.launch {
                    while(isActive) {
                        val edge=46.dp.toPx()
                        val delta=when {
                            position.y<edge -> -10.dp.toPx()
                            position.y>size.height-edge -> 10.dp.toPx()
                            else -> 0f
                        }
                        if(delta!=0f){state.scrollBy(delta);hit()}
                        delay(24)
                    }
                }
            },
            onDragEnd={if(sorting && start>=0 && end>=0 && end!=start)move(start,end);reset()},
            onDragCancel={reset()},
            onDrag={ change,_ -> if(start>=0){change.consume();position=change.position;hit()} },
        )
    } finally {reset()}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ColumnScope.ShelfGrid(
    books:List<Volume>,all:List<Volume>,groups:List<String>,category:String,settings:ShelfOptions,
    directories:Boolean,seriesRoot:Boolean,managing:Boolean,sorting:Boolean,selected:List<String>,refreshing:Boolean,
    select:(List<String>)->Unit,details:(Volume)->Unit,read:(Volume)->Unit,hold:(Volume)->Unit,
    categoryChange:(String)->Unit,show:(ShelfPanel)->Unit,refresh:()->Unit,
    preparing:Boolean=false,searching:Boolean=false,reviewing:Boolean=false,styles:Map<String,FolderStyle> = emptyMap(),
    query:String="",refinement:ShelfFilter=ShelfFilter(),retry:((Volume)->Unit)?=null,
) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val checking by ShelfLogic.updating.collectAsState()
    val cards=remember(all,groups,directories,seriesRoot,styles) {
        when {
            directories -> {
                val grouped=mutableMapOf<String,MutableList<Volume>>()
                for(v in all)for(name in v.groups)grouped.getOrPut(name){mutableListOf()}.add(v)
                listOf(SectionCard("全部","全部藏书",all,""))+
                    groups.map {SectionCard(FOLDER+it,it,grouped[it].orEmpty(),styles[it]?.cover.orEmpty())}+
                    listOf(SectionCard("未归档","未归档",all.filter {it.groups.isEmpty()},""))
            }
            seriesRoot -> all.filter {it.series.isNotBlank()}.groupBy {it.series}
                .map {SectionCard(SERIES+it.key,it.key,it.value.sortedBy {v->v.volume},"")}
            else -> emptyList()
        }
    }
    val keys=remember(books){books.map {it.id}}
    val set=remember(selected){selected.toSet()}
    val latestSelection by rememberUpdatedState(selected)
    val config=LocalConfiguration.current
    val wide=config.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val density=if(wide)settings.landscape else settings.portrait
    val extra=if(settings.layout==4)0 else ((config.fontScale-1f).coerceIn(0f,1f)*42).roundToInt()
    val cell=when {
        directories || seriesRoot -> GridCells.Adaptive(135.dp)
        settings.layout in setOf(1,3) -> GridCells.Fixed(1)
        density>0 -> GridCells.Fixed(density.coerceAtMost(max(1,(config.screenWidthDp-24)/(73+extra))))
        else -> GridCells.Adaptive(((if(settings.layout in setOf(2,4))78 else 98)+extra).dp)
    }
    var over by remember { mutableStateOf<String?>(null) }
    val holder=rememberSaveableStateHolder()
    Box(Modifier.weight(1f).fillMaxWidth()) {
        if(preparing && !directories && !seriesRoot) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal=16.dp))
        } else holder.SaveableStateProvider(when {
            reviewing -> "picked:$category"
            searching -> "search:$category"
            else -> category
        }) {
            // Changes to the search reset only this projection. The shelf keeps its own position.
            val search=if(searching && !reviewing)query to refinement else null
            val grid=key(search){rememberLazyGridState()}
            val moved by remember(grid) {derivedStateOf {grid.firstVisibleItemIndex>4}}
            val gesture=if(!managing || reviewing)Modifier else Modifier.manageDrag(grid,keys,sorting,{latestSelection},select,{over=it},
                {a,b->ShelfFolders.customize(c,ShelfLogic.key(category),
                    ShelfFolders.style(c,ShelfLogic.key(category)).copy(sort=8,reverse=false,ids=ShelfLogic.move(keys,a,b)))},scope)
            @Composable fun content() {
                LazyVerticalGrid(cell,Modifier.fillMaxSize().testTag("shelf-catalog").then(gesture),state=grid,
                    contentPadding=PaddingValues(start=15.dp,end=15.dp,top=4.dp,bottom=68.dp),
                    horizontalArrangement=Arrangement.spacedBy(if(settings.layout==2)7.dp else 12.dp),
                    verticalArrangement=Arrangement.spacedBy(if(settings.layout==3)5.dp else 12.dp)) {
                    if(directories || seriesRoot) {
                        items(cards,key={it.key}) { card->GroupCard(card){categoryChange(card.key)} }
                        if(cards.isEmpty())item(span={GridItemSpan(maxLineSpan)}) {Notice("管理模式选中多本书，再点「系列」设置系列名与顺序。")}
                    } else {
                        items(books,key={it.id},contentType={"volume"}) { v ->
                            ShelfCell(v,if(sorting)settings.copy(titleDetails=false) else settings,managing,v.id in set,v.id in checking,v.id==over,
                                {read(v)},{hold(v)},{details(v)},retry?.let {action->{action(v)}})
                        }
                        if(books.isEmpty())item(span={GridItemSpan(maxLineSpan)}) {
                            Column(Modifier.fillMaxWidth().padding(top=18.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                if(searching) {
                                    Small("当前书组内没有匹配项")
                                    TextButton({show(ShelfPanel.FILTER)}){Text("调整筛选")}
                                } else if(all.isEmpty() && category=="全部") EmptyLibrary {show(ShelfPanel.ADD)}
                                else if (category == "追更") {
                                    Strong("暂无新章", 16)
                                    TextButton({ categoryChange("全部") }) { Text("查看书架") }
                                }
                                else {
                                    Small(if(category=="更新失败")"没有查更失败的书" else "这里还没有符合条件的书")
                                    TextButton({show(if(category.startsWith(FOLDER))ShelfPanel.FOLDERS else ShelfPanel.ADD)}) {
                                        Text(if(category.startsWith(FOLDER))"从藏书中添加" else "添加书籍")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (managing || directories || seriesRoot) content()
            else PullToRefreshBox(isRefreshing=refreshing,onRefresh=refresh,modifier=Modifier.fillMaxSize()) {content()}
            if(moved || books.size>60) {
                Column(Modifier.align(Alignment.BottomEnd).padding(10.dp).background(Panel.copy(alpha=.95f),RoundedCornerShape(24.dp)),
                    horizontalAlignment=Alignment.CenterHorizontally) {
                    if(books.size>60 && !directories && !seriesRoot && !managing) {
                        val position by remember(grid) {derivedStateOf{grid.firstVisibleItemIndex}}
                        var slider by remember(grid) {mutableStateOf<Int?>(null)}
                        if(slider!=null) {
                            val at=requireNotNull(slider).coerceIn(books.indices)
                            Small(books[at].title,Print,Modifier.width(164.dp).padding(10.dp),lines=1)
                            Slider(at.toFloat(),{slider=it.roundToInt()},Modifier.width(184.dp).padding(horizontal=10.dp),
                                valueRange=0f..books.lastIndex.toFloat(),onValueChangeFinished={
                                    scope.launch {grid.scrollToItem(at)};slider=null
                                })
                        } else TextButton({slider=position}){Text(""+(position+1)+" / "+books.size)}
                    }
                    if(moved) IconButton({scope.launch {grid.scrollToItem(0)}}) {
                        Glyph(Mark.DOWN,Tide,20.dp,"回到顶部",Modifier.rotate(180f))
                    }
                }
            }
        }
    }
}
