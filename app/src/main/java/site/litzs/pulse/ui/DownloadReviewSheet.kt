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


@Composable
internal fun DownloadReviewSheet(song:Track,known:Track?,close:()->Unit,update:(Track?)->Unit,play:(Track)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val receipt = song.state == "done"
    var query by remember {mutableStateOf(song.name.take(72))}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    var choices by remember {mutableStateOf<IndexChoices?>(null)}
    var api by remember {mutableStateOf<NasMusic?>(null)}
    var matched by remember {mutableStateOf(known)}
    var choose by remember {mutableStateOf<Track?>(null)}
    var setup by remember {mutableStateOf(false)}
    fun launch(work:suspend ()->Unit) {
        if(busy)return
        busy=true;error=""
        scope.launch {
            try {work()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=when(e){
                is NasError->e.hint
                is StreamRestricted->"仅允许 Wi-Fi 或有线播放，请切回 Wi-Fi 后核对"
                else->if (receipt) "无法核对飞牛曲库，已保留写入记录。请检查直连或中转配置。"
                    else "无法核对飞牛曲库，请检查直连或中转配置。"
            }}
            finally{busy=false}
        }
    }
    suspend fun check(api:NasMusic,t:Track) {
        if (receipt) DownloadReview.verify(c,api,song,t)
        else DownloadReview.linkExisting(c,api,song,t)
        matched=t;update(t)
    }
    fun search() {
        val keyword=query.trim()
        if(keyword.isEmpty())return
        launch {
            choices=null
            val client=withContext(Dispatchers.IO){NasAccess.browse(c)?.let { NasMusic(it) }}
                ?:throw NasError(if (receipt) "文件已写入。还需连接飞牛播放服务，才能检查曲库索引。"
                    else "先连接飞牛音乐，再查找曲库里的版本。")
            val (served,page)=NasAccess.page(c,client,NasList.SEARCH,0,keyword)
            api=served
            val result=DownloadReview.candidates(song,page)
            choices=result
            if(receipt && result.match!=null && matched==null)check(served,result.match)
        }
    }
    LaunchedEffect(Unit){if(known==null)search()}
    LibrarySheet(if (receipt) "核对飞牛曲库" else "查找飞牛副本", close,
        if (receipt) "按需读取，不会重新派发下载" else "选择已有版本，不会新建入库任务") {
        val verified=matched
        val page=choices
        PanelBox(color=if(verified==null)SoftOrange else SoftSea,pad=14) {
            Strong(song.name,18)
            Small(listOf(song.subtitle, song.length, if (song.bytes > 0) audioBytes(song.bytes) else "")
                .filter { it.isNotBlank() }.joinToString("  ·  "))
            Small(when {
                !receipt && verified != null -> "已关联飞牛副本，音频已核对"
                !receipt && busy -> "正在核对飞牛曲库"
                !receipt -> "选择同一录音后核对并关联"
                verified!=null->"已写入  /  已匹配  /  音频已核对"
                busy->"已写入  /  正在核对索引和音频"
                error.isNotBlank()->"已写入  /  尚未核对"
                page!=null && page.related.isNotEmpty()->"已写入  /  请确认对应的版本"
                else->"已写入  /  等待曲库索引"
            },if(verified==null)Copper else Tide)
            if(verified!=null) {
                Strong(verified.name,16,Tide)
                Small(verified.subtitle+"  ·  "+verified.soundInfo())
                Row {
                    Button({play(verified)},enabled=!busy){Text("从飞牛播放")}
                    TextButton({launch {DownloadReview.detach(c,song);matched=null;update(null)}},enabled=!busy){Text("取消关联")}
                }
            }
        }
        if(error.isNotEmpty())Notice(error,true)
        Row(verticalAlignment=Alignment.CenterVertically) {
            OutlinedTextField(query,{query=it.take(72)},Modifier.weight(1f),shape=Corners,singleLine=true,
                label={Text("飞牛中的歌名")},trailingIcon={Tool(Mark.SEARCH,"重新核对",Tide,SoftSea,::search)})
            TextButton({setup=true},enabled=!busy){Text("连接设置")}
        }
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(page!=null && page.related.isEmpty() && error.isBlank())Small(
            if (receipt) "接收端已写入，Navidrome 还未找到同名歌曲。等它扫描后点搜索重查，也可以修改关键词。"
            else "没有找到同名歌曲。可以修改关键词，或返回歌单选择「交给飞牛」。",lines=4)
        if(page?.more==true)Small("匹配较多，显示前 80 首。可输入更准确的名称。",Copper)
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            items(page?.related.orEmpty(),key={it.key}){t->
                Row(Modifier.fillMaxWidth().clip(Corners).background(Panel).clickable(enabled=!busy){choose=t}
                    .padding(11.dp),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Strong(t.name);Small(t.subtitle);Small(t.soundInfo(),Tide)
                    }
                    Small(if(t.key==verified?.key)"已关联" else "核对此版",Tide)
                }
            }
        }
    }
    if(setup)MusicPreferences {setup=false}
    choose?.let {t->
        AlertDialog(onDismissRequest={choose=null},title={Text("关联这个版本？")},
            text={Column {Strong(t.name);Small(t.subtitle);Small(t.soundInfo())
                Small("曲库中可能有不同录音。仅在本机保存关联，不会改名或移动音频。",lines=4)}},
            confirmButton={TextButton({choose=null;api?.let {a->launch {check(a,t)}}}){Text("核对并关联")}},
            dismissButton={TextButton({choose=null}){Text("取消")}})
    }
}
