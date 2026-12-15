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
internal fun ServerMixOrder(api:ShelfRequest,group:SongGroup,initial:List<Track>,close:()->Unit,
                            updated:(SongGroups)->Unit) {
    val scope=rememberCoroutineScope()
    val scroll=rememberLazyListState()
    var deck by remember {mutableStateOf(Deck(initial))}
    var picked by remember {mutableStateOf(emptySet<Long>())}
    var undo by remember {mutableStateOf<Deck?>(null)}
    var copying by remember {mutableStateOf<List<Track>?>(null)}
    var target by remember {mutableIntStateOf(-1)}
    var pos by remember {mutableFloatStateOf(0f)}
    var error by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var discard by remember {mutableStateOf(false)}
    val snapshot=deck
    val dirty=remember(snapshot){snapshot.songs!=initial}
    val chosen=remember(snapshot,picked) {
        if(picked.isEmpty())snapshot.songs else snapshot.songs.filterIndexed {i,_->snapshot.ids[i] in picked}
    }
    fun edit(change:Deck){
        if(busy)return
        undo=deck;deck=change;picked=emptySet();target=-1
    }
    fun up(){if(!busy){if(dirty)discard=true else close()}}
    fun upload() {
        if(busy)return
        busy=true;error=""
        scope.launch {
            try {updated(api.revise(group,initial,snapshot.songs))}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=connectionMessage(e)}
            finally {busy=false}
        }
    }
    LibrarySheet("整理服务器歌单",::up,group.title+" · "+snapshot.songs.size+" 首") {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            FilledTonalButton(::upload,enabled=dirty && !busy){Text("保存")}
            TextButton({picked=if(picked.size==snapshot.songs.size)emptySet() else snapshot.ids.toSet()},enabled=!busy){
                Text(if(picked.isNotEmpty() && picked.size==snapshot.songs.size)"清空选择" else "全选")
            }
            TextButton({edit(Deck(snapshot.songs.filterIndexed {i,_->snapshot.ids[i] !in picked}))},enabled=picked.isNotEmpty() && !busy){
                Text("移除 "+picked.size)
            }
            TextButton({undo?.let {deck=it;undo=null;picked=emptySet()}},enabled=!busy && undo!=null){Text("撤销")}
            TextButton({copying=chosen},enabled=chosen.isNotEmpty()){Text("另存手机歌单")}
        }
        Small("长按序号拖动。保存前不会修改服务器，移除不影响音频原件。",lines=2)
        if(error.isNotBlank())Notice(error,true)
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f),state=scroll,verticalArrangement=Arrangement.spacedBy(6.dp)) {
            itemsIndexed(snapshot.songs,key={i,_->snapshot.ids[i]}) {i,t->
                val id=snapshot.ids[i]
                fun pick(){picked=if(id in picked)picked-id else picked+id}
                Row(Modifier.fillMaxWidth().animateItem().clip(Corners)
                    .background(when {target==i->SoftOrange;id in picked->SoftSea;else->Panel})
                    .clickable(enabled=!busy){pick()}.padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
                    Box(Modifier.size(49.dp).pointerInput(id,snapshot.ids,busy) {
                        detectDragGesturesAfterLongPress(onDragStart={p->
                            pos=(scroll.layoutInfo.visibleItemsInfo.firstOrNull {it.key==id}?.offset?:0)+p.y;target=i
                        },onDragEnd={
                            if(snapshot===deck && target in snapshot.ids.indices && target!=i)edit(snapshot.move(i,target))
                            target=-1
                        },onDragCancel={target=-1}) {change,amount->
                            change.consume()
                            val end=scroll.layoutInfo.viewportEndOffset.coerceAtLeast(0).toFloat()
                            pos=(pos+amount.y).coerceIn(0f,end)
                            val increment=when {pos<65f->-45f;pos>end-65f->45f;else->0f}
                            if(increment!=0f)scope.launch {scroll.scrollBy(increment)}
                            scroll.layoutInfo.visibleItemsInfo.minByOrNull {v->abs(pos-v.offset-v.size/2f)}?.let {target=it.index}
                        }
                    },contentAlignment=Alignment.Center){Small((i+1).toString(),Tide)}
                    Column(Modifier.weight(1f)){Strong(t.name,15);Small(t.artist,lines=1)}
                    if(i>0)TextButton({edit(snapshot.move(i,0))},enabled=!busy){Text("置顶")}
                    Checkbox(id in picked,{pick()},enabled=!busy)
                }
            }
        }
    }
    copying?.let {SaveMix(it,{copying=null})}
    if(discard)AlertDialog(onDismissRequest={discard=false},title={Text("放弃未保存的调整？")},
        confirmButton={TextButton(close){Text("放弃")}},dismissButton={TextButton({discard=false}){Text("继续调整")}})
}
