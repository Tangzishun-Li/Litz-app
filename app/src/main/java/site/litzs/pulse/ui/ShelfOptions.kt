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
            TextButton({o=ShelfOptions();local=local.copy(sort=-1,reverse=false);groupOnly=false}){Text("恢复默认")}
            Spacer(Modifier.weight(1f))
            TextButton(close){Text("取消")}
            Button({save(o,local)}) {Text("应用")}
        }
    }
}

@Composable
internal fun MembershipDialog(groups:List<String>,targets:List<Volume>,close:()->Unit,confirm:(String,Membership)->Unit) {
    var mode by remember {mutableStateOf(Membership.ADD)}
    var text by remember {mutableStateOf("")}
    val join=remember(targets){targets.flatMap {it.groups}.groupingBy {it}.eachCount()}
    val name=text.trim()
    AlertDialog(onDismissRequest=close,title={Text("管理分组  ·  "+targets.size+" 本")},text={
        Column {
            ChoiceRow(Membership.entries.map {it.title},mode.ordinal){mode=Membership.entries[it]}
            Small(when(mode) {
                Membership.ADD -> "保留已有分组，可加入更多分组。"
                Membership.REMOVE -> "仅移出选定分组，保留书和其他分组。"
                Membership.MOVE -> "替换所有原分组，留空则回到未归档。"
            },lines=3)
            OutlinedTextField(text,{text=it.take(40)},Modifier.fillMaxWidth(),singleLine=true,
                label={Text(if(mode==Membership.REMOVE)"分组名" else "选择或新建分组")})
            LazyColumn(Modifier.heightIn(max=226.dp)) {
                items(groups.filter {mode!=Membership.REMOVE || it in join}) { g->
                    Row(Modifier.fillMaxWidth().clickable {text=g}.padding(vertical=12.dp)) {
                        Strong(g,16,if(name==g)Tide else Print,Modifier.weight(1f))
                        join[g]?.let {Small("已含 "+it+" 本",Tide)}
                    }
                }
            }
        }
    },confirmButton={TextButton({confirm(name,mode)},enabled=targets.isNotEmpty() && when(mode){
        Membership.ADD -> name.isNotEmpty()
        Membership.MOVE -> true
        Membership.REMOVE -> name in join
    }){Text("确定"+mode.title)}},dismissButton={TextButton(close){Text("取消")}})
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
