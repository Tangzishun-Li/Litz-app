package site.litzs.pulse.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.BuildConfig
import site.litzs.pulse.R
import site.litzs.pulse.data.*

internal fun visit(c: Context, url: String) {
    if(!url.startsWith("https://")) return
    runCatching{ c.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url))) }.onFailure{
        android.widget.Toast.makeText(c,"没有可用的浏览器",android.widget.Toast.LENGTH_SHORT).show()
    }
}
@Composable internal fun ProjectGuideLink() {
    val c = LocalContext.current
    TextButton(onClick={visit(c, Releases.GUIDE)}){ Text("查看服务器安装指南") }
}

@Composable internal fun About(open: (Destination)->Unit) {
    val c=LocalContext.current
    val fingerprint=remember { runCatching { Releases.certificate(c) }.getOrDefault("暂无签名信息") }
    var cert by remember { mutableStateOf(false) }
    val licenses=remember{ c.assets.list("licenses").orEmpty().sorted() }
    var license by remember {mutableStateOf<String?>(null)}
    LazyColumn(Modifier.fillMaxSize(), contentPadding=screenPadding,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            PanelBox(color=ColorLitz) {
                Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(12.dp)){
                    Image(painterResource(currentAppMark()),null,Modifier.size(80.dp))
                    Column{
                        Strong("Litz",32,Color.White)
                        Small("Android　"+BuildConfig.VERSION_NAME+"　/　"+BuildConfig.VERSION_CODE, Foam)
                        Small("开发者　Tangzishun-Li",Cloud)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Small("书房、音乐、订阅和自己的服务器，放在同一个工作台。",Color.White, lines=3)
            }
        }
        item {UpdatePanel()}
        item { Shortcut(Mark.GRID, "模块预览", "查看可单独试用的版本", Plum, SoftPlum) { open(Destination.UPDATES) } }
        item { Section("开发与支持") }
        item {Shortcut(Mark.EDIT,"Litz 项目","GitHub · 源码、架构与使用指南"){visit(c,Releases.PROJECT)}}
        item {Shortcut(Mark.NOTE,"反馈问题","提交前请遮盖地址、令牌和个人内容"){visit(c,Releases.PROJECT+"/issues")}}
        item {Shortcut(Mark.SERVER,"部署自己的服务","Docker 与添加主机说明"){visit(c, Releases.GUIDE)}}
        item { Shortcut(Mark.CLOUD,"云端书库指南","同步范围、口令与版本合并") { visit(c, Releases.PROJECT+"/blob/main/docs/library.md") } }
        item { Shortcut(Mark.HEADSET,"飞牛播放指南","家庭直连和服务器中转") { visit(c, Releases.PROJECT+"/blob/main/selfhost/fnos/README.md") } }
        item { Shortcut(Mark.RSS, "RSS 阅读指南", "接续订阅、导入设置和管理离线文章") {
            visit(c, Releases.PROJECT + "/blob/main/docs/rss-reader.md")
        } }
        item { Section("服务与数据") }
        item {
            PanelBox {
                Strong("手机与服务器",17)
                Small("本机保留书库、设置、节点、缓存和设备私钥。手机只向你选择的服务发送请求。监控、FreshRSS、AI 用量及音乐服务可能使用你配置的第三方接口。节点查询可单独选仅手机。",lines=9)
                Spacer(Modifier.height(12.dp))
                Strong("外部连接",17)
                Small("书库、博客、WebDAV 备份连接你填写的站点。上传前在本机加密备份。阅读目录可访问 Gutendex。RustDesk 通过系统打开已安装的客户端。更新会访问 GitHub 与已绑定的服务器。相关服务可以看到网络来源地址。",lines=9)
                Spacer(Modifier.height(12.dp))
                Strong("RSS 阅读",17)
                Small("网关、直连和本地账号各自保存离线文章。远端账号的已读和星标会同步到对应服务。默认自动载入图片并补全短文，公开站点能看到网络地址。可在阅读偏好中关闭。导出的订阅地址可能含有私人令牌。", lines=9)
                Spacer(Modifier.height(12.dp))
                Strong("按需访问",17)
                Small("进程占用只在打开面板或再次采样时查询。云端书库在本机加密后同步。飞牛播放使用你选的音乐服务，直连 HTTP 只适合可信内网。单源提醒和小时统计保存在本机。",lines=8)
                TextButton(onClick={open(Destination.CONNECTION)}) { Text("管理连接") }
            }
        }
        item {
            PanelBox {
                Strong("应用签名与设备证书",17)
                Small("连接验证使用系统信任的 HTTPS 证书。设备私钥由 Android Keystore 管理，与安装包签名相互独立。更新包必须与当前签名相同。",lines=6)
                TextButton(onClick={cert=!cert}){ Text(if(cert)"收起签名" else "查看本机安装包签名") }
                if(cert) SelectionContainer { Column { Small(c.packageName); Small("SHA-256"); Text(fingerprint,style=MaterialTheme.typography.bodySmall) } }
            }
        }
        item{ Section("开源组件与字体") }
        item{ PanelBox {
            Small("阅读模块沿用「阅读」的排版、手势、规则订阅、选择器和搜索定位。EPUB 由 Readium 解析，foliate-js 负责书页显示与原有定位。霞鹜文楷提供常规和中等字重。",lines=5)
            Spacer(Modifier.height(8.dp))
            Small("音频播放与系统媒体控件使用 AndroidX Media3，随机队列移植自 NeriPlayer，YRC 逐字解析改编自 Accompanist Lyrics Core。经用户授权的书源脚本由 AndroidX JavaScriptEngine 隔离处理。",lines=5)
            TextButton(onClick={visit(c,"https://github.com/cwuom/NeriPlayer/tree/8cc96c149bfe2f1a92807c3956fbcf03ae1c6299")}){Text("NeriPlayer · 播放顺序")}
            TextButton(onClick={visit(c,"https://github.com/cwuom/accompanist-lyrics-core/tree/825661a10101b6b17cdcf8f39e0d5a12ff8d21fd")}){Text("Accompanist Lyrics Core · 逐字歌词")}
            TextButton(onClick={visit(c,"https://developer.android.com/media/media3")}){Text("AndroidX Media3 · 音乐播放")}
            TextButton(onClick={visit(c,"https://developer.android.com/develop/ui/views/layout/webapps/jsengine")}){Text("AndroidX JavaScriptEngine · 脚本隔离")}
            TextButton(onClick={visit(c,Releases.PROJECT+"/blob/main/docs/open-source.md")}){Text("代码来源与修改说明")}
            TextButton(onClick={visit(c,"https://github.com/Tangzishun-Li/ReadYou/tree/43bbe0f31ffbb13cd32805f10fd990f13a9e8e53")}){Text("Read You · RSS 阅读")}
            TextButton(onClick={visit(c,"https://github.com/HapeLee/legado-with-MD3")}){Text("阅读 · Legado with MD3")}
            TextButton(onClick={visit(c,"https://github.com/readium/kotlin-toolkit/releases/tag/3.3.0")}){Text("Readium Kotlin · EPUB")}
            TextButton(onClick={visit(c,"https://github.com/johnfactotum/foliate-js")}){Text("foliate-js · 文档显示与定位")}
            TextButton(onClick={visit(c,"https://github.com/lxgw/LxgwWenKai")}){Text("霞鹜文楷")}
            licenses.forEach { name-> TextButton(onClick={license=name}){Text(name.removeSuffix(".txt"))} }
        }}
    }
    license?.let { name ->
        val text = remember(name){c.assets.open("licenses/"+name).bufferedReader().use{it.readText()}}
        AlertDialog(onDismissRequest={license=null},title={Text(name.removeSuffix(".txt"))},text={
            SelectionContainer{Text(text,Modifier.verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)}
        },confirmButton={TextButton(onClick={license=null}){Text("关闭")}})
    }
}

@Composable
internal fun UpdatesPage() {
    val catalog by AppUpdate.previews.collectAsState()
    UpdatesPage(BuildConfig.VERSION_NAME, catalog)
}

@Composable
internal fun UpdatesPage(current: String, catalog: PreviewStatus) {
    val c = LocalContext.current
    val status by AppUpdate.state.collectAsState()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LazyColumn(Modifier.fillMaxSize().testTag("litz-updates"), state = list, contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Heading("应用更新", "当前版本  " + current) }
        item { UpdatePanel() }
        item {
            PreviewDesk(current, catalog, status.fetching || status.checking,
                refresh = { AppUpdate.browse(c) },
                choose = { release ->
                    AppUpdate.choosePreview(c, release)
                    scope.launch { list.animateScrollToItem(0) }
                })
        }
        item { Small("优先用已绑定服务器缓存的安装包，未缓存时尝试 GitHub。查询预览版不影响正式更新提醒。", lines = 5) }
    }
}

@Composable
internal fun UpdatePanel() {
    val c=LocalContext.current
    val settings=remember{ c.getSharedPreferences("litz_updates",0) }
    val auto = remember(dailyUpdates.generation) { settings.getBoolean("check", false) }
    val status by AppUpdate.state.collectAsState()
    val catalog by AppUpdate.previews.collectAsState()
    val r = status.release
    var installError by remember(status.file) { mutableStateOf("") }
    var handingOff by remember { mutableStateOf(false) }
    val installer = rememberCoroutineScope()
    PanelBox {
        Strong(r?.channel?.let { it.title + "预览版" } ?: "正式版",18)
        if(BuildConfig.VERSION_CODE==18) Small(
            if(ServiceProfile.migrated)"本机服务地址已保留。可继续覆盖更新，切勿卸载。"
            else "本机地址还未保存，请先检查连接设置。",Tide,lines=3)
        Small("安装前会校验 SHA-256、包名、版本和签名。更新保留本机数据。",lines=4)
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("每天首次启动时检查正式版", modifier=Modifier.weight(1f))
            Switch(auto, { dailyUpdates.setEnabled(settings, it) })
        }
        if(status.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(status.note.isNotBlank()) Small(status.note,Tide,lines=5)
        if(r != null) {
            val progress = (status.bytes.toDouble() / r.bytes).coerceIn(0.0,1.0).toFloat()
            fun mib(n:Long) = String.format(java.util.Locale.ROOT, "%.1f", n/1048576.0)
            Spacer(Modifier.height(6.dp))
            Strong("Litz " + r.name + "　·　" + mib(r.bytes) + " MiB", lines = 2)
            r.versionCode?.let { code ->
                Small("Android 通用包 · 安装序号 $code · 清单与发布附件已核对。分项授权需要新版服务，旧服务可继续使用原功能。", lines = 6)
            }
            if(status.fetching || (status.file == null && status.bytes > 0L)) {
                if (status.fetching && status.bytes == 0L && !status.connected)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth())
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small(if(status.bytes in 1..1048575) ((status.bytes+1023)/1024).toString()+" KiB / "+mib(r.bytes)+" MiB"
                        else mib(status.bytes)+" / "+mib(r.bytes)+" MiB",Tide)
                    Spacer(Modifier.weight(1f))
                    Strong((status.bytes*100/r.bytes).toString()+"%",15,Tide)
                }
            }
            val file=status.file
            when {
                file != null -> {
                    Small("系统若需要授权，请允许 Litz 安装应用，返回后再点安装。",lines=4)
                    if(installError.isNotBlank()) Small(installError,Copper,lines=4)
                    Button(enabled = !handingOff && !catalog.loading && (r.channel == null || !catalog.unavailable),
                        onClick = {
                            if (!file.isFile) AppUpdate.download(c) else installer.launch {
                                handingOff = true
                                installError = ""
                                try {
                                    Releases.install(c, file, r)
                                } catch (e: CancellationException) { throw e }
                                catch (_: ReleaseMismatch) { installError = "安装包已变化，请重新检查更新。" }
                                catch (_: Exception) { installError = "无法校验安装包或打开系统安装器，请重新检查。" }
                                finally { handingOff = false }
                            }
                        }) { Text(if (handingOff) "正在复核" else "安装更新") }
                }
                status.fetching -> {
                    if(status.bytes < r.bytes) {
                        if (!status.connected) {
                            val waited by produceState(initialValue=0, status.route) {
                                value=0
                                while (true) { delay(1000); value++ }
                            }
                            val next=if (status.canSwitch) "，10 秒未收到数据会自动切换" else ""
                            Small("正在等待数据 · " + waited + " 秒" + next,lines=3)
                        } else Small(if (r.channel == null) "可以离开本页。系统中断后，重新检查更新可继续下载。"
                            else "可以离开本页。系统中断后，重新查询并选择这个预览版可继续下载。", lines = 3)
                        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick={AppUpdate.pause()}){Text("暂停下载")}
                            if(status.canSwitch)TextButton(onClick={AppUpdate.switchRoute()}) { Text("切换线路") }
                        }
                    } else Small("正在校验安装包并保存设置…",Tide)
                }
                else -> Button(onClick={AppUpdate.download(c)}, enabled = !catalog.loading && (r.channel == null || !catalog.unavailable)) {
                    Text(when(status.bytes) {
                        r.bytes -> "校验安装包"
                        0L -> "下载并校验"
                        else -> "继续下载"
                    })
                }
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            FilledTonalButton(enabled=!handingOff && !status.checking && !status.fetching && !catalog.loading,
                onClick={ AppUpdate.check(c) }){ Text("检查更新") }
            TextButton(onClick={visit(c,Releases.PAGE)}){Text("版本记录")}
        }
    }
}

// A request belongs to the exact period in which the switch was on. A quick
// off/on must invalidate it too, without changing manually selected downloads.
internal class DailyUpdateNotice {
    var generation by mutableLongStateOf(0L)
        private set

    @Synchronized fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean("check", enabled).apply()
        generation++
    }

    suspend fun check(
        prefs: SharedPreferences,
        now: Long = System.currentTimeMillis(),
        fetch: suspend () -> String? = { Releases.latest()?.name },
    ): String {
        val started = synchronized(this) {
            if (!prefs.getBoolean("check", false)) return ""
            if (now - prefs.getLong("at", 0) <= 86_400_000L) return prefs.getString("latest", "").orEmpty()
            generation
        }
        val change = try {
            val version = fetch().orEmpty()
            prefs.edit().putLong("at", now).putString("latest", version)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ReleaseBlocked) {
            // A rejected release invalidates the previous hint even on later offline starts.
            prefs.edit().remove("latest").remove("at")
        } catch (_: Exception) {
            null // A transport failure leaves the prior reminder and retry time alone.
        }
        currentCoroutineContext().ensureActive()
        return synchronized(this) {
            if (generation != started || !prefs.getBoolean("check", false)) return@synchronized ""
            change?.apply()
            prefs.getString("latest", "").orEmpty()
        }
    }
}

private val dailyUpdates = DailyUpdateNotice()

@Composable
internal fun UpdateNotice(open:(Destination)->Unit) {
    val c=LocalContext.current
    val prefs=remember{c.getSharedPreferences("litz_updates",0)}
    var next by remember(dailyUpdates.generation) { mutableStateOf("") }
    LaunchedEffect(Unit) { next = dailyUpdates.check(prefs) }
    if(Releases.newer(next) && prefs.getString("seen","")!=next)AlertDialog(
        onDismissRequest={next=""},
        title={Text("Litz $next 已发布")},
        text={Text("打开版本页查看下载与安装选项。应用不会自行安装更新。")},
        confirmButton={TextButton(onClick={next="";open(Destination.UPDATES)}){Text("查看")}},
        dismissButton={TextButton(onClick={prefs.edit().putString("seen",next).apply();next=""}){Text("忽略此版本")}}
    )
}
