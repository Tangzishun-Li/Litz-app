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
import android.content.Context
import android.content.Intent
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

@Composable
internal fun SourceEditorHelp(close:()->Unit){
    LibrarySheet("书源使用说明",close,"规则只在你选定的步骤生效") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
            listOf(
                "从已有书源开始" to "文件、粘贴、订阅和扫码都先预览，再选择导入。只保存订阅不会检查书站。搜这批书源会暂时限定范围，固定后才影响下次找书。",
                "调整顺序" to "单击编辑，长按批量选择。可按组、响应或启用状态筛选。手动排列只替换当前列表的位置，移到顶部或底部则针对全部书源。",
                "搜索与发现" to "搜索地址用 {{key}} 代替关键词，用 {{page}} 代替页码。可填 /search?q={{key}}&page={{page}}。发现分类可用 连载::/list。不同书站的结构各不相同。",
                "列表、详情和目录" to "先选列表根节点，再填标题和链接。如 .book 配合 a@text 与 a@href。详情页里就有目录时，目录地址留空。支持 CSS、常用阅读选择器、XPath 和 JSON 路径。",
                "试搜与调试" to "书源菜单里逐步测试搜索、详情、目录与正文。先找到出错步骤，再对照响应和解析结果改字段。授权只作用于当前版本，WebView 登录会话不能随规则分享。",
                "来源变量" to "只放可交给此规则的普通文本或 JSON。脚本可读取该值。不要放密码、Cookie、令牌或订阅链接。变量不随书源分享。",
                "备份与分享" to "复制完整规则只供你自己迁移。对外发送请用导出与分享，预览脱敏后的内容。含私有参数或脚本的规则可能被跳过。",
            ).forEach {(title,help)->
                Strong(title,17,Tide)
                Small(help,Print,lines=8)
                HorizontalDivider(color=Line)
            }
        }
    }
}

@Composable
internal fun SourceVariables(site:ReadingSource,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var value by remember(site){mutableStateOf("")}
    var ready by remember(site){mutableStateOf(false)}
    var writing by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    LaunchedEffect(site){
        try {
            value=withContext(Dispatchers.IO){RuleVariables.load(c,site).source}
            ready=true
        }catch(e:CancellationException){throw e}
        catch(_:Exception){error="本机暂时无法解密变量，旧值未改动"}
    }
    AlertDialog(onDismissRequest=close,properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
        title={Text("来源变量")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Strong(site.name,16,Tide)
                Small("供这条规则下所有书籍使用。允许脚本后它能读取变量，不要填写凭据。修改规则后需重新设置。",lines=5)
                OutlinedTextField(value,{value=it;error=""},minLines=3,maxLines=7,label={Text("普通文本或 JSON")},
                    supportingText={Text(value.toByteArray().size.toString()+" / 8192 字节")},enabled=ready && !writing)
                if(error.isNotEmpty())Small(error,Copper,lines=3)
                TextButton({value=""},enabled=value.isNotBlank() && !writing){Text("清空")}
            }
        },confirmButton={TextButton({
            val draft=value
            writing=true
            scope.launch{
                try {
                    withContext(Dispatchers.IO){
                        synchronized(Sources) {
                            require(Sources.list(c).firstOrNull {it.id==site.id}?.ruleVersion==site.ruleVersion)
                            RuleVariables.save(c,site,"",RuleValues(draft))
                        }
                    }
                    close()
                } catch(e:CancellationException){throw e}
                catch(_:Exception){error="请检查变量总量、书源版本和设备锁定状态"}
                finally{writing=false}
            }
        },enabled=ready && !writing && value.toByteArray().size<=8192){Text("保存变量")}},
        dismissButton={TextButton(close){Text("取消")}})
}

private fun copyRule(c:Context,text:String,sensitive:Boolean) {
    val clip=ClipData.newPlainText(if(sensitive)"个人规则" else "分享书源",text)
    if(sensitive)clip.description.extras=android.os.PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE",true)
    }
    requireNotNull(c.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
}

@Composable
internal fun SourceCopy(copy:String,close:()->Unit) {
    val c=LocalContext.current
    var failure by remember {mutableStateOf(false)}
    AlertDialog(onDismissRequest=close,title={Text("仅复制到自己的剪贴板？")},text={
        Text(if(failure)"系统未能写入剪贴板" else
            "完整规则可能包含站点参数、自定义请求头与脚本。不会附加 Litz 保管的登录会话和变量。剪贴板历史、输入法和设备同步可能保留内容，对外分享请使用脱敏导出。")
    },confirmButton={TextButton({
        runCatching {copyRule(c,copy,true)}.onSuccess {close()}.onFailure {failure=true}
    }){Text("复制完整规则")}},dismissButton={TextButton(close){Text("取消")}})
}

@Composable
internal fun SourceShareRow(file:SourcePackage,onError:(String)->Unit) {
    val c=LocalContext.current
    val compact by produceState<String?>(null,file){
        value=withContext(Dispatchers.Default){
            if(file.data.length>256*1024)"" else runCatching {org.json.JSONArray(file.data).toString()}.getOrDefault("")
        }
    }
    val raw=compact?:return
    val bytes=remember(raw){raw.toByteArray().size}
    var qr by remember(file) {mutableStateOf(false)}
    if(bytes !in 1..131072){Small("内容较长，请保存 JSON 文件分享。");return}
    Row(Modifier.horizontalScroll(rememberScrollState())){
        TextButton({runCatching {copyRule(c,raw,false)}.onFailure {onError("剪贴板写入失败")}}){Text("复制脱敏文本")}
        TextButton({
            val action=Intent(Intent.ACTION_SEND).apply {type="text/plain";putExtra(Intent.EXTRA_TEXT,raw)}
            runCatching { c.startActivity(Intent.createChooser(action,"分享清理后的书源")) }
                .onFailure {onError("无法打开分享面板，请尝试保存文件")}
        }){Text("分享文本")}
        if(bytes<=2000)TextButton({qr=true}){Text("显示二维码")}
    }
    if(bytes>2000)Small("超过单张二维码的容量，可少选几条或分享文本。")
    if(qr) {
        val image by produceState<android.graphics.Bitmap?>(null,raw){
            value=withContext(Dispatchers.Default){runCatching {BookCode.encode(raw)}.getOrNull()}
        }
        AlertDialog(onDismissRequest={qr=false},title={Text("扫码导入书源")},text={
            Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
                image?.let {Image(it.asImageBitmap(),"脱敏书源二维码",Modifier.fillMaxWidth().aspectRatio(1f),filterQuality=FilterQuality.None)}
                Small("此码含 "+file.accepted+" 条脱敏规则，扫码一端可先核对再导入。",lines=3)
            }
        },confirmButton={TextButton({qr=false}){Text("关闭")}})
    }
}
