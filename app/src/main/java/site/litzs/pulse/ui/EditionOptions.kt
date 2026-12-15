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

@Composable
internal fun EditionInterval(active:Boolean) {
    val c=LocalContext.current
    var millis by remember {mutableIntStateOf(Editions.spacing(c))}
    var show by remember {mutableStateOf(false)}
    TextButton({show=true},enabled=active){
        Text(if(millis==0)"换源间隔" else "间隔 "+millis+" ms")
    }
    if(show) {
        var text by remember { mutableStateOf(millis.toString()) }
        val amount=text.toIntOrNull()
        AlertDialog(onDismissRequest={show=false},title={Text("换源请求间隔")},text={
            Column(verticalArrangement=Arrangement.spacedBy(9.dp)){
                Small("用于单本和批量换源。限制相邻书源搜索的发起时间，批量时也会在相邻两本书之间等待。0 表示不额外等待，最多三个请求并发。",lines=5)
                OutlinedTextField(text,{text=it.filter(Char::isDigit).take(5)},singleLine=true,
                    keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(keyboardType=KeyboardType.Number),
                    label={Text("间隔 · 0 至 30000 毫秒")})
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    listOf(0,300,750,1500,3000).forEach {ms->
                        FilterChip(amount==ms,{text=ms.toString()},label={Text(if(ms==0)"无" else ms.toString())})
                    }
                }
            }
        },confirmButton={TextButton({
            millis=requireNotNull(amount);Editions.setSpacing(c,millis);show=false
        },enabled=amount!=null && amount in 0..30000){Text("保存")}},
            dismissButton={TextButton({show=false}){Text("取消")}})
    }
}

@Composable
internal fun EditionOptions(edition:SearchEdition,old:OriginalWork,close:()->Unit,
    updated:(List<ReadingSource>,Boolean)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val site=edition.site
    var editing by remember {mutableStateOf(false)}
    var permission by remember {mutableStateOf<String?>(null)}
    var login by remember {mutableStateOf(false)}
    var option by remember {mutableStateOf("")}
    var data by remember {mutableStateOf(edition.hit)}
    var busy by remember {mutableStateOf(false)}
    var notice by remember {mutableStateOf("")}
    fun work(block:suspend ()->Unit) {
        if(busy)return
        busy=true;notice=""
        scope.launch {
            try {block()}
            catch(e:CancellationException){throw e}
            catch(e:Exception) {
                when(e) {
                    is StepApproval->permission=""
                    is ExtraOrigin->permission=e.origin
                }
                notice=sourceError(e)
            }finally{busy=false}
        }
    }
    fun change(action:String) {
        work {
            val available=withContext(Dispatchers.IO) {
                val index=SourceIndex(Sources.list(c),c,false)
                val pos=index.sites.indexOfFirst {it.id==site.id}
                require(pos>=0 && index.sites[pos].raw.toString()==site.raw.toString()){"书源已变化，请重新找版本"}
                val peers=Editions.available(c,old).mapTo(hashSetOf()){it.id}
                val changes=when(action){
                    "停用书源"->SourceChanges(enabled=false)
                    "移除书源"->SourceChanges(remove=true)
                    else->{
                        val next=if(action=="提高顺序")(pos-1 downTo 0) else (pos+1 until index.sites.size)
                        val dest=next.firstOrNull {index.sites[it].id in peers}?:error("已在这一侧的边界")
                        SourceChanges(position=dest)
                    }
                }
                changes.apply(c,index,setOf(site.id))
                Editions.available(c,old)
            }
            updated(available,action=="停用书源" || action=="移除书源")
        }
    }
    LibrarySheet(if(editing)"修改来源规则" else "版本与书源",
        {if(editing && !busy){editing=false;notice=""}else if(!editing)close()},site.name) {
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(notice.isNotEmpty())Small(notice,Copper,lines=4)
        if(editing) {
            SourceEditor(site,save={next->
                work {
                    val sources=withContext(Dispatchers.IO){
                        Sources.replace(c,site,next)
                        Editions.available(c,old)
                    }
                    updated(sources,true)
                }
            },parse={})
        }else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
            Strong(data.title,21)
            Small(listOf(data.author,data.words,data.latest).filter {it.isNotEmpty()}.joinToString("  ·  ").ifBlank {"站点未返回附加资料"},Tide,lines=3)
            if(data.info.isNotBlank())Small(data.info,Print,lines=80)
            TextButton({
                work {
                    Editions.verify(c,site)
                    val full=WebRules.details(c,site,edition.hit.url).hit
                    data=full.copy(author=full.author.ifBlank {data.author},info=full.info.ifBlank {data.info},
                        words=full.words.ifBlank {data.words},latest=full.latest.ifBlank {data.latest})
                    notice=if(data.words.isEmpty())"站点没有提供总字数，可在目录里统计选中的一章。" else "已读取详情"
                }
            },enabled=!busy){Text("获取简介与字数")}
            HorizontalDivider(color=Line)
            Strong(site.name,17)
            Small(listOf(site.host,site.group).filter {it.isNotEmpty()}.joinToString("  ·  "),Tide)
            Small("调整顺序会同时改变书源管理中的保存顺序。修改规则、移除或停用后，将撤下此站的旧候选。",lines=4)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton({change("提高顺序")},enabled=!busy){Text("提高顺序")}
                TextButton({change("降低顺序")},enabled=!busy){Text("降低顺序")}
                TextButton({editing=true;notice=""},enabled=!busy){Text("修改规则")}
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton({login=true},enabled=!busy){Text("登录")}
                TextButton({permission=""},enabled=!busy){Text("权限")}
                listOf("停用书源","移除书源").forEach {label->
                    TextButton({option=label},enabled=!busy){Text(label,color=Copper)}
                }
            }
        }
    }
    if(login)SourceLogin(site){login=false}
    permission?.let {origin-> RulePermissionDialog(site,origin,close={permission=null}) {permission=null} }
    if(option.isNotEmpty())AlertDialog(onDismissRequest={option=""},title={Text(option+"？")},
        text={Text("此操作影响所有使用「"+site.name+"」的书籍，包含其他分组。已缓存的内容和笔记会保留，继续读取新章节需要重新接入。")},
        confirmButton={TextButton({val request=option;option="";change(request)}){Text("确认",color=Copper)}},
        dismissButton={TextButton({option=""}){Text("取消")}})
}
