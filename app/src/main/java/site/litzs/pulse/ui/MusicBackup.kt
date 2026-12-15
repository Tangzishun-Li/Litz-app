package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import site.litzs.pulse.data.*


@Composable
internal fun MusicBackup(close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var tab by remember {mutableIntStateOf(0)}
    var password by remember {mutableStateOf("")}
    var repeat by remember {mutableStateOf("")}
    var uri by remember {mutableStateOf<Uri?>(null)}
    var plan by remember {mutableStateOf<VaultPlan?>(null)}
    var busy by remember {mutableStateOf(false)}
    var danger by remember {mutableStateOf(false)}
    var note by remember {mutableStateOf("")}
    val ready= !busy && password.length in 10..256
    fun run(operation:suspend ()->String) {
        if(!ready)return
        busy=true
        danger=false
        note=""
        scope.launch {
            try { note=operation() }
            catch(e:CancellationException) {throw e}
            catch(e:Exception) {
                danger=true
                plan=null
                note=when {
                    e is LabelConflict->"曲库刚刚有变化。请重新选择文件并预览。"
                    tab==0->"导出未完成。请检查保存位置、可用空间和备份大小，保留上一次的备份。"
                    else->"无法合并。请检查口令、文件是否完整，以及曲库是否有变化。"
                }
            } finally {
                if(plan==null){ password="";repeat="";uri=null }
                busy=false
            }
        }
    }
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { path->
        if(path!=null && password==repeat)run {
            val n=MusicVault.save(c,path,password)
            "已加密保存 $n 首歌的资料，请妥善保管口令。"
        }
    }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {path->
        if(path!=null)run {
            uri=path
            plan=MusicVault.inspect(c,path,password)
            ""
        }
    }
    Dialog(onDismissRequest={if(!busy)close()},properties=DialogProperties(usePlatformDefaultWidth=false,
        dismissOnClickOutside=false,securePolicy=SecureFlagPolicy.SecureOn)){
        Column(Modifier.systemBarsPadding().imePadding().padding(14.dp).fillMaxWidth().clip(Corners)
            .background(Panel).padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Row(verticalAlignment=Alignment.CenterVertically){
                Strong("音乐备份",22,modifier=Modifier.weight(1f))
                if(!busy)Tool(Mark.CLOSE,"关闭音乐备份"){close()}
            }
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            else Options(listOf("导出","恢复"),tab){ tab=it;password="";repeat="";uri=null;plan=null;note="" }
            Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                if(note.isNotBlank())Notice(note,danger)
                val p=plan
                if(p==null) {
                    PanelBox(color=SoftSea,pad=15){
                        Strong(if(tab==0)"把整理成果带走" else "先认歌，再合并",18,Tide)
                        Small(if(tab==0)"包含手机歌单与置顶、喜欢、收藏的专辑和歌手、歌曲修订、手选封面、个人歌词和校准。"
                        else "请先扫描手机文件夹或连接原来的曲库。只补缺项，重名歌单另存，版本或来源不明时跳过整张歌单。",lines=6)
                    }
                    Small("不含音频、播放队列、收听历史、登录信息或服务器地址。加密包最多 256 MiB，口令遗失后无法找回。",lines=5)
                    PasswordField(password,"备份口令 · 至少 10 位",!busy){password=it.take(256)}
                    if(tab==0) {
                        PasswordField(repeat,"再输入一次",!busy){repeat=it.take(256)}
                        if(repeat.isNotEmpty() && repeat!=password)Small("两次输入不一致",Copper)
                        Button({create.launch("Litz-Music-"+LocalDate.now()+".litz")},Modifier.fillMaxWidth(),
                            enabled=ready && repeat==password){Text("保存加密文件")}
                    } else Button({pick.launch(arrayOf("*/*"))},Modifier.fillMaxWidth(),enabled=ready){Text("选择文件并预览")}
                } else {
                    PanelBox(color=SoftSea,pad=15){
                        Strong("已找到 ${p.matched} / ${p.total} 首",21,Tide)
                        Small("新增 ${p.mixes.size} 张歌单 · ${p.likes.size} 首喜欢 · ${p.marks.size} 项收藏",lines=3)
                        Small("恢复 ${p.edits.size} 份歌曲资料 · ${p.words.size} 份歌词和校准",lines=3)
                    }
                    if(p.conflicts>0)Small("已有 ${p.conflicts} 份不同的本机修订，继续保留本机内容。",Copper,lines=3)
                    if(p.missingMixes>0)Small("${p.missingMixes} 张歌单仍有歌曲无法确认。补齐曲库后可重新恢复。",Copper,lines=3)
                    p.mixes.take(10).forEach { Small(it.title+"  ·  "+it.keys.size+" 首",lines=2) }
                    if(p.mixes.size>10)Small("另有 ${p.mixes.size-10} 张歌单")
                    if(p.count==0)Notice("没有可新增的内容")
                    else Button({run {
                        MusicVault.restore(c,requireNotNull(uri),password,p)
                        plan=null
                        if(p.edits.isNotEmpty())LitzPlayer.refreshLabels(c,p.edits.map {it.after})
                        "合并完成。已保留原歌单、现有校准和播放位置。"
                    }},Modifier.fillMaxWidth(),enabled=ready){Text("确认合并")}
                    TextButton({plan=null;uri=null},enabled=!busy) {Text("重新选择")}
                }
            }
        }
    }
}
