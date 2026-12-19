package site.litzs.pulse.ui

import android.annotation.SuppressLint
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.*
import site.litzs.pulse.reader.*

@Composable
internal fun SourceLogin(site:ReadingSource,close:()->Unit) = SourceWebsite(site,null,close)

/** A purchase is always a user interaction at the original site. No payment
 * endpoint or purchase script is invoked by the app. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SourceWebsite(site:ReadingSource,visit:String?,close:()->Unit) {
    val c=LocalContext.current
    val destination=visit ?: SourceSession.startUrl(site)
    val safe=remember(site,destination) { SourceSession.sameSite(site,destination) }
    val supported=remember { SourceSession.supported() }
    var web by remember { mutableStateOf<WebView?>(null) }
    var opening by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val title=if(visit!=null) "前往书站" else if(SourceSession.connected(c,site)) "已连接此书源" else "登录此书源"
    val properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn,usePlatformDefaultWidth=false)
    fun leave() { web?.stopLoading(); close() }
    if (!opening) {
        var headers by remember(site){mutableStateOf(false)}
        val connected=SourceSession.connected(c,site)
        val status by produceState("",site,headers,connected) {
            if(headers && connected && supported) {
                value=try {
                    if(SourceSession.header(c,site,site.url)!=null)"Cookie  ·  已设置，值已隐藏"
                    else "此地址尚无可用 Cookie"
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(_:Exception){"本机无法检查当前会话"}
            } else value=""
        }
        AlertDialog(onDismissRequest=close,properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
            title={Text(title)},text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Strong(site.name)
                    Small(site.host,Tide)
                    when {
                        !safe -> Notice("请给该书源设置有效的 HTTPS 网址后再登录。")
                        !supported -> Notice("系统 WebView 不支持隔离账号。更新系统 WebView 后再登录，仍可匿名找书。")
                        visit!=null -> Small("将打开当前书源的原站页面。阅读权限、费用和订单由该站点管理。Litz 不代为购买，也不会自动确认付费。完成后请回到原章重试。",lines=7)
                    else -> Small("只打开当前网站。登录或验证后点「完成登录」并重试原来的操作。此站会话仅用于同一书源，不随导出和同步传输。",lines=6)
                    }
                    if(visit==null && connected && supported){
                        TextButton({headers=!headers}){Text(if(headers)"收起登录诊断" else "查看登录诊断")}
                        if(headers){
                            Small(status,Tide,lines=3)
                            Small("只检查当前地址已保存的登录头，不联网验证有效期。")
                        }
                    }
                    if(issue.isNotBlank()) Small(issue,Copper,lines=3)
                    if(visit==null && supported && safe) TextButton({
                        SourceSession.clear(c,site);close()
                    }) { Text("清除此站会话",color=Copper) }
                }
            },confirmButton={if(supported && safe) TextButton({opening=true}) {Text("前往 "+site.host)}},
            dismissButton={TextButton(close){Text("取消")}})
        return
    }
    ReturnDialog(onDismissRequest={leave()},properties=properties) {
        Surface(color=Panel,modifier=Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    TextButton({leave()}) {Text("取消")}
                    Small(site.host,Tide,Modifier.weight(1f),lines=1)
                    TextButton({SourceSession.enable(c,site);leave()},enabled=web!=null) {Text(if(visit==null)"完成登录" else "使用本站会话并返回")}
                }
                if(issue.isNotBlank()) Small(issue,Copper,Modifier.padding(10.dp),lines=3)
                AndroidView(modifier=Modifier.fillMaxWidth().weight(1f),factory={ ctx ->
                    WebView(ctx).apply {
                        // No file/content access, Java bridge, third-party cookies, external schemes or windows.
                        try {
                            SourceSession.attach(this,site)
                            settings.allowFileAccess=false
                            settings.allowContentAccess=false
                            settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.domStorageEnabled=true
                            settings.javaScriptCanOpenWindowsAutomatically=false
                            settings.javaScriptEnabled=true
                            webViewClient=object:WebViewClient() {
                                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean {
                                    if (SourceSession.sameSite(site,request.url.toString())) return false
                                    issue="已停止前往其他站点，请使用此站提供的站内登录。"
                                    return true
                                }
                                override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? =
                                    if(SourceSession.sameSite(site,request.url.toString())) null
                                    else WebResourceResponse("text/plain","utf-8",403,"Blocked",emptyMap(),byteArrayOf().inputStream())
                                override fun onPageStarted(view:WebView,url:String,icon:android.graphics.Bitmap?) {
                                    if(!SourceSession.sameSite(site,url)) {view.stopLoading();issue="仅允许此书源的安全网页"}
                                }
                            }
                            web=this
                            loadUrl(destination)
                        } catch(_:Exception) { issue="本机无法创建隔离网页，请更新系统 WebView 后重试。" }
                    }
                },onRelease={it.stopLoading();it.destroy();web=null},update={})
            }
        }
    }
}
