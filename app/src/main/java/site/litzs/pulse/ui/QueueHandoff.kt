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


/** Sync is manual. Remote content is displayed as a preview and never starts a player. */
@Composable
internal fun QueueHandoff(close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val server=PhoneIdentity.EDGE
    val sync=remember(server){LibrarySync(c)}
    val hasMusic by produceState(false) {
        LitzPlayer.state.collect { value=it.track!=null }
    }
    var cloud by remember {mutableStateOf(server.isNotBlank())}
    var archive by remember {mutableStateOf<LibraryState?>(null)}
    var preview by remember {mutableStateOf<QueuePreview?>(null)}
    var password by remember {mutableStateOf("")}
    var repeat by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    var note by remember {mutableStateOf("")}
    var confirm by remember {mutableStateOf("")}
    val valid=password.length in 10..256 && !busy
    val history=archive
    val initial=history?.head.isNullOrEmpty()
    val fmt=remember {java.time.format.DateTimeFormatter.ofPattern("MM 月 dd 日  HH:mm").withZone(ZoneId.systemDefault())}
    fun work(job:suspend ()->Unit) {
        if(busy)return
        busy=true;error="";note=""
        scope.launch {
            try {job()}
            catch(e:CancellationException){throw e}
            catch(e:Exception) {
                if(e is LibraryHttp && e.status==409) {
                    archive=null
                    error="另一端刚刚上传，请重新读取存档再决定"
                } else error=if(cloud)libraryError(e) else "请核对文件、访问权限、剩余空间和口令。原队列未改变"
            }finally{busy=false}
        }
    }
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {uri->
        if(uri!=null)work {
            MusicHandoff.saveFile(c,LitzPlayer.state.value,uri,password)
            note="已导出加密文件，在另一台设备选择「打开文件」"
        }
    }
    val read=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null)work {
            val obj=MusicHandoff.loadFile(c,uri,password)
            preview=MusicHandoff.inspect(c,obj,server.isNotBlank())
        }
    }
    val list=preview
    fun up(){if(list!=null)preview=null else close()}
    LibrarySheet("跨设备续播",::up,if(list==null)"手动传递，不会自动替换" else "先核对，再采用") {
        if(list==null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(13.dp)) {
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    listOf(true,false).forEach {remote ->
                        FilterChip(cloud==remote,{
                            cloud=remote;error="";note="";password="";repeat=""
                        },label={Text(if(remote)"绑定服务器" else "加密文件")},enabled=!busy)
                    }
                }
                PanelBox(color=SoftSea,pad=16) {
                    Strong(if(cloud)"与加密书库共用口令" else "两台手机直接交接",17,Tide)
                    Small(if(cloud)"共用最近五次存档。更新时保留书库和订阅。一个服务器仅允许已登记的手机访问。"
                        else "另一台设备打开这个文件并输入同一口令。请分开传送口令和文件。",lines=5)
                    Small("只传曲名、歌手、专辑、时长、曲目引用、播放顺序、模式和进度，不传音频、路径或登录资料。",lines=4)
                }
                if(cloud && server.isBlank()) {
                    Small("可在连接设置绑定服务器，或用加密文件交接。",Copper)
                }else{
                    if(cloud) {
                        OutlinedButton({work {archive=sync.musicStatus()}},enabled=!busy) {
                            Text(if(history==null)"读取存档列表" else "重新读取存档")
                        }
                        if(history!=null && initial)Small("首次使用，请设置书库口令。遗失口令将无法恢复。",Copper,lines=3)
                    }
                    if(!cloud || history!=null) {
                        PasswordField(password,if(cloud)"书库口令 · 至少 10 个字符" else "文件口令 · 至少 10 个字符",!busy){password=it.take(256)}
                        if(!cloud || initial)PasswordField(repeat,if(cloud)"再次输入" else "仅导出时再次输入",!busy){repeat=it.take(256)}
                    }
                    if(cloud && history!=null) {
                        Button({confirm="write"},enabled=hasMusic && valid && (!initial || repeat==password)) {
                            Text("上传此刻的队列")
                        }
                        history.editions.forEachIndexed {i,edition->
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Strong(fmt.format(Instant.ofEpochSecond(edition.at)),15)
                                    Small(if(i==0)"最新存档" else "历史存档 · "+(i+1))
                                }
                                TextButton({work {
                                    val value=sync.readQueue(password,edition)
                                    preview=MusicHandoff.inspect(c,value,server.isNotBlank())
                                }},enabled=valid){Text("预览队列")}
                            }
                        }
                        if(!initial)TextButton({confirm="clear"},enabled=valid){Text("从最新存档移除队列",color=Copper)}
                    }else if(!cloud) {
                        Row(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                            Button({read.launch(arrayOf("*/*"))},enabled=valid){Text("打开文件")}
                            OutlinedButton({create.launch("Litz-续播.litz")},enabled=valid && hasMusic && password==repeat){Text("导出队列")}
                        }
                    }
                    if(!hasMusic)Small("当前队列为空，可从已有存档接续。")
                }
                if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(error.isNotBlank())Notice(error,true)
                if(note.isNotBlank())Notice(note,false)
                Spacer(Modifier.height(20.dp))
            }
        }else{
            val count=list.entries.size-list.unavailable
            val start=list.entries[list.selected]
            Strong("共 "+list.entries.size+" 首  ·  可尝试 "+count+" 首",18,Tide)
            Small("原曲「"+start.title+"」 "+clockText(list.offset)+"  ·  "+list.mode.label,lines=2)
            Small(if(start.value==null)"原曲不可用，将从下一首可用曲目开头接续。"
                else "保留原进度，需手动播放。在线歌曲最终以服务器可用性为准。",lines=3)
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(list.entries) {i,row->
                    Row(Modifier.fillMaxWidth().padding(vertical=9.dp),verticalAlignment=Alignment.CenterVertically) {
                        Small((i+1).toString().padStart(2,'0'),Quiet,Modifier.widthIn(min=32.dp))
                        Column(Modifier.weight(1f)) {
                            Strong(row.title,15,if(i==list.selected)Tide else Print)
                            Small(row.artist.ifBlank {"未知歌手"})
                        }
                        Small(when {
                            row.value==null->"未匹配 · 跳过"
                            row.kind=="station"->"在线引用"
                            row.kind=="nas"->"飞牛"
                            else->"手机"
                        },if(row.value==null)Copper else Tide)
                    }
                }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                TextButton({preview=null}){Text("保留原队列")}
                Button({
                    LitzPlayer.adopt(c,list.resume())
                    close()
                },enabled=count>0){Text(if(list.unavailable>0)"跳过未匹配项并替换" else "替换队列并暂停")}
            }
        }
    }
    if(confirm.isNotEmpty() && history!=null) {
        val clear=confirm=="clear"
        AlertDialog(onDismissRequest={confirm=""},title={Text(if(clear)"移除队列？" else "将当前队列写入新存档？")},
            text={Text(if(clear)"原手机与历史存档保留。书籍、进度和订阅不受影响。"
                else "新增一次加密存档。超过五次将轮换最早的一份，书籍与订阅会保留到新存档。")},
            confirmButton={TextButton({confirm="";work {
                archive=sync.publishQueue(password,if(clear)null else LitzPlayer.state.value,history.head)
                note=if(clear)"已移除最新存档中的队列" else "队列已存入加密书库"
            }}){Text(if(clear)"移除" else "确认上传")}},
            dismissButton={TextButton({confirm=""}){Text("取消")}})
    }
}
