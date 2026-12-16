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
import androidx.compose.ui.platform.testTag

/** Keep the actual projection and its position across editor / diagnostic subpages. */
internal class SourceView {
    val groups=mutableStateOf<Set<String>>(emptySet())
    val searching=mutableStateOf(false)
    val filter=mutableStateOf(SiteFilter.ALL)
    val sort=mutableStateOf(SiteOrder.SAVED)
    val reverse=mutableStateOf(false)
    var last:SiteWindow?=null
}
internal data class SiteProjection(val index:SourceIndex,val query:String,val filter:SiteFilter,
    val groups:Set<String>,val sort:SiteOrder,val reverse:Boolean)
internal data class SiteWindow(val input:SiteProjection,val sites:List<ReadingSource>)

@Composable
internal fun SourceRange(sites:List<ReadingSource>,start:Int,close:()->Unit,confirm:(Set<String>)->Unit) {
    var from by remember { mutableStateOf((start+1).coerceIn(1,sites.size.coerceAtLeast(1)).toString()) }
    var to by remember {mutableStateOf("")}
    val a=(from.toIntOrNull()?:0)-1
    val b=(to.toIntOrNull()?:0)-1
    val valid=a in sites.indices && b in sites.indices
    AlertDialog(onDismissRequest=close,title={Text("选择区间")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            Small("仅按当前列表的次序补选，原有选择会保留。共 "+sites.size+" 个。",lines=3)
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                val digits=androidx.compose.foundation.text.KeyboardOptions(keyboardType=KeyboardType.Number)
                OutlinedTextField(from,{from=it.filter(Char::isDigit).take(7)},Modifier.weight(1f).testTag("source-range-a"),
                    singleLine=true,label={Text("从第几条")},keyboardOptions=digits)
                OutlinedTextField(to,{to=it.filter(Char::isDigit).take(7)},Modifier.weight(1f).testTag("source-range-b"),
                    singleLine=true,label={Text("到第几条")},keyboardOptions=digits)
            }
            if(valid) {
                Small(sites[a].name+" 至 "+sites[b].name,Print,lines=3)
                Strong("区间内 "+(abs(a-b)+1)+" 个",16,Tide)
            }else if(to.isNotBlank())Small("请填写 1 至 "+sites.size+" 以内的序号",Copper)
        }
    },confirmButton={TextButton({confirm(ShelfLogic.range(sites.map {it.id},a,b))},enabled=valid){Text("加入选择")}},
        dismissButton={TextButton(close){Text("取消")}})
}

@Composable
internal fun SourceArrange(sites:List<ReadingSource>,index:SourceIndex,offset:Int,
                           close:()->Unit,save:(List<String>)->Unit) {
    val original=remember(sites){sites.map {it.id}}
    var ids by remember(original) {mutableStateOf(original)}
    val scroll=rememberLazyListState(offset.coerceIn(0,original.lastIndex.coerceAtLeast(0)))
    var history by remember {mutableStateOf(emptyList<List<String>>())}
    var discard by remember {mutableStateOf(false)}
    var grabbed by remember {mutableIntStateOf(-1)}
    var target by remember {mutableIntStateOf(-1)}
    var dragPos by remember {mutableFloatStateOf(0f)}
    val density=LocalDensity.current.density
    val dirty=ids!=original
    val saved=remember(original,index) {
        val wanted=original.toSet()
        index.sites.mapNotNull {it.id.takeIf(wanted::contains)}
    }
    fun edit(next:List<String>) {
        if(next!=ids) { history=(history+listOf(ids)).takeLast(10);ids=next }
    }
    fun finish(){if(dirty)discard=true else close()}
    fun nearest(){
        target=scroll.layoutInfo.visibleItemsInfo.minByOrNull {abs(dragPos-it.offset-it.size/2f)}?.index?:-1
    }
    LaunchedEffect(grabbed) {
        if (grabbed<0)return@LaunchedEffect
        while(isActive){
            val end=scroll.layoutInfo.viewportEndOffset
            val diff=when {
                dragPos<44*density -> -7*density
                dragPos>end-44*density -> 7*density
                else -> 0f
            }
            if(diff!=0f && scroll.scrollBy(diff)!=0f)nearest()
            delay(18)
        }
    }
    LibrarySheet("手动排列",::finish,"当前 "+ids.size+" 个书源") {
        Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            FilledTonalButton({save(ids)},enabled=ids!=saved && grabbed<0){Text("保存顺序")}
            TextButton({edit(ids.sortedBy {index.latency[it]?.takeIf {n->n>0}?:Long.MAX_VALUE})},
                enabled=ids.any{(index.latency[it]?:0L)>0}){Text("按响应排位")}
            TextButton({ids=history.last();history=history.dropLast(1)},enabled=history.isNotEmpty()){Text("撤销")}
            TextButton({edit(saved)},enabled=ids!=saved){Text("还原")}
        }
        Small("长按拖动，或点箭头微调。保存只调整当前列表占用的位置，其他书源留在原位。响应时间来自上次手动测试。",lines=4)
        LazyColumn(Modifier.weight(1f).pointerInput(scroll) {
            detectDragGesturesAfterLongPress(onDragStart={p->
                dragPos=p.y
                grabbed=scroll.layoutInfo.visibleItemsInfo.firstOrNull {p.y>=it.offset && p.y<it.offset+it.size}?.index?:-1
                target=grabbed
            },onDragEnd={
                if(grabbed>=0 && target>=0)edit(ShelfLogic.move(ids,grabbed,target))
                grabbed=-1;target=-1
            },onDragCancel={grabbed=-1;target=-1}) { change,amount->
                if(grabbed>=0) {
                    change.consume()
                    dragPos+=amount.y
                    nearest()
                }
            }
        },state=scroll,verticalArrangement=Arrangement.spacedBy(5.dp)) {
            itemsIndexed(ids,key={_,id->id}) {i,id->
                val site=index.byId.getValue(id)
                Row(Modifier.fillMaxWidth().animateItem().clip(Corners)
                    .background(when(i){target->SoftOrange;grabbed->SoftSea;else->Panel})
                    .padding(start=10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Small((i+1).toString(),Tide,Modifier.width(45.dp))
                    Column(Modifier.weight(1f).padding(vertical=9.dp)){
                        Strong(site.name,15)
                        Small(site.host,lines=1)
                    }
                    IconButton({edit(ShelfLogic.move(ids,i,i-1))},enabled=i>0){
                        Glyph(Mark.DOWN,if(i>0)Tide else Line,18.dp,"上移 "+site.name,Modifier.rotate(180f))
                    }
                    IconButton({edit(ShelfLogic.move(ids,i,i+1))},enabled=i<ids.lastIndex) {
                        Glyph(Mark.DOWN,if(i<ids.lastIndex)Tide else Line,18.dp,"下移 "+site.name)
                    }
                }
            }
        }
    }
    if(discard) AlertDialog(onDismissRequest={discard=false},title={Text("放弃本次排列？")},
        confirmButton={TextButton(close){Text("放弃")}},dismissButton={TextButton({discard=false}){Text("继续排列")}})
}
