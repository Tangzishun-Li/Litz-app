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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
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
import site.litzs.pulse.ui.theme.WenKai

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject

internal data class ShelfOptions(
    val sort:Int=0,val reversed:Boolean=false,val layout:Int=0,val folders:Boolean=false,
    val hideEmpty:Boolean=true,val longSelect:Boolean=false,val collapsed:Boolean=false,
    val portrait:Int=0,val landscape:Int=0,val cover:Boolean=true,val author:Boolean=true,
    val current:Boolean=false,val newest:Boolean=false,val source:Boolean=false,val percent:Boolean=true,
    val titleDetails:Boolean=true,
) {
    fun save(p:android.content.SharedPreferences) {
        val value=JSONObject().put("reversed",reversed).put("layout",layout).put("folders",folders)
            .put("hideEmpty",hideEmpty).put("longSelect",longSelect).put("collapsed",collapsed)
            .put("portrait",portrait).put("landscape",landscape).put("cover",cover)
            .put("author",author).put("current",current).put("newest",newest).put("source",source)
            .put("percent",percent).put("titleDetails",titleDetails)
        p.edit().putInt("order",sort).putBoolean("rows",layout in setOf(1,3))
            .putString("shelf_display_v2",value.toString()).apply()
    }
    companion object {
        fun read(p:android.content.SharedPreferences):ShelfOptions {
            val j=runCatching { JSONObject(p.getString("shelf_display_v2","{}")!!) }.getOrDefault(JSONObject())
            return ShelfOptions(p.getInt("order",0).coerceIn(shelfSorts.indices),j.optBoolean("reversed"),
                j.optInt("layout",if(p.getBoolean("rows",false))1 else 0).coerceIn(0,4),j.optBoolean("folders"),
                j.optBoolean("hideEmpty",true),j.optBoolean("longSelect"),j.optBoolean("collapsed"),
                j.optInt("portrait").coerceIn(0,7),j.optInt("landscape").coerceIn(0,10),j.optBoolean("cover",true),
                j.optBoolean("author",true),j.optBoolean("current"),j.optBoolean("newest"),
                j.optBoolean("source"),j.optBoolean("percent",true),j.optBoolean("titleDetails",true))
        }
    }
}

@Composable
internal fun ShelfOptionsSheet(value:ShelfOptions,category:String,style:FolderStyle,close:()->Unit,save:(ShelfOptions,FolderStyle)->Unit) {
    var o by remember { mutableStateOf(value) }
    var local by remember {mutableStateOf(style)}
    var page by remember {mutableIntStateOf(0)}
    var groupOnly by remember {mutableStateOf(local.sort>=0)}
    LibrarySheet("书架显示",close,category) {
        ChoiceRow(listOf("排序","布局","书籍信息","操作"),page){page=it}
        key(page) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                when(page) {
                    0 -> {
                        BookSwitch("仅本组独立排序",groupOnly,"关闭后跟随全局排序。手动排位按分组单独保存。"){
                            groupOnly=it
                            local=local.copy(sort=if(it)o.sort else -1,reverse=o.reversed)
                        }
                        BookSwitch("反向排列",if(groupOnly)local.reverse else o.reversed){
                            if(groupOnly)local=local.copy(reverse=it) else o=o.copy(reversed=it)
                        }
                        shelfSorts.forEachIndexed { i,t ->
                            Row(Modifier.fillMaxWidth().clickable {
                                if(groupOnly)local=local.copy(sort=i) else o=o.copy(sort=i)
                            }.padding(vertical=11.dp),verticalAlignment=Alignment.CenterVertically) {
                                RadioButton(i==(if(groupOnly)local.sort else o.sort),null)
                                Strong(t,16,modifier=Modifier.padding(start=12.dp))
                            }
                        }
                    }
                    1 -> {
                        Section("排列样式")
                        ChoiceRow(listOf("封面墙","列表","紧凑网格","紧凑列表","纯封面"),o.layout){o=o.copy(layout=it)}
                        BookSwitch("文件夹首页",o.folders,"关闭时以顶部标签切换分组"){o=o.copy(folders=it)}
                        BookSwitch("隐藏空的系统分类",o.hideEmpty){o=o.copy(hideEmpty=it)}
                        BookSwitch("收起续读栏",o.collapsed){o=o.copy(collapsed=it)}
                        Section("网格列数")
                        Small("竖屏")
                        ChoiceRow(listOf("自动","1","2","3","4","5","6","7"),o.portrait){o=o.copy(portrait=it)}
                        Small("横屏")
                        ChoiceRow(listOf("自动")+(1..10).map {it.toString()},o.landscape){o=o.copy(landscape=it)}
                    }
                    2 -> {
                        BookSwitch("封面",o.cover,"纯封面模式始终显示封面"){o=o.copy(cover=it)}
                        BookSwitch("作者",o.author){o=o.copy(author=it)}
                        BookSwitch("当前章节",o.current){o=o.copy(current=it)}
                        BookSwitch("最新章节",o.newest){o=o.copy(newest=it)}
                        BookSwitch("书源",o.source){o=o.copy(source=it)}
                        BookSwitch("阅读进度",o.percent){o=o.copy(percent=it)}
                    }
                    else -> {
                        BookSwitch("长按进入多选",o.longSelect,"默认长按查看书籍详情。也可点顶栏的管理按钮。"){o=o.copy(longSelect=it)}
                        BookSwitch("多选时点书名查看详情",o.titleDetails,"勾选请点封面、复选框或列表空白处。"){o=o.copy(titleDetails=it)}
                        Notice("管理模式下长按一本书并滑动可连续选择。切到拖动排序后，长按拖放只影响当前组。")
                    }
                }
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(vertical=7.dp)) {
            TextButton({o=ShelfOptions();local=local.copy(sort=-1,reverse=false);groupOnly=false}){ResetLabel("恢复默认")}
            Spacer(Modifier.weight(1f))
            TextButton(close){Text("取消")}
            Button({save(o,local)}) {Text("应用")}
        }
    }
}

@Composable
internal fun MembershipDialog(
    groups:List<String>,targets:List<Volume>,close:()->Unit,addingBook:Boolean=false,
    confirm:(List<String>,Membership)->Unit,
) {
    var mode by remember {mutableStateOf(Membership.ADD)}
    var text by remember(mode) {mutableStateOf("")}
    var picked by remember(mode) {mutableStateOf(listOf<String>())}
    var clear by remember(mode) {mutableStateOf(false)}
    var replace by remember {mutableStateOf(false)}
    val join=remember(targets){targets.asSequence().flatMap {it.groups.asSequence()}.groupingBy {it}.eachCount()}
    val name=text.trim()
    val removing=mode==Membership.REMOVE
    val choices=remember(groups,join,name,removing) {
        groups.filter {(!removing || it in join) && it.contains(name,true)}
    }
    val typed=name.isNotBlank() && !removing && name !in picked
    val destinations=when {
        clear -> emptyList()
        picked.isEmpty() && typed -> listOf(name)
        else -> picked
    }
    val checked=remember(picked){picked.toSet()}
    fun toggle(label:String) {
        clear=false
        picked=if(label in checked)picked-label else picked+label
        text=""
    }
    val action=if(addingBook)"加入" else "确定"+mode.title
    LibrarySheet(if(addingBook)"加入分组" else "管理分组  ·  "+targets.size+" 本",close) {
        if(!addingBook)ChoiceRow(Membership.entries.map {it.title},mode.ordinal){mode=Membership.entries[it]}
        Small(when(mode) {
            Membership.ADD -> "可勾选多个分组，保留原有分组。"
            Membership.REMOVE -> "只移出勾选的分组，书和其他分组都会保留。"
            Membership.MOVE -> "替换全部原有分组，确认前可核对目标。"
        },lines=3)
        OutlinedTextField(text,{text=it.take(40);clear=false},Modifier.fillMaxWidth().testTag("shelf-folder-name"),
            singleLine=true,label={Text(if(removing)"筛选已有分组" else "选择或新建分组")},
            trailingIcon={
                if(typed)TextButton({toggle(name)}) {Text(if(name in groups)"勾选" else "新建并勾选")}
            })
        if(picked.isNotEmpty())LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            items(picked,key={it}) { label->
                InputChip(true,{toggle(label)},label={Strong(label,14,Tide,Modifier.widthIn(max=170.dp))},
                    trailingIcon={Glyph(Mark.CLOSE,Tide,14.dp,"取消勾选 "+label)})
            }
        }
        LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(vertical=6.dp)) {
            if(mode==Membership.MOVE && name.isBlank())item {
                Row(Modifier.fillMaxWidth().clickable {clear=!clear;picked=emptyList()}.padding(vertical=9.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(clear,null,Modifier.padding(horizontal=10.dp))
                    Strong("移回未归档",16,Copper)
                }
            }
            if(choices.isEmpty())item {
                Small(when {
                    removing -> "没有可移出的分组"
                    name.isNotBlank() -> "没有同名分组，可新建后继续勾选。"
                    else -> "输入分组名即可新建。"
                },modifier=Modifier.padding(vertical=12.dp))
            }
            items(choices,key={it}) { g->
                val on=g in checked
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if(on)SoftSea else Color.Transparent)
                    .toggleable(on,role=Role.Checkbox){toggle(g)}.padding(vertical=12.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(on,null,Modifier.padding(horizontal=10.dp))
                    Strong(g,16,if(on)Tide else Print,Modifier.weight(1f),lines=2)
                    join[g]?.let {Small("已有 "+it+" / "+targets.size+" 本",Tide,Modifier.padding(end=10.dp))}
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
            Small(when {
                clear -> "清除原分组"
                picked.isEmpty() && typed -> (if(name in groups)"加入 " else "新建 ")+name
                else -> "已勾选 "+picked.size+" 组"
            },Tide,Modifier.weight(1f),lines=2)
            TextButton(close){Text("取消")}
            Button({
                if(mode==Membership.MOVE || (removing && targets.any {it.secret}))replace=true
                else confirm(destinations,mode)
            },enabled=(addingBook || targets.isNotEmpty()) && (clear || destinations.isNotEmpty())) {Text(action)}
        }
    }
    if(replace)AlertDialog(onDismissRequest={replace=false},title={Text(if(removing)"确认移出分组？" else "替换 "+targets.size+" 本书的分组？")},
        text={Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(if(removing)"将移出以下分组" else if(clear)"移回未归档，移除全部原分组。" else "仅保留以下分组")
            if(!clear)Text(destinations.joinToString("、"))
            if(targets.any {it.secret})Text("从私密分组移出的书可能重新出现在普通书架。",color=Copper)
        }},
        confirmButton={TextButton({replace=false;confirm(destinations,mode)}){Text("确认"+mode.title)}},
        dismissButton={TextButton({replace=false}){Text("取消")}})
}

@Composable
internal fun SeriesDialog(books:List<Volume>,close:()->Unit,confirm:(List<Volume>,String)->Unit) {
    var name by remember { mutableStateOf(books.firstOrNull()?.series.orEmpty()) }
    var order by remember { mutableStateOf(books) }
    LibrarySheet("整理系列",close,"同一系列按这里的次序展示。清除系列不会删除书籍。") {
        OutlinedTextField(name,{name=it.take(60)},Modifier.fillMaxWidth(),singleLine=true,label={Text("系列名称")})
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(order,key={_,v->v.id}) { i,v ->
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Strong(""+(i+1)+"   "+v.title,15,modifier=Modifier.weight(1f),lines=2)
                    fun shift(to:Int) { order=order.toMutableList().apply {add(to,removeAt(i))} }
                    TextButton({shift(i-1)},enabled=i>0){Text("上移")}
                    TextButton({shift(i+1)},enabled=i<order.lastIndex){Text("下移")}
                }
            }
        }
        Row(Modifier.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
            TextButton({confirm(order,"")}){Text("清除系列")}
            Spacer(Modifier.weight(1f))
            Button({confirm(order,name.trim())},enabled=name.isNotBlank()){Text("保存顺序")}
        }
    }
}
