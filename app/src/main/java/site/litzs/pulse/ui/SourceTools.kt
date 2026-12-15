package site.litzs.pulse.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.File
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.reader.BookFiles.readLimited

internal object BookCode {
    fun encode(raw:String):Bitmap {
        require(raw.toByteArray().size in 1..2000)
        val bits=com.google.zxing.qrcode.QRCodeWriter().encode(raw,BarcodeFormat.QR_CODE,768,768,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8",EncodeHintType.MARGIN to 4))
        return Bitmap.createBitmap(IntArray(bits.width*bits.height) {i->
            if(bits[i%bits.width,i/bits.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        },bits.width,bits.height,Bitmap.Config.ARGB_8888)
    }
    fun decode(b:Bitmap):String {
        require(b.width.toLong()*b.height<=8_000_000) { "图片尺寸过大，请先裁剪到二维码" }
        val pixels=IntArray(b.width*b.height)
        b.getPixels(pixels,0,b.width,0,0,b.width,b.height)
        val bits=RGBLuminanceSource(b.width,b.height,pixels)
        val qr=QRCodeReader().decode(BinaryBitmap(HybridBinarizer(bits)),
            mapOf(DecodeHintType.TRY_HARDER to true,DecodeHintType.CHARACTER_SET to "UTF-8"))
        return accepted(qr.text)
    }
    fun accepted(text:String):String {
        val raw=text.trim()
        require(raw.startsWith("[") || raw.startsWith("{") || runCatching {RuleLinks.parse(raw)}.isSuccess)
        return raw
    }
    fun image(c:Context,u:Uri):String {
        val tmp=File.createTempFile("qr-", ".img",c.cacheDir)
        try {
            tmp.writeBytes(requireNotNull(c.contentResolver.openInputStream(u)).use {it.readLimited(16 shl 20)})
            val image=requireNotNull(BookFiles.bitmap(tmp,2048))
            return try {decode(image)} finally {image.recycle()}
        } finally {tmp.delete()}
    }
}

@Composable
internal fun BookCodeButton(active:Boolean, preview:(String)->Unit,diagnostic:Boolean=false,label:String="书源") {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<String?>(null) }
    var bad by remember { mutableStateOf(false) }
    fun decode(block:()->String) {
        scope.launch {
            try { pending=withContext(Dispatchers.IO){block()} }
            catch(e:CancellationException){throw e}
            catch(_:Exception){bad=true}
        }
    }
    val image=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { u ->
        if(u!=null) decode {BookCode.image(c,u)}
    }
    var scanning by remember { mutableStateOf(false) }
    if(scanning) CodeCamera("扫描"+label,"将二维码放进框内，识别后预览。","这不是可识别的"+label+"二维码。",{scanning=false}) { raw ->
        val accepted=runCatching { BookCode.accepted(raw) }.getOrNull()
        if(accepted!=null) { scanning=false; pending=accepted }
        accepted!=null
    }
    Box {
        TextButton({menu=true},enabled=active){Text("扫码")}
        DropdownMenu(menu,{menu=false}) {
            DropdownMenuItem(text={Text("拍摄二维码")},onClick={menu=false;scanning=true})
            DropdownMenuItem(text={Text("从相册识别")},onClick={menu=false;image.launch("image/*")})
        }
    }
    if(bad) AlertDialog(onDismissRequest={bad=false},title={Text("未读到"+label+"二维码")},
        text={Text("可选择清晰完整的二维码截图，或粘贴订阅地址。")},confirmButton={TextButton({bad=false}){Text("知道了")}})
    pending?.let { text ->
        val address=runCatching {RuleLinks.parse(text)}.getOrNull()
        val key=if(diagnostic) runCatching {org.json.JSONObject(text).field("key").take(100)}.getOrDefault("") else ""
        AlertDialog(onDismissRequest={pending=null},title={Text(if(diagnostic)"调试关键词" else "预览"+label)},
            text={Text(when {
                diagnostic && key.isBlank()->"仅识别包含 key 字段的调试 JSON，不会打开二维码里的网址。"
                diagnostic->"将“"+key+"”填入试搜框，不会自动请求网站。"
                address==null->"二维码内是本地规则，确认后预览。"
                else->"确认后读取 "+address.host+" 的"+label+"清单，不自动访问书站。"
            })},
            confirmButton={TextButton({pending=null;preview(if(diagnostic)key else text)},enabled=!diagnostic || key.isNotBlank()){
                Text(if(diagnostic)"填入关键词" else "读取预览")
            }},
            dismissButton={TextButton({pending=null}){Text("取消")}})
    }
}

@Composable
internal fun ColumnScope.SourceDiagnostic(site:ReadingSource,edit:()->Unit,permissions:(String)->Unit,
    login:()->Unit,open:(ShelfHit)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var word by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ShelfHit>>(emptyList()) }
    var selected by remember { mutableStateOf<ShelfHit?>(null) }
    var toc by remember { mutableStateOf<List<WebChapter>>(emptyList()) }
    var log by remember { mutableStateOf(emptyList<String>()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var extra by remember { mutableStateOf("") }
    var capture by remember {mutableStateOf(false)}
    var preview by remember {mutableStateOf<String?>(null)}
    var events by remember {mutableStateOf(false)}
    var help by remember {mutableStateOf(false)}
    var response by remember { mutableStateOf(emptyMap<String,List<ResponseWindow.Sample>>()) }
    val busy=job!=null
    val allowCapture by rememberUpdatedState(capture)
    if(events)ReadingJournalDesk({events=false},site=site.id)
    if(help)SourceEditorHelp {help=false}
    preview?.let {name->LocalResponse(name,response[name].orEmpty()){preview=null}}
    fun check(label:String,block:suspend ()->String) {
        if(busy)return
        val pendingJob=scope.launch(start=CoroutineStart.LAZY) {
            val start=SystemClock.elapsedRealtime()
            extra=""
            val reader=if(capture)ResponseWindow(site.id) else null
            response=response-label
            try {
                val line=if(reader==null)block() else withContext(reader){block()}
                val elapsed=SystemClock.elapsedRealtime()-start
                SourceTiming.record(c,site,elapsed)
                log=(listOf(label+"  ·  "+elapsed+" ms  ·  "+line)+log).take(10)
            } catch(e:CancellationException){throw e}
            catch(e:Exception) {
                extra=(e as? ExtraOrigin)?.origin.orEmpty()
                val reason=when(e) {
                    is StepApproval -> "此步骤待授权"
                    is ExtraOrigin -> "需确认其他地址"
                    is java.net.SocketTimeoutException -> "连接超时"
                    is java.net.UnknownHostException -> "域名不可达"
                    is javax.net.ssl.SSLException -> "无法建立安全连接"
                    else -> Regex("HTTP [0-9]{3}").find(e.message.orEmpty())?.value ?: "请检查此步规则、权限和登录状态"
                }
                log=(listOf(label+"  ·  "+(SystemClock.elapsedRealtime()-start)+" ms  ·  "+reason)+log).take(10)
            } finally {
                if(reader!=null && allowCapture && isActive){
                    val pages=reader.samples()
                    if(pages.isNotEmpty())response=response+(label to pages)
                }
                reader?.clear()
                job=null
            }
        }
        job=pendingJob
        pendingJob.start()
    }
    val rows=ReadingStep.entries.map { step ->
        val status=step.problem(site).ifBlank {
            when {
                !site.enabled -> "已停用"
                step.scripted(site) -> if(RuleAccess.granted(c,site))"脚本已授权" else "脚本待授权"
                else -> "静态规则"
            }
        }
        step.label+"  ·  "+status
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        Strong(site.name,18)
        Small("本机检查不访问书站。每一步仅在你点按后执行。",lines=3)
        rows.forEach { Small(it,Print) }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({events=true}){Text("书源日志")}
            TextButton(edit,enabled=!busy){Text("修复规则")}
            TextButton({permissions(extra)},enabled=!busy){Text("权限")}
            TextButton(login,enabled=!busy){Text("登录")}
            TextButton({
                val clipboard=c.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("脱敏诊断",(rows+log).joinToString("\n")))
            }) {Text("复制脱敏诊断")}
            TextButton({help=true}){Text("调试帮助")}
        }
        BookSwitch("临时查看响应",capture,"只保留本次主动测试的返回内容。关闭或离开调试页即清空，不随日志导出。"){
            capture=it
            if(!it){response=emptyMap();preview=null}
        }
        if(response.isNotEmpty())Row(Modifier.horizontalScroll(rememberScrollState())) {
            response.keys.forEach {name->TextButton({preview=name}){Text("查看"+name+"响应")}}
        }
        OutlinedTextField(word,{word=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,label={Text("用书名或作者试搜")})
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({
                check("搜索") {
                    results=emptyList();selected=null;toc=emptyList()
                    response=emptyMap()
                    results=Catalog.find(c,site,word.trim()).items
                    ""+results.size+" 条结果"
                }
            },enabled=!busy && word.isNotBlank() && site.enabled){Text("试搜")}
            BookCodeButton(!busy,{word=it},diagnostic=true)
            TextButton({check("详情") {
                val details=WebRules.details(c,site,requireNotNull(selected).url)
                "书名已解析  ·  简介 "+details.hit.info.length+" 字"
            }},enabled=!busy && selected!=null){Text("测试详情")}
            TextButton({check("目录") {
                toc=emptyList()
                response=response-"正文"
                toc=WebRules.chapters(c,site,requireNotNull(selected).url)
                ""+toc.size+" 章"
            }},enabled=!busy && selected!=null) {Text("测试目录")}
            TextButton({check("正文") {
                val part=WebRules.read(c,site,toc.first(),toc.mapTo(hashSetOf()) { it.url })
                if(site.comic) ""+part.images.size+" 张图片" else ""+part.body.length+" 字"
            }},enabled=!busy && toc.isNotEmpty()) {Text("测试首章")}
            if(busy) TextButton({job?.cancel()}) {Text("停止")}
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        log.forEach { Small(it,Tide,lines=3) }
        if(results.isNotEmpty()) {
            Small("选取一项再测目录，或进入书籍详情试读")
            results.take(10).forEach { hit ->
                Row(Modifier.fillMaxWidth().clickable(enabled=!busy){selected=hit;toc=emptyList();response=response.filterKeys {it=="搜索"}}) {
                    RadioButton(hit==selected,null,Modifier.padding(11.dp))
                    Strong(hit.title,15,modifier=Modifier.weight(1f).padding(top=10.dp))
                    TextButton({open(hit)},enabled=!busy){Text("详情")}
                }
            }
        }
        Spacer(Modifier.height(18.dp))
    }
}
