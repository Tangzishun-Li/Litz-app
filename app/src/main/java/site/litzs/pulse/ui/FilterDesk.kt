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


private data class PreviewText(val heading:String,val body:String,val base:String,val rules:List<VisibleFilter>)
@Composable
internal fun FilterDesk(r:ReadingSession,selected:String,close:()->Unit){
    val c=r.context
    val book=r.book
    val scope=rememberCoroutineScope()
    var plan by remember(book.id){mutableStateOf<FilterPlan?>(null)}
    var editor by remember {mutableStateOf(if(selected.isBlank())null else BookFilter(selected.take(28),selected.take(1024)))}
    var msg by remember {mutableStateOf("")}
    var term by rememberSaveable {mutableStateOf("")}
    val i=r.position.section.coerceIn(book.pages.indices)
    var original by remember(i){mutableStateOf("")}
    val rev by RuleStore.revision.collectAsState()
    var confirm by remember{mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var expanded by remember {mutableStateOf(false)}
    var originalPlan by remember {mutableStateOf<FilterPlan?>(null)}
    LaunchedEffect(book.id,i) {
        val data=withContext(Dispatchers.IO) {
            val p=FilterPlan.load(c,book.id)
            val text=runCatching {ChapterInput.load(c,book,i).let {it.text(it.change(p))}}.getOrDefault("")
            val at=if(selected.isNotBlank())text.indexOf(selected.take(100)) else 0
            p to text.drop((at-110).coerceAtLeast(0)).take(3400)
        }
        original=data.second;plan=data.first;originalPlan=data.first
    }
    fun leave(){
        if(!busy)when {
            editor!=null->editor=null
            plan!=originalPlan->confirm=true
            else->close()
        }
    }
    LibrarySheet("本书替换",::leave,book.title){
        val value=plan
        if(value==null){LinearProgressIndicator(Modifier.fillMaxWidth());return@LibrarySheet}
        val draft=editor
        val valid=remember(draft){draft==null || runCatching {draft.checked()}.isSuccess}
        val active=remember(value,draft,valid){
            if(draft==null || !valid)value else value.copy(
                own=if(value.own.any {it.id==draft.id})value.own.map { if(it.id==draft.id)draft else it }
                    else value.own+draft, blocked=value.blocked-draft.id)
        }
        val preview by produceState<PreviewText?>(null,active,original,rev) {
            delay(if(draft==null)40 else 210)
            val base=original
            this.value=withContext(Dispatchers.Default){
                val title=ReadingCleanup.trace(c,book,book.pages[i].title,true,active).value
                val output=ReadingCleanup.trace(c,book,base,false,active).value
                PreviewText(title,output,base,ReadingCleanup.visible(c,book,active))
            }
        }
        val current=preview
        @Composable fun comparison() {
            if(current==null)LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                val before=current.base
                val after=current.body
                val change=if(before==after)-1 else (0 until min(before.length,after.length)).firstOrNull {before[it]!=after[it]}
                    ?:min(before.length,after.length)
                val index=if(expanded)0 else (change-36).coerceAtLeast(0)
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(Paper)
                    .clickable {expanded=!expanded}.padding(14.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                    Small("原文   ·   "+book.pages[i].title,Quiet,lines=2)
                    Small(before.drop(index).take(if(expanded)3400 else 130).ifBlank {"暂无本章正文"},Print,lines=if(expanded)70 else 3)
                    HorizontalDivider(color=Line)
                    Small("应用后   ·   "+current.heading,Tide,lines=2)
                    Text(after.drop(index).take(if(expanded)4000 else 150).ifBlank {"本段已隐藏"},
                        color=Print,fontFamily=WenKai,fontSize=17.sp,lineHeight=25.sp,maxLines=if(expanded)80 else 4)
                    Small(if(change<0)"样文未发生变化" else "取当前章节片段，点击切换预览长度",Tide,lines=2)
                }
            }
        }
        if(draft!=null){
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=26.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton({editor=null}){Text("取消编辑")}
                    Spacer(Modifier.weight(1f))
                    Button({plan=active;editor=null;term=""},enabled=valid && active.own.size<=160){Text("暂存到列表")}
                }
                OutlinedTextField(draft.name,{editor=draft.copy(name=it.take(96))},Modifier.fillMaxWidth(),label={Text("规则名")},singleLine=true)
                OutlinedTextField(draft.match,{editor=draft.copy(match=it.take(1024))},Modifier.fillMaxWidth(),label={Text("查找")},maxLines=5)
                OutlinedTextField(draft.to,{editor=draft.copy(to=it.take(2048))},Modifier.fillMaxWidth(),label={Text("替换为 · 留空隐藏")},maxLines=5)
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)){
                    FilterChip(draft.regex,{editor=draft.copy(regex=!draft.regex)},{Text("正则 RE2")})
                    FilterChip(draft.heading,{editor=draft.copy(heading=!draft.heading)},{Text("标题")})
                    FilterChip(draft.body,{editor=draft.copy(body=!draft.body)},{Text("正文")})
                }
                if(!valid)Small("请填写名称与匹配内容，选择作用范围。正则不能匹配空字符串。",Copper,lines=4)
                if(!value.enabled)Small("本书替换已暂停。保存后可在列表顶部开启。",Copper,lines=3)
                comparison()
            }
        } else {
            val list=current?.rules.orEmpty()
            val visible=remember(list,term){list.filter { (it.name+" "+it.match+" "+it.to).contains(term.trim(),true) }}
            val conflicts=list.count {it.conflict.isNotEmpty()}
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                TextButton({editor=BookFilter("","")},enabled=!busy && value.own.size<160){Text("新建规则")}
                Spacer(Modifier.weight(1f))
                Button({
                    busy=true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO){value.save(c,book.id)}
                            r.finishResults();r.results.clear();r.searchStatus=""
                            r.reload(r.fallback);r.page=null;r.visible=false;close()
                            r.message("已应用本书替换")
                        }catch(e:CancellationException){throw e}
                        catch(_:Exception){msg="无法保存，请检查正则或缩减规则数量。"}
                        finally {busy=false}
                    }
                },enabled=!busy && value!=originalPlan){Text("应用到本书")}
            }
            if(msg.isNotEmpty())Small(msg,Copper,lines=2)
            LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(bottom=26.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)){
                item {
                    BookSwitch("开启内容替换",value.enabled,"保留源文件，停用后可恢复原文。只改本书的顺序和启用状态。"){
                        plan=value.copy(enabled=it)
                    }
                    comparison()
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        FilterChip(value.hideTitle,{plan=value.copy(hideTitle=!value.hideTitle)},{Text("隐藏重复标题")})
                        FilterChip(value.plainTitle,{plan=value.copy(plainTitle=!value.plainTitle)},{Text("清理标题标记")})
                        FilterChip(value.ruby,{plan=value.copy(ruby=!value.ruby)},{Text("清理注音标记")})
                        FilterChip(value.split,{plan=value.copy(split=!value.split)},{Text("长段重分")})
                    }
                    Section("适用规则   "+list.count {it.id !in value.blocked}+" / "+list.size,"恢复顺序"){
                        plan=value.copy(priority=emptyList())
                    }
                    if(conflicts>0)Small("发现 "+conflicts+" 项相同匹配，先执行排在上面的规则。",Copper,lines=3)
                    if(list.size>=5)OutlinedTextField(term,{term=it.take(120)},Modifier.fillMaxWidth(),
                        singleLine=true,label={Text("搜索名称或替换内容")})
                    if(list.isEmpty())Small("选中文字可快速新建。订阅导入的规则适用于本书时也会出现在这里。",lines=4)
                }
                items(visible,key={it.id}){row->
                    val enabled=row.id !in value.blocked
                    val idx=list.indexOf(row)
                    Column(Modifier.fillMaxWidth().clip(Corners).background(Panel).padding(13.dp)) {
                        BookSwitch(row.name,enabled,listOfNotNull(if(row.own)"本书" else "导入",
                            if(row.regex)"正则" else "文字",if(row.heading)"标题" else null,if(row.body)"正文" else null).joinToString(" · ")){
                            plan=value.copy(blocked=if(it)value.blocked-row.id else value.blocked+row.id)
                        }
                        Small(row.match+"   →   "+row.to.ifEmpty {"隐藏"},Print,lines=4)
                        if(row.conflict.isNotEmpty())Small("与「"+row.conflict+"」匹配相同",Copper,lines=2)
                        Row(Modifier.horizontalScroll(rememberScrollState())){
                            fun move(to:Int){
                                val ids=list.map {it.id}.toMutableList()
                                ids.add(to,ids.removeAt(idx))
                                plan=value.copy(priority=ids)
                            }
                            if(row.own)TextButton({editor=value.own.firstOrNull {it.id==row.id}}){Text("编辑")}
                            TextButton({move(0)},enabled=idx>0){Text("置顶")}
                            TextButton({move(idx-1)},enabled=idx>0){Text("上移")}
                            TextButton({move(idx+1)},enabled=idx in 0 until list.lastIndex){Text("下移")}
                            if(row.own)TextButton({plan=value.copy(own=value.own.filterNot {it.id==row.id},
                                priority=value.priority-row.id,blocked=value.blocked-row.id)}){Text("移除",color=Copper)}
                        }
                    }
                }
            }
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("放弃本次调整？")},
        text={Text("原有规则和正文不会改变。")},confirmButton={TextButton({confirm=false;close()}){Text("放弃修改")}},
        dismissButton={TextButton({confirm=false}){Text("继续编辑")}})
}

@Composable
internal fun LocalChapterEditor(r:ReadingSession,close:()->Unit) {
    val c=r.context
    val v=r.book
    val index=r.position.section
    val scope=rememberCoroutineScope()
    var input by remember(index) {mutableStateOf<ChapterInput?>(null)}
    var draft by remember(index) {mutableStateOf(ChapterFix())}
    var base by remember(index) {mutableStateOf(FilterPlan())}
    var error by remember {mutableStateOf("")}
    var confirm by remember{mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var selected by remember {mutableIntStateOf(-1)}
    var text by remember {mutableStateOf("")}
    var query by remember {mutableStateOf("")}
    LaunchedEffect(index) {
        try {
            val (source,plan)=withContext(Dispatchers.IO){
                ChapterInput.load(c,v,index).also {it.raw;it.id} to FilterPlan.load(c,v.id)
            }
            draft=plan.fixes[source.id]?:ChapterFix()
            base=plan
            input=source
        }catch(e:CancellationException){throw e}
        catch(_:Exception){error="请先在目录中缓存本章。"}
    }
    val changed=draft!=(base.fixes[input?.id.orEmpty()]?:ChapterFix())
    fun leave(){
        if(!busy)when{
            selected>=0->selected=-1
            changed->confirm=true
            else->close()
        }
    }
    LibrarySheet("编辑本章内容",::leave,v.pages[index].title){
        val src=input
        if(error.isNotEmpty())Small(error,Copper,lines=4)
        if(src==null){
            if(error.isEmpty())LinearProgressIndicator(Modifier.fillMaxWidth())
            return@LibrarySheet
        }
        if(selected in src.raw.indices){
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=24.dp),
                verticalArrangement=Arrangement.spacedBy(9.dp)){
                Row(verticalAlignment=Alignment.CenterVertically){
                    TextButton({selected=-1}){Text("取消")}
                    TextButton({text=src.raw[selected]}){Text("恢复原句")}
                    Spacer(Modifier.weight(1f))
                    Button({
                        draft=draft.copy(lines=if(text==src.raw[selected])draft.lines-selected else draft.lines+(selected to text))
                        selected=-1
                    }){Text("暂存此段")}
                }
                Small("原文第 "+(selected+1)+" 段",Tide)
                Small(src.raw[selected],lines=8)
                OutlinedTextField(text,{text=it.replace('\n',' ').replace('\r',' ').take(32000)},Modifier.fillMaxWidth(),
                    label={Text("修订 · 留空隐藏本段")},minLines=4,maxLines=14)
            }
        } else {
            val indices=remember(src,draft,query) {
                val result=src.raw.indices.filter { (draft.lines[it]?:src.raw[it]).contains(query.trim(),true) }
                if(draft.reverse)result.asReversed() else result
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                TextButton({draft=ChapterFix()},enabled=!busy){Text("恢复本章原文")}
                Spacer(Modifier.weight(1f))
                Button({
                    busy=true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO){
                                require(ChapterInput.load(c,v,index).id==src.id)
                                val now=FilterPlan.load(c,v.id)
                                require(now.fixes[src.id]==base.fixes[src.id])
                                val fixes=if(draft==ChapterFix())now.fixes-src.id else now.fixes+(src.id to draft)
                                now.copy(fixes=fixes).save(c,v.id)
                            }
                            r.finishResults();r.results.clear();r.searchStatus=""
                            r.page=null;r.visible=false;r.reload(r.fallback);close()
                            r.message("已保存本章修订")
                        }catch(e:CancellationException){throw e}
                        catch(_:Exception){error="本章内容已变化或本书修订过多，未保存。请重新核对。"}
                        finally {busy=false}
                    }
                },enabled=changed && !busy){Text("应用到本章")}
            }
            BookSwitch("逆序显示本章段落",draft.reverse,
                "仅保存修订，不改原件。书源正文变更时停用旧修订。"){draft=draft.copy(reverse=it)}
            OutlinedTextField(query,{query=it.take(128)},Modifier.fillMaxWidth(),singleLine=true,
                label={Text("查找段落 · 已改 "+draft.lines.size+" 段")})
            LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(bottom=28.dp)){
                items(indices,key={it}){i->
                    val copy=draft.lines[i]?:src.raw[i]
                    Column(Modifier.fillMaxWidth().clickable {text=copy;selected=i}.padding(vertical=10.dp)){
                        Small("第 "+(i+1)+" 段"+if(i in draft.lines)"  ·  已改" else "",if(i in draft.lines)Tide else Quiet)
                        Text(copy.ifEmpty {"空行"},color=Print,fontSize=17.sp,lineHeight=25.sp,fontFamily=WenKai,maxLines=7,
                            overflow=TextOverflow.Ellipsis)
                    }
                    HorizontalDivider(color=Line)
                }
            }
        }
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("放弃本章修订？")},
        confirmButton={TextButton({confirm=false;close()}){Text("放弃修改")}},
        dismissButton={TextButton({confirm=false}){Text("继续编辑")}})
}
