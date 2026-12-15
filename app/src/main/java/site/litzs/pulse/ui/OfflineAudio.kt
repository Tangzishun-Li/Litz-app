package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun OfflineButton(tracks:List<Track>,compact:Boolean=false) {
    if (tracks.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    if(compact) IconButton({open=true}) {Glyph(Mark.FOLDER,Tide,20.dp,"管理离线副本")}
    else TextButton({open=true}){Text("离线管理")}
    if(open)OfflinePanel(tracks){open=false}
}

private data class LocalFile(val track:Track,val bytes:Long) {
    val saved get()=bytes>0
}

@Composable
internal fun OfflinePanel(input:List<Track>?,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<LocalFile>?>(null) }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var all by remember {mutableStateOf(false)}
    var search by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<List<Track>?>(null) }
    var failures by remember { mutableStateOf(mapOf<String,String>()) }
    var revision by remember { mutableIntStateOf(0) }
    var skipped by remember {mutableIntStateOf(0)}
    var free by remember {mutableLongStateOf(0)}
    var stop by remember { mutableStateOf(false) }
    LaunchedEffect(revision) {
        try {
            val (values,excluded)=withContext(Dispatchers.IO) {
                val src=(input ?: ListeningLibrary.entries(c,MusicView.COPIED).map {it.track}).distinctBy {it.key}
                val available=src.filter {it.song && (it.phoneAudio || it.onNas)}
                available.map {ensureActive();LocalFile(it,PhoneAudio.offline(c,it).length())} to (src.size-available.size)
            }
            rows=values;skipped=excluded
            free=PhoneAudio.space(c).free
        } catch(e:CancellationException){throw e} catch(_:Exception){progress="暂时读不到手机存储"}
    }
    val entries=rows.orEmpty()
    val shown=remember(entries,search) {
        entries.filter { search.isBlank() || (it.track.name+it.track.subtitle).contains(search,true) }
    }
    val selected=remember(shown,picked,all){shown.filter {all || it.track.key in picked}}
    val todo=remember(selected){selected.filterNot {it.saved}.map {it.track}}
    val owned=remember(selected){selected.filter {it.saved}.map {it.track}}
    fun exit() { if(busy)stop=true else close() }
    fun work(tracks:List<Track>,remove:Boolean) {
        if (busy || tracks.isEmpty())return
        busy=true
        failures=emptyMap()
        job=scope.launch {
            var complete=0
            try {
                tracks.forEachIndexed {i,t->
                    ensureActive()
                    if (!Part.MUSIC.enabled(c)) throw CancellationException()
                    val title="${i+1} / ${tracks.size}  ·  ${t.name}"
                    progress=title
                    try {
                        if(remove)PhoneAudio.clear(c,t) else PhoneAudio.save(c,t){ progress=title+"  ·  "+audioBytes(it) }
                        complete++
                    } catch(e:CancellationException){throw e}
                    catch(e:Exception) {
                        val text=when(e) {
                            is StreamRestricted->"需要 Wi-Fi"
                            is NasError->e.hint
                            is SecurityException->"请重新授权"
                            else->"请检查空间、来源与网络"
                        }
                        failures=failures+(t.key to text)
                        if(e is StreamRestricted)throw CancellationException("Wi-Fi required")
                    }
                }
                progress="完成 "+complete+" 首"+if(failures.isEmpty())"" else "  ·  失败 "+failures.size+" 首"
            } catch(e:CancellationException) { progress="已停止  ·  完成 $complete 首";throw e }
            finally {
                all=false
                picked=failures.keys
                revision++
                busy=false
            }
        }
    }
    LibrarySheet("离线歌曲",::exit,"仅处理手机副本，原文件和歌单保持不变") {
        PanelBox(color=SoftSea,pad=14) {
            Strong(if(rows==null)"读取中…" else "${entries.count { it.saved }} 首已保存  ·  "+audioBytes(entries.sumOf { it.bytes }),17,Tide)
            Small("可用 "+audioBytes(free)+"  ·  重复曲目只保存一份"+if(skipped==0)"" else "  ·  排除 $skipped 首在线试听",lines=3)
            if(progress.isNotBlank())Small(progress,Print,lines=3)
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if(entries.size>7)OutlinedTextField(search,{search=it.take(80);all=false;picked=emptySet()},
            Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,placeholder={Text("筛选歌名、专辑、歌手")})
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            TextButton({all=!all;picked=emptySet()},enabled=!busy && shown.isNotEmpty()){Text(if(all)"取消全选" else "全选")}
            Small("已选 ${selected.size} 首",modifier=Modifier.weight(1f))
            if(busy)TextButton({job?.cancel()}){Text("停止")}
            else if(failures.isNotEmpty())TextButton({picked=failures.keys;all=false}){Text("选择失败项")}
        }
        LazyColumn(Modifier.weight(1f).testTag("offline-list"),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(rows!=null && shown.isEmpty())item { Small("还没有可管理的歌曲。可以从专辑或歌单保存个人音频。",lines=3) }
            items(shown,key={it.track.key}) { value ->
                val t=value.track
                val selectedHere=all || t.key in picked
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(Paper)
                    .clickable(enabled=!busy) {
                        val previous=if(all)shown.map {it.track.key}.toSet() else picked
                        all=false
                        picked=if(selectedHere)previous-t.key else previous+t.key
                    }.padding(9.dp),verticalAlignment=Alignment.CenterVertically) {
                    Cover(t,43.dp)
                    Column(Modifier.weight(1f).padding(horizontal=10.dp)) {
                        Strong(t.name)
                        Small(failures[t.key] ?: if(value.saved)"已离线  ·  "+audioBytes(value.bytes)
                            else t.provider+"  ·  "+(if(t.bytes>0)audioBytes(t.bytes) else t.length),if(t.key in failures)Copper else Quiet)
                    }
                    Checkbox(selectedHere,null)
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            TextButton({confirm=owned},enabled=owned.isNotEmpty() && !busy) {Text("清除副本 ${owned.size}")}
            Button({work(todo,false)},Modifier.weight(1f),enabled=todo.isNotEmpty() && !busy) {Text("保存到手机 ${todo.size}")}
        }
    }
    confirm?.let { list ->
        AlertDialog(onDismissRequest={confirm=null},title={Text("清除 ${list.size} 首离线副本？")},
            text={Text("下次播放需要访问原音频或飞牛。手机原件和 NAS 文件会保留。")},
            confirmButton={TextButton({confirm=null;work(list,true)}){Text("清除副本")}},
            dismissButton={TextButton({confirm=null}){Text("取消")}})
    }
    if(stop)AlertDialog(onDismissRequest={stop=false},title={Text("停止处理并离开？")},
        text={Text("已完成的歌曲会保留，未完成的歌曲可稍后再选。")},
        confirmButton={TextButton({job?.cancel();close()}){Text("停止并离开")}},
        dismissButton={TextButton({stop=false}){Text("继续处理")}})
}
