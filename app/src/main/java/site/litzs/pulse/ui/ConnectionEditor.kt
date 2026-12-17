package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun ServicePairing(known: Boolean, onDone: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val repo = remember { SettingsRepository(ctx) }
    val scope = rememberCoroutineScope()
    val fixed = known && ServiceProfile.routes.ready
    var base by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf("") }
    var split by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    if (fixed) Small("已保存服务地址，只需要验证令牌。", lines = 3)
    else {
        Small("在自己的服务器启动 Litz 服务端，复制它给出的 HTTPS 地址与一次性令牌。", lines = 3)
        OutlinedTextField(base, {base = it.take(1024)}, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (split) "监控地址（含路径）" else "服务器地址") },
            placeholder = {Text(if (split) "https://cloud.example.org/pulse" else "https://cloud.example.org")},
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        TextButton(onClick = {split = !split}) {Text(if (split) "使用同一服务器" else "分开设置监控与服务地址")}
        if(split) OutlinedTextField(extra,{extra=it.take(1024)},Modifier.fillMaxWidth(),singleLine=true,
            label={Text("服务地址（含路径）")},placeholder={Text("https://cloud.example.org/pulse-edge")})
    }
    OutlinedTextField(token, { token=it.take(48) }, Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp), singleLine = true,
        label = { Text("一次性令牌") }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
    Small("只连接你信任的服务器。验证后用设备密钥签名。账号密钥和订阅链接仅在你启用相应的服务器代查时发送。", lines=5)
    if (note.isNotEmpty()) Small(note, Copper, lines = 4)
    Button(onClick={
        note=""
        val target = try {
            if (fixed) ServiceProfile.routes else ServiceRoutes.from(base, if (split) extra else "")
        } catch(e: IllegalArgumentException) {
            note = e.message ?: "请检查服务器地址"
            return@Button
        }
        sending=true
        val code = token
        token=""
        scope.launch {
            try {
                if(PhoneIdentity.activate(repo,code,target)) onDone()
                else note="未能绑定，请检查令牌、已绑定手机及系统时间。"
            } catch(e: CancellationException){throw e}
            catch(_: Exception){note="无法连接。请检查 HTTPS 证书、服务地址和网络。"}
            finally{sending=false}
        }
    }, enabled=!sending&&token.isNotBlank()&&(fixed||base.isNotBlank()&&(!split||extra.isNotBlank())), modifier=Modifier.fillMaxWidth()){
        Text(if(sending)"正在连接…" else "验证并绑定")
    }
}

@Composable
internal fun ConnectionEditor(settings: SettingsState, ui: PulseUi) {
    val bound = settings.pairing != null && settings.servicesReady
    val pending = settings.pairing != null && !bound
    val busy by ConnectionRecovery.busy.collectAsState()
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var expanded by remember(bound, pending) { mutableStateOf(!bound && !pending) }
    var message by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var measuring by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf(emptyList<String>()) }
    PanelBox {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)){
            Badge(Mark.CLOUD, Tide, SoftSea)
            Column(Modifier.weight(1f)){
                Strong(if(bound) "已绑定这台手机" else if (pending) "保留了这台手机的绑定" else if (settings.localOnly) "仅本机使用" else "需要补全服务器地址",18)
                Small(if(bound)"设备密钥签名  ·  HTTPS" else if (pending) "正在沿用旧版连接和本地资料" else "阅读和本地资料不需要联网", lines=2)
            }
        }
        Spacer(Modifier.height(8.dp))
        if(bound) {
            Small("设备监控、订阅源和用量服务由服务器提供。换机时需要重新签发令牌。",lines=3)
            Row(verticalAlignment=Alignment.CenterVertically) {
                FilledTonalButton(enabled=!measuring,onClick={
                    scope.launch {
                        measuring=true
                        try { results=PhoneIdentity.diagnostics() }
                        catch (e:CancellationException){throw e}
                        catch (_:Exception){results=listOf("连接暂不可用，请稍后重试")}
                        finally { measuring=false }
                    }
                }){Text(if(measuring)"正在测试…" else "测试连接")}
                TextButton(onClick={show=!show}){Text(if(show)"隐藏地址" else "查看服务地址")}
            }
            results.forEach { result -> Small(result,if("签名通过" in result) Tide else Copper,lines=3) }
            if(show){
                Small("监控　" + ServiceProfile.routes.hub,lines=4)
                Small("服务　" + ServiceProfile.routes.edge,lines=4)
            }
        }
        if (pending) {
            Small("原手机的密钥仍在。连网后将从原监控服务恢复地址和设备名称，无需重新输入令牌。", lines=4)
            TextButton(enabled=!busy, onClick={
                scope.launch {
                    message = if (ConnectionRecovery.restore(SettingsRepository(ctx), manual=true))
                        "已恢复原来的连接" else "暂未取得配置，请检查网络和系统时间。已保留本机资料。"
                }
            }) { Text(if (busy) "正在恢复连接…" else "重新读取原服务配置") }
        }
        if(bound||settings.localOnly) TextButton(onClick={expanded=!expanded;message=""}){
            Text(if(expanded)"收起绑定" else if(bound)"使用新令牌重新绑定" else "连接自己的服务器")
        }
        if(expanded && !pending) ServicePairing(bound){ expanded=false; message="已绑定这台手机" }
        if(message.isNotBlank())Small(message,Tide)
    }
}

@Composable
private fun RouteSwitch(title: String, body: String, checked: Boolean, onChange: (Boolean)->Unit){
    Row(Modifier.fillMaxWidth().padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(10.dp)){
        Column(Modifier.weight(1f)){ Strong(title); Small(body, lines=4) }
        Switch(checked,onChange)
    }
}

@Composable
internal fun RustDeskOptions(s: SettingsState) {
    val ctx=LocalContext.current.applicationContext
    val repo=remember { SettingsRepository(ctx) }
    val scope=rememberCoroutineScope()
    val p=s.pairing
    val local=s.localDesktop
    val initial=p?.rustdesk ?: local?.id.orEmpty()
    var manual by remember(p,local) { mutableStateOf(p==null || initial.isNotEmpty() || p.rustdeskServer.isNotEmpty()) }
    var id by remember(p,local){mutableStateOf(initial)}
    var host by remember(p,local){mutableStateOf(p?.rustdeskServer ?: local?.server.orEmpty())}
    var key by remember(p,local){mutableStateOf(p?.rustdeskKey ?: local?.key.orEmpty())}
    var open by remember {mutableStateOf(false)}
    var text by remember { mutableStateOf("") }
    fun save(enabled:Boolean=s.rustEnabled,relay:Boolean=s.forceRelay,files:Boolean=s.allowFiles,update:Boolean=false){
        scope.launch {
            text=try {
                repo.desktop(enabled,relay,files,if(!update) null else if(manual)id else "",if(manual)host else "",if(manual)key else "")
                if(update) "电脑通道已保存" else ""
            }catch(e:IllegalArgumentException){e.message ?: "请检查设置"}
            catch(e:CancellationException){throw e}
            catch(_: Exception){"未能保存电脑通道"}
        }
    }
    PanelBox {
        RouteSwitch("RustDesk 电脑通道","控制远程桌面、传文件和启动服务。关闭后仍可切换 Bettbox 和采样。",s.rustEnabled){save(enabled=it)}
        if(s.rustEnabled){
            HorizontalDivider(color=Line)
            RouteSwitch("优先使用中继","适用于无法直连的网络。关闭后交给 RustDesk 自行选择。",s.forceRelay){save(relay=it)}
            RouteSwitch("显示文件传输","允许从电脑工具页进入 RustDesk 文件传输。",s.allowFiles){save(files=it)}
            val route=s.desktopRoute
            Small(if(route==null)"尚无远程桌面配置，可手动填写。" else "已获取连接参数　·　ID 末四位 " + route.id.takeLast(4),lines=2)
            TextButton(onClick={open=!open}){Text(if(open)"收起连接参数" else "配置远程桌面")}
            if(open) {
                if (p!=null) RouteSwitch("手动填写","默认沿用服务器提供的 ID、中继地址与公钥。手动设置仅用于远程桌面与传文件。", manual){manual=it}
                if(manual){
                    Small(if (p==null || s.fleet?.desktop==null) "仅填 ID 使用 RustDesk 客户端的服务器配置。自建中继可再填地址和公钥。" else "地址与公钥留空时沿用监控服务器给出的连接参数。",lines=4)
                    OutlinedTextField(id,{id=it.take(18)}, Modifier.fillMaxWidth(),singleLine=true,label={Text("RustDesk ID")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                    OutlinedTextField(host,{host=it.take(260)}, Modifier.fillMaxWidth(),singleLine=true,label={Text("ID 服务器或域名（可选）")})
                    OutlinedTextField(key,{key=it.take(90)}, Modifier.fillMaxWidth(),label={Text("服务器公钥（与地址一起填写）")}, visualTransformation=PasswordVisualTransformation())
                }
                FilledTonalButton(onClick={save(update=true)}){Text(if(manual)"保存连接参数" else "恢复服务器配置")}
            }
            if(text.isNotEmpty())Small(text,Tide,lines=3)
        }
    }
}
