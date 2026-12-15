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
internal fun TxtRuleDesk(book:Volume,current:Division,close:()->Unit,choose:(TxtTocRule)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var loaded by remember {mutableStateOf(false)}
    var rules by remember {mutableStateOf(emptyList<TxtTocRule>())}
    var working by remember {mutableStateOf(false)}
    var notice by remember {mutableStateOf("")}
    var picks by remember {mutableStateOf(setOf<Long>())}
    var editing by remember {mutableStateOf<TxtTocRule?>(null)}
    var batch by remember {mutableStateOf<RuleReadback?>(null)}
    var paste by remember {mutableStateOf(false)}
    var help by remember {mutableStateOf(false)}
    var delete by remember {mutableStateOf(setOf<Long>())}
    var matched by remember {mutableStateOf<TxtTocRule?>(null)}
    var draft by remember {mutableStateOf("")}
    val enabled=loaded && !working
    val picked=rules.filter {it.id in picks}
    LaunchedEffect(Unit) {
        try {
            rules=withContext(Dispatchers.IO){TxtRules.saved(c)}
            loaded=true
        }catch(e:CancellationException){throw e}
        catch(_:Exception){notice="暂时无法打开本机规则库，旧文件未改动"}
    }
    fun run(block:suspend ()->Unit){
        if(!enabled)return
        working=true;notice=""
        scope.launch{
            try {block()}
            catch(e:CancellationException){throw e}
            catch(e:Exception) {
                notice=when(e){
                    is IllegalArgumentException->e.message?.takeIf {(it.firstOrNull()?.code?:0) in 0x4e00..0x9fff}
                    else->null
                }?:"未能处理，请检查格式、文件大小和本机空间"
            }finally{working=false}
        }
    }
    fun save(next:List<TxtTocRule>){
        val previous=rules
        run {
            withContext(Dispatchers.IO){TxtRules.save(c,previous,next)}
            rules=next;picks=emptySet();matched=null
            notice="已保存 "+next.size+" 条规则"
        }
    }
    fun receive(input:String="",file:Uri?=null)=run {batch=TxtRules.read(c,input,file)}
    val open=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->if(uri!=null)receive(file=uri)}
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        val raw=draft;draft=""
        if(uri!=null && raw.isNotBlank())run {writeBookText(c,uri,raw);notice="分章规则已导出"}
    }
    fun copy(item:TxtTocRule){
        val raw=item.json(0).toString(2)
        runCatching {
            requireNotNull(c.getSystemService(android.content.ClipboardManager::class.java)).setPrimaryClip(
                android.content.ClipData.newPlainText("TXT 分章规则",raw))
        }.onSuccess {notice="已复制单条规则"}.onFailure {notice="系统未能写入剪贴板"}
    }
    fun locate(item:TxtTocRule,top:Boolean){
        val rest=rules.filterNot {it.id==item.id}
        save(if(top)listOf(item)+rest else rest+item)
    }
    LibrarySheet("分章规则库",close,"已启用 "+rules.count {it.enable}+" / "+rules.size){
        if(working)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(notice.isNotEmpty())Small(notice,Tide,lines=3)
        if(picks.isEmpty()){
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                FilledTonalButton({editing=TxtTocRule("",current.expression,current.volumeExpression)},enabled=enabled) {Text("新建规则")}
                TextButton({paste=true},enabled=enabled){Text("粘贴 / 网址")}
                TextButton({open.launch("*/*")},enabled=enabled){Text("读取文件")}
                BookCodeButton(enabled,{receive(it)},label="分章规则")
                TextButton({
                    val presets=TxtRules.defaults()
                    batch=RuleReadback(presets,presets.size,0,0)
                },enabled=enabled){Text("导入预设")}
                TextButton({help=true}){Text("说明")}
            }
            Row(verticalAlignment=Alignment.CenterVertically){
                TextButton({run {
                    val match=TxtRules.select(rules,TextIndex.sample(c,book,current.charset))
                    matched=match?.first
                    notice=if(match==null)"未找到间距足够的标题。可自行选择规则预览。"
                        else "建议使用「"+match.first.name+"」，样本命中 "+match.second+" 处"
                }},enabled=enabled && rules.any{it.enable}){Text("匹配本书")}
                Spacer(Modifier.weight(1f))
                if(current.expression.isNotBlank())TextButton({
                    copy(TxtTocRule("本书分章",current.expression,current.volumeExpression))
                }){Text("复制当前规则")}
                if(rules.isNotEmpty())TextButton({picks=rules.map {it.id}.toSet()},enabled=enabled){Text("全选")}
            }
            matched?.let {item->Button({choose(item)},enabled=enabled){Text("使用建议规则")}}
        }else{
            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                Strong("已选 "+picked.size,16,Tide)
                TextButton({picks=rules.mapTo(hashSetOf()){it.id}},enabled=enabled){Text("全选")}
                TextButton({save(rules.map {if(it.id in picks)it.copy(enable=true) else it})},enabled=enabled){Text("启用")}
                TextButton({save(rules.map {if(it.id in picks)it.copy(enable=false) else it})},enabled=enabled){Text("停用")}
                TextButton({draft=TxtRules.export(picked).toString(2);export.launch("Litz-TXT-分章规则.json")},enabled=enabled){Text("导出")}
                TextButton({delete=picks},enabled=enabled){Text("删除",color=Copper)}
                TextButton({picks=emptySet()},enabled=enabled){Text("取消")}
            }
        }
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(7.dp)){
            if(loaded && rules.isEmpty())item {
                Notice("用预设建立第一组规则，或导入「阅读」的分章规则。点使用后回到目录预览，确认前不会改动书籍。")
                TextButton({
                    val list=TxtRules.defaults()
                    batch=RuleReadback(list,list.size,0,0)
                },enabled=enabled){Text("选择内置预设")}
            }
            itemsIndexed(rules,key={_,item->item.id}){i,item->
                val on=item.id in picks
                val active=current.expression==item.chapterRule && current.volumeExpression==item.volumeRule
                var more by remember {mutableStateOf(false)}
                Column(Modifier.fillMaxWidth().clip(Corners).background(if(active || on)SoftSea else Paper)
                    .padding(horizontal=10.dp,vertical=6.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(on,{picks=if(on)picks-item.id else picks+item.id},enabled=enabled)
                        Column(Modifier.weight(1f).clickable(enabled=enabled){editing=item}){
                            Strong(item.name,16)
                            Small(if(item.enable)"参与匹配" else "不参与匹配",if(item.enable)Tide else Quiet)
                        }
                        TextButton({choose(item)},enabled=enabled){Text(if(active)"当前" else "使用")}
                        Box{
                            IconButton({more=true},enabled=enabled){Glyph(Mark.MORE,Tide,20.dp,item.name+" 操作")}
                            DropdownMenu(more,{more=false}){
                                DropdownMenuItem(text={Text("编辑")},onClick={more=false;editing=item})
                                DropdownMenuItem(text={Text("复制规则")},onClick={more=false;copy(item)})
                                DropdownMenuItem(text={Text(if(item.enable)"停用" else "启用")},onClick={
                                    more=false;save(rules.map {if(it.id==item.id)it.copy(enable=!it.enable) else it})
                                })
                                if(i>0) DropdownMenuItem(text={Text("置顶")},onClick={more=false;locate(item,true)})
                                if(i!=rules.lastIndex) DropdownMenuItem(text={Text("置底")},onClick={more=false;locate(item,false)})
                                DropdownMenuItem(text={Text("删除",color=Copper)},onClick={more=false;delete=setOf(item.id)})
                            }
                        }
                    }
                    Small(item.chapterRule,Print,Modifier.padding(horizontal=12.dp),lines=2)
                    if(item.volumeRule.isNotBlank())Small("卷  "+item.volumeRule,Quiet,Modifier.padding(horizontal=12.dp),lines=2)
                }
            }
        }
    }
    if(paste){
        var raw by remember {mutableStateOf("")}
        var oversized by remember {mutableStateOf(false)}
        AlertDialog(onDismissRequest={paste=false},title={Text("导入分章规则")},text={
            Column {
                OutlinedTextField(raw,{
                    oversized=it.length>200_000
                    if(!oversized)raw=it
                },Modifier.fillMaxWidth(),label={Text("JSON 或 HTTPS 地址")},minLines=3,maxLines=7)
                Small(if(oversized)"粘贴内容太长，请改用文件" else "读取后先预览。单次最多 1 MB，不运行脚本。",lines=3)
            }
        },confirmButton={TextButton({paste=false;receive(raw)},enabled=!oversized && raw.isNotBlank()){Text("读取预览")}},
            dismissButton={TextButton({paste=false}){Text("取消")}})
    }
    batch?.let {input->
        val known=remember(rules){rules.mapTo(hashSetOf()){it.key}}
        val available=remember(input,rules){input.rules.filter {it.key !in known}}
        var checked by remember(input){mutableStateOf(available.mapTo(hashSetOf()){it.id}.toSet())}
        LibrarySheet("预览分章规则",{batch=null},"共 "+input.total+" 条") {
            Small("可新增 "+available.size+"  ·  重复 "+(input.duplicate+input.rules.size-available.size)+"  ·  格式不支持 "+input.skipped,lines=3)
            Row(verticalAlignment=Alignment.CenterVertically){
                FilledTonalButton({
                    batch=null
                    save(TxtRules.combine(rules,available.filter {it.id in checked}))
                },enabled=checked.isNotEmpty() && checked.size+rules.size<=TxtRules.MAX){Text("导入所选  "+checked.size)}
                TextButton({checked=if(checked.size==available.size) emptySet() else available.mapTo(hashSetOf()){it.id}}){
                    Text(if(checked.size==available.size)"清空" else "全选")
                }
            }
            if(checked.size+rules.size>TxtRules.MAX)Small("规则库最多 192 条，请减少选择",Copper)
            LazyColumn(Modifier.weight(1f)){
                items(input.rules,key={it.id}){item->
                    val duplicate=item.key in known
                    val mark=item.id in checked
                    Row(Modifier.fillMaxWidth().clickable(enabled=!duplicate){checked=if(mark)checked-item.id else checked+item.id}
                        .padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(mark,null,Modifier.padding(10.dp),enabled=!duplicate)
                        Column(Modifier.weight(1f)){
                            Strong(item.name+if(duplicate)"  ·  已有" else "",15)
                            Small(item.chapterRule,Print,lines=4)
                            if(item.example.isNotBlank())Small(item.example,lines=2)
                        }
                    }
                    HorizontalDivider(color=Line)
                }
            }
        }
    }
    editing?.let {original->
        var item by remember(original){mutableStateOf(original)}
        var error by remember {mutableStateOf("")}
        val fresh=rules.none {it.id==item.id}
        LibrarySheet(if(fresh)"新建分章规则" else "编辑分章规则",{editing=null},"TXT  ·  逐行匹配") {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
                OutlinedTextField(item.name,{item=item.copy(name=it)},Modifier.fillMaxWidth(),label={Text("名称")},singleLine=true)
                OutlinedTextField(item.chapterRule,{item=item.copy(chapterRule=it)},Modifier.fillMaxWidth(),label={Text("分章正则")},minLines=2,maxLines=5)
                OutlinedTextField(item.volumeRule,{item=item.copy(volumeRule=it)},Modifier.fillMaxWidth(),label={Text("卷名正则 · 可选")},maxLines=5)
                OutlinedTextField(item.example,{item=item.copy(example=it)},Modifier.fillMaxWidth(),label={Text("示例 · 可选")},maxLines=5)
                BookSwitch("参与匹配",item.enable){item=item.copy(enable=it)}
                if(error.isNotEmpty())Small(error,Copper,lines=3)
                TextButton({help=true}){Text("查看规则说明")}
            }
            Button({
                val clean=item.copy(name=item.name.trim(),chapterRule=item.chapterRule.trim(),volumeRule=item.volumeRule.trim(),
                    example=item.example.trim())
                val reason=runCatching {clean.check()}.exceptionOrNull()?.message
                if(reason!=null)error=reason
                else if(rules.any {it.id!=clean.id && it.key==clean.key})error="相同规则已经存在"
                else{
                    editing=null
                    save(if(fresh)rules+clean else rules.map {if(it.id==clean.id)clean else it})
                }
            }){Text("保存改动")}
        }
    }
    if(delete.isNotEmpty())AlertDialog(onDismissRequest={delete=emptySet()},title={Text("删除 "+delete.size+" 条规则？")},
        text={Text("已应用的书籍保留原来的分章结果和规则。")},
        confirmButton={TextButton({save(rules.filterNot {it.id in delete});delete=emptySet()}){Text("删除")}},
        dismissButton={TextButton({delete=emptySet()}){Text("取消")}})
    if(help)AlertDialog(onDismissRequest={help=false},title={Text("使用分章规则")},text={
        Text("按行匹配标题，卷名和章名可以分别填写。例如 ^第.{1,12}章.* 用于中文章节。匹配本书会读取开头约 13 万字，至少命中两处相隔 1000 字以上的标题，次数相同优先排在前面的规则。短篇可直接点使用。分章表达式由 RE2/J 处理，部分前后查找和反向引用不支持。")
    },confirmButton={TextButton({help=false}){Text("知道了")}})
}
