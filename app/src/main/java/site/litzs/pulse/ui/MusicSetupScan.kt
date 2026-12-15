package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*

@Composable
internal fun MusicSetupButton(enabled: Boolean = true, connected: (NasProfile) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<MusicSetupCode?>(null) }
    if (enabled) {
        Shortcut(Mark.SCAN,"扫码连接飞牛","对准电脑上的 Litz 播放配置码",Tide,SoftSea) { open=true }
    }
    if (open) CodeCamera("扫码连接飞牛","将完整配置码放进框内，点击画面可以对焦。",
        "请使用 Litz 的整张播放配置码。旧版单项码不能直接导入。",{open=false}) { raw ->
        val parsed=MusicSetupCode.decode(raw)
        if(parsed!=null) {
            pending=parsed
            open=false
        }
        parsed!=null
    }
    pending?.let { code ->
        MusicSetupReview(code,close={pending=null},rescan={pending=null;open=true}) {
            pending=null
            connected(it)
        }
    }
}

@Composable
internal fun MusicSetupReview(
    code: MusicSetupCode, close: () -> Unit, rescan: () -> Unit,
    connected: (NasProfile) -> Unit,
) {
    val c = LocalContext.current.applicationContext
    val revision = remember(code) { NasAccess.changes.value }
    val scope = rememberCoroutineScope()
    var include by remember(code) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val both = code.hasBoth
    val enabled = !busy && (code.relayAddress!=null || !code.localHttp || include)
    AlertDialog(
        properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
        onDismissRequest={if(!busy)close()}, containerColor=Panel,
        title={ Strong("确认飞牛连接",21) },
        text={
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Small("已识别"+code.method+"。只连接你认识的服务器，验证通过后更新所选线路。",Print,lines=4)
                code.relayAddress?.let {
                    PanelBox(color=SoftPlum,pad=13) {
                        Strong("服务器中转",15,Plum)
                        Text(it,color=Print)
                    }
                }
                code.homeAddress?.let {
                    PanelBox(color=SoftSea,pad=13) {
                        Strong(if(both)"家庭直连  ·  可选" else "家庭直连",15,Tide)
                        Text(it,color=Print)
                        if (both || code.localHttp) {
                            val note = if(code.localHttp) "HTTP 不加密，仅在可信的家庭网络中启用。" else "请确认两条线路指向同一曲库。"
                            if(!busy) BookSwitch(if(both)"同时保存并自动切换" else "允许家庭 HTTP",include,note) {
                                include=it;error=""
                            } else Small(note,lines=4)
                        }
                    }
                }
                if(both && include) Small("将验证两条线路。任何一条验证失败，原配置都会保留。",lines=3)
                if(error.isNotEmpty()) Notice(error,true)
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton={
            Button(onClick={
                if (!busy) {
                    busy=true;error=""
                    scope.launch {
                        try { connected(code.install(c,include,revision)) }
                        catch(e:CancellationException){ throw e }
                        catch(e:Exception) { error=playbackIssue(e) }
                        finally { busy=false }
                    }
                }
            },enabled=enabled,modifier=Modifier.testTag("music-scan-save")) {
                Text(if(busy)"正在验证" else "验证并保存")
            }
        },
        dismissButton={
            Row {
                TextButton(onClick=close,enabled=!busy){ Text("取消") }
                TextButton(onClick=rescan,enabled=!busy){ Text("重扫") }
            }
        },
    )
}
