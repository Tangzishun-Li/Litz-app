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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent

private data class BookOrigin(val address:String,val site:ReadingSource?)
private enum class BookToolTab(val caption:String) {
    SHARE("分享书籍"), PROFILE("刷新资料"), VALUES("规则变量")
}

@Composable
internal fun BookDetailsTools(v:Volume, diagnose:(ReadingSource)->Unit, useProfile:(ShelfHit)->Unit) {
    val c=LocalContext.current
    var tab by remember(v.id) {mutableStateOf<BookToolTab?>(null)}
    var missing by remember(v.id) {mutableStateOf(false)}
    var journal by remember(v.id){mutableStateOf(false)}
    if(journal)ReadingJournalDesk({journal=false},book=v.id)
    val version by Sources.revision.collectAsState()
    val origin by produceState<BookOrigin?>(null,v.id,v.sourceName,version) {
        if(v.online) {
            value=withContext(Dispatchers.IO) {
                runCatching {
                    val meta=Serials.exportIndex(c,v)
                    BookOrigin(meta.field("book"),Sources.list(c).firstOrNull {it.id==meta.field("site")})
                }.getOrNull()
            }
            missing=value==null
        }
    }
    val source=origin?.site
    val meta=origin
    val available=source?.enabled==true
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        TextButton({tab=BookToolTab.SHARE}) { Text("分享书籍") }
        if(v.online) {
            TextButton({tab=BookToolTab.PROFILE},enabled=available) {Text("刷新资料")}
            TextButton({tab=BookToolTab.VALUES},enabled=source!=null) {Text("规则变量")}
            if(source!=null)TextButton({diagnose(source)}) { Text("书源检查") }
            TextButton({journal=true}){Text("本书日志")}
        }
    }
    if(v.online)when {
        missing -> Small("找不到原始书目。缓存仍可读，可试试换源。",Copper)
        meta!=null && !available -> Small("原书源已移除或停用，已缓存内容仍可读。",Copper)
        source!=null -> Small("来源  "+source.name,Tide)
    }
    val shown=tab ?: return
    val scope=rememberCoroutineScope()
    var job by remember(shown) {mutableStateOf<Job?>(null)}
    var notice by remember(shown) {mutableStateOf("")}
    var profile by remember(v.id,source) {mutableStateOf<BookProfile?>(null)}
    val busy=job!=null
    fun close() {job?.cancel();tab=null}
    fun runTask(block:suspend ()->Unit) {
        if(job!=null)return
        notice=""
        val pendingJob=scope.launch(start=CoroutineStart.LAZY) {
            try { block() }
            catch(e:CancellationException) {throw e}
            catch(_:Exception) {
                notice=if(shown==BookToolTab.VALUES)"变量未能读写。请检查长度与设备锁定状态。"
                    else "未能读取书籍资料，请使用书源检查确认登录、授权和规则。原资料未改动。"
            } finally { job=null }
        }
        job=pendingJob
        pendingJob.start()
    }
    fun fetch() {
        if(source!=null && meta!=null && available) runTask {
            profile=WebRules.details(c,source,meta.address,v.id)
        }
    }
    fun copy(label:String,text:String) {
        if(text.isBlank())return
        runCatching { c.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label,text)) }
            .onSuccess {notice="已复制"+label}.onFailure {notice="复制失败"}
    }
    LibrarySheet(shown.caption,::close,v.title) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=24.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)){
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(notice.isNotBlank())Small(notice,Tide,lines=4)
            when(shown) {
                BookToolTab.SHARE -> {
                    val card=remember(v){SharedBooks.card(v)}
                    var intro by remember(v.id) {mutableStateOf(false)}
                    var link by remember(v.id) {mutableStateOf(false)}
                    val url=remember(meta){SharedBooks.shareLink(meta?.address.orEmpty())}
                    val toc=remember(profile){SharedBooks.shareLink(profile?.toc.orEmpty())}
                    var ok by remember(v.id,v.secret) {mutableStateOf(!v.secret)}
                    if(v.secret) BookSwitch("确认分享本次预览中的私密书目",ok,"分享或复制后内容可能保留在其他应用中。"){ok=it}
                    if(card.intro.isNotBlank())BookSwitch("包含简介",intro){intro=it}
                    if(url.isNotEmpty())BookSwitch("附上书籍网址",link,"已去掉账号、片段和非书目参数，请检查路径。"){link=it}
                    val body=listOfNotNull("《"+card.name+"》",card.author.takeIf {it.isNotBlank()},
                        card.intro.takeIf {intro},url.takeIf {link}).joinToString("\n")
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Paper).padding(16.dp)){
                        Small("分享预览",Tide)
                        Text(body,color=Print,fontSize=16.sp,lineHeight=26.sp)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())){
                        Button({
                            val intent=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,body)
                            runCatching { c.startActivity(Intent.createChooser(intent,"分享书籍")) }.onFailure {notice="没有可用的分享应用"}
                        },enabled=ok){Text("系统分享")}
                        TextButton({copy("书目",body)},enabled=ok){Text("复制预览")}
                    }
                    if(v.online) {
                        HorizontalDivider(color=Line)
                        if(url.isNotEmpty()) {
                            Text(url,color=Print)
                            TextButton({copy("书籍网址",url)},enabled=ok){Text("复制书籍网址")}
                        }else Small("书籍地址可能含有私密信息，已隐藏。",Copper)
                        if(profile==null && available)TextButton({fetch()},enabled=!busy){Text("读取目录网址")}
                        if(toc.isNotEmpty()) {
                            Text(toc,color=Print)
                            TextButton({copy("目录网址",toc)},enabled=ok){Text("复制目录网址")}
                        } else if(profile!=null)Small("目录地址无法安全分享。",Copper)
                    }
                    Small("不含文件、备注、书签、阅读进度或书源登录信息。",lines=3)
                }
                BookToolTab.PROFILE -> {
                    LaunchedEffect(source,v.id){if(profile==null)fetch()}
                    val hit=profile?.hit
                    Small("只读取书源详情，不改目录和进度。确认后可继续编辑再保存。",Tide,lines=3)
                    if(hit!=null) {
                        Strong(hit.title,21,lines=4)
                        Small(hit.author.ifBlank {"作者未提供"})
                        if(hit.latest.isNotBlank())Small(hit.latest,Tide)
                        Text(hit.info.ifBlank {"未提供简介，将保留当前简介。"},color=Print)
                        Button({close();useProfile(hit)}) { Text("带入编辑页") }
                    }
                    TextButton({fetch()},enabled=!busy && available){Text("重新读取")}
                }
                BookToolTab.VALUES -> if(source!=null) {
                    var global by remember(source) {mutableStateOf("")}
                    var book by remember(source,v.id) {mutableStateOf("")}
                    var loaded by remember(source,v.id) {mutableStateOf(false)}
                    LaunchedEffect(source,v.id){runTask {
                        val vars=withContext(Dispatchers.IO) { RuleVariables.load(c,source,v.id) }
                        global=vars.source;book=vars.book;loaded=true
                    }}
                    Strong(source.name,18)
                    Small("仅填规则说明要求的非敏感数据。规则脚本可以读取这些值并拼接到请求中，切勿填写密码、令牌或 Cookie。",Copper,lines=6)
                    OutlinedTextField(global,{global=it.take(8192)},Modifier.fillMaxWidth(),
                        label={Text("来源变量 · 该来源下所有书")},minLines=2,maxLines=6,enabled=loaded && !busy)
                    OutlinedTextField(book,{book=it.take(8192)},Modifier.fillMaxWidth(),
                        label={Text("本书变量 · 此书与当前来源")},minLines=2,maxLines=6,enabled=loaded && !busy)
                    Small("支持纯文本或 JSON 对象，每项最多 8 KB。只保存在本机，不随备份或分享传出。规则版本更换后失效，脚本的临时写入仅在当页有效。",lines=6)
                    if(source.needsScript && !RuleAccess.granted(c,source)) Small("未授权脚本。保存变量不会授予权限。",Tide)
                    Row {
                        Button({runTask {
                            withContext(Dispatchers.IO) {
                                val current=Sources.list(c).first {it.id==source.id}
                                require(current.ruleVersion==source.ruleVersion)
                                RuleVariables.save(c,current,v.id,RuleValues(global,book))
                            }
                            notice="已保存在本机"
                        }},enabled=loaded && !busy){Text("保存变量")}
                        TextButton({global="";book=""},enabled=loaded && !busy){Text("清空草稿")}
                    }
                }
            }
        }
    }
}
