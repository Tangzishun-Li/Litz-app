package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

private enum class Missing(val title:String) {
    ALL("全部"), COVER("缺封面"), ARTIST("歌手待整理"), ALBUM("缺专辑"), WORDS("未找到歌词"), EDITED("修订过");
    fun accept(row:LabelRow) = with(row.track) {
        when(this@Missing) {
            ALL -> true
            COVER -> !hasCover
            ARTIST -> artist.isBlank() || CreditRules.normalize(artist)!=artist
            ALBUM -> album.isBlank()
            WORDS -> !row.sidecar
            EDITED -> row.changed>0
        }
    }
}

@Composable
internal fun LabelStudio(close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val rev by ListeningLibrary.catalogRevision.collectAsState()
    val words by SongLyrics.revision.collectAsState()
    var list by remember { mutableStateOf<List<LabelRow>?>(null) }
    var history by remember { mutableStateOf<List<LabelBatch>>(emptyList()) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var preview by remember { mutableStateOf<List<LabelChange>?>(null) }
    var edit by remember { mutableStateOf<Track?>(null) }
    var batch by remember { mutableStateOf(false) }
    var backup by remember { mutableStateOf(false) }
    var undo by remember { mutableStateOf(false) }
    var needle by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(Missing.ALL) }
    var message by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val scroll=rememberLazyListState()
    LaunchedEffect(rev,words) {
        try {
            list=ListeningLibrary.labels(c)
            history=ListeningLibrary.batches(c)
        } catch(e:CancellationException){ throw e }
        catch(_:Exception){message="暂时无法加载曲库，原资料已保留"}
    }
    val rows=list.orEmpty()
    val shown by produceState(listOf<LabelRow>(),rows,needle,filter) {
        if (needle.isNotBlank())delay(160)
        val q=needle.musicKey()
        value=withContext(Dispatchers.IO) {
            rows.filter { item ->
                ensureActive()
                val t=item.track
                filter.accept(item) && (q.isBlank() || "${t.name} ${t.artist} ${t.album}".musicKey().contains(q)) &&
                    (filter!=Missing.WORDS || (!SongLyrics.personal(c,t).exists() && !SongLyrics.prefs(c).getBoolean("no-words:"+t.key,false) &&
                        SongLyrics.embedded.value?.first!=t.key)) &&
                    (filter!=Missing.COVER || !PhoneAudio.cover(c,t).exists())
            }
        }
        if(scroll.firstVisibleItemIndex>0) scroll.scrollToItem(0)
    }
    val chosen=remember(rows,selected){rows.filter { it.track.key in selected }}
    fun runChange(block:suspend ()->Unit) {
        if(working)return
        working=true
        scope.launch {
            try { block() }
            catch(e:CancellationException){throw e}
            catch(_:Exception){ message="资料已变化或无法保存，请重新预览。本批没有部分写入。" }
            finally{working=false}
        }
    }
    fun toggle(key:String) {selected=if(key in selected)selected-key else selected+key}
    LibrarySheet("曲库整理",close,"仅修改 Litz 资料 · 保留最近 50 批操作") {
        LazyColumn(Modifier.weight(1f).testTag("label-list"),state=scroll,verticalArrangement=Arrangement.spacedBy(9.dp)) {
            item {
                PanelBox(color=Navy,pad=17) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Small("唱片档案",Foam)
                            Strong(if(list==null)"整理中…" else "${rows.size} 首录音",25,androidx.compose.ui.graphics.Color.White)
                            Small(if(history.isEmpty())"可单独校对，也能批量补全" else "${history.size} 批可撤销的修改",Cloud)
                        }
                        Box(Modifier.size(87.dp,75.dp),contentAlignment=Alignment.Center) {
                            AlbumPrint(17,Modifier.offset(x=10.dp).rotate(11f).size(65.dp).clip(RoundedCornerShape(8.dp)))
                            AlbumPrint(31,Modifier.offset(x=(-8).dp).rotate(-8f).size(68.dp).clip(RoundedCornerShape(8.dp)))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    TextButton({undo=true},enabled=history.isNotEmpty() && !working) { Text("修订记录") }
                    TextButton({backup=true},enabled=!working) { Text("备份") }
                    Spacer(Modifier.weight(1f))
                    TextButton({selected=if(selected.isEmpty())shown.map { it.track.key }.toSet() else emptySet()},
                        enabled=shown.isNotEmpty() || selected.isNotEmpty()) {Text(if(selected.isEmpty())"全选筛选结果" else "取消选择")}
                }
                OutlinedTextField(needle,{needle=it.take(150)},Modifier.fillMaxWidth(),singleLine=true,
                    placeholder={Text("歌名、歌手或专辑")},leadingIcon={Glyph(Mark.SEARCH,Quiet,20.dp)},shape=RoundedCornerShape(18.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Missing.entries.forEach { item ->
                        FilterChip(filter==item,{filter=item},label={Text(item.title)})
                    }
                }
                if(filter==Missing.WORDS)Small("按已登记的文件、导入副本与当前内嵌歌词筛选。纯音乐已隐藏，未向外部服务逐首查询。",lines=4)
                if(message.isNotBlank())Small(message,Copper,lines=4)
                if(list==null || working)LinearProgressIndicator(Modifier.fillMaxWidth())
                else Small(if(shown.isEmpty())"暂无对应歌曲。可以从音乐页右上角添加本机文件。" else "${shown.size} 首  ·  点按校对，长按多选")
            }
            items(shown,key={it.track.key}) { row ->
                val t=row.track
                val checked=t.key in selected
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp))
                    .background(if(checked) SoftSea else Paper)
                    .combinedClickable(onClick={if(selected.isEmpty()) edit=t else toggle(t.key)},onLongClick={toggle(t.key)})
                    .padding(11.dp),verticalAlignment=Alignment.CenterVertically) {
                    Cover(t,52.dp)
                    Column(Modifier.weight(1f).padding(horizontal=11.dp)) {
                        Strong(t.name)
                        Small(t.subtitle,lines=1)
                        val hint=listOfNotNull(if(row.changed>0)"已修订" else null,
                            if(row.locked.isNotEmpty())"锁定 ${row.locked.size} 项" else null,
                            if(t.album.isBlank())"缺专辑" else null, if(t.artist.isBlank())"缺歌手" else null)
                        if(hint.isNotEmpty())Small(hint.joinToString("  ·  "),Tide,lines=1)
                    }
                    if(selected.isNotEmpty())Checkbox(checked,{toggle(t.key)}) else IconButton({toggle(t.key)}) {
                        Glyph(Mark.ADD,Tide,19.dp,"选择 "+t.name)
                    }
                }
            }
        }
        if(selected.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical=5.dp),
                horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
                TextButton({selected=emptySet()}){Text("清除 ${chosen.size}")}
                FilledTonalButton({batch=true}) {Text("只补空缺")}
                TextButton({
                    runChange {
                        val changes=withContext(Dispatchers.Default) {
                            chosen.mapNotNull { row ->
                                row.change(mapOf(LabelField.ARTIST to CreditRules.normalize(row.track.artist)),origin="歌手分隔符")
                            }
                        }
                        if(changes.isNotEmpty())preview=changes else message="没有需要调整的歌手"
                    }
                }){Text("整理歌手")}
            }
        }
    }
    edit?.let { LabelEditor(it) {edit=null} }
    if(backup) MusicBackup {backup=false}
    if(batch) BatchLabels(chosen,{batch=false}) {changes->batch=false;preview=changes}
    if(undo) LabelHistory(history,{undo=false}) { batchId ->
        undo=false
        runChange {
            ListeningLibrary.undoLabels(c,batchId)
            LitzPlayer.refreshLabels(c)
            message="已恢复这一批修改前的资料"
        }
    }
    preview?.let { changes ->
        LabelPreview(changes,{preview=null}) { approved ->
            preview=null
            runChange {
                ListeningLibrary.applyLabels(c,approved)
                LitzPlayer.refreshLabels(c,approved.map {it.after})
                selected=emptySet()
                message="已修订 ${approved.size} 首，可在修订记录中撤销"
            }
        }
    }
}

@Composable
private fun LabelHistory(rows:List<LabelBatch>,close:()->Unit,undo:(Long)->Unit) {
    val format=remember {DateTimeFormatter.ofPattern("MM-dd  HH:mm").withZone(ZoneId.systemDefault())}
    var confirm by remember {mutableStateOf<LabelBatch?>(null)}
    LibrarySheet("修订记录",close,"从最近一次开始撤销，歌单、喜欢与文件保持不变") {
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            itemsIndexed(rows,key={_,row->row.id}) {i,row->
                PanelBox(color=if(i==0)SoftSea else Paper,pad=14) {
                    Strong(row.source)
                    Small(format.format(Instant.ofEpochMilli(row.at))+"  ·  ${row.count} 首")
                    if(i==0) TextButton({confirm=row}){Text("撤销本批")}
                }
            }
        }
    }
    confirm?.let { row ->
        AlertDialog(onDismissRequest={confirm=null},title={Text("恢复 ${row.count} 首歌的资料？")},
            text={Text("本批字段和锁定状态都会恢复到修改前。")},
            confirmButton={TextButton({undo(row.id)}){Text("恢复资料")}},
            dismissButton={TextButton({confirm=null}){Text("取消")}})
    }
}

@Composable
private fun BatchLabels(rows:List<LabelRow>,close:()->Unit,preview:(List<LabelChange>)->Unit) {
    var fields by remember {mutableStateOf(mapOf<LabelField,String>())}
    val scope=rememberCoroutineScope()
    var empty by remember {mutableStateOf(false)}
    LibrarySheet("批量补全",close,"${rows.size} 首  ·  已填写或锁定的字段会保留") {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            for(field in listOf(LabelField.ARTIST,LabelField.ALBUM,LabelField.CREDIT,LabelField.YEAR,LabelField.DISC)) {
                OutlinedTextField(fields[field].orEmpty(),{ s->
                    val value=if(field.limit==4)s.filter(Char::isDigit) else s
                    fields=fields+(field to value.take(field.limit))
                },Modifier.fillMaxWidth(),label={Text(field.title)},singleLine=true,shape=RoundedCornerShape(16.dp))
            }
            if(empty)Small("没有可以补全的空缺，请检查字段和选择范围。",Copper)
        }
        Button({
            scope.launch {
                val changes=withContext(Dispatchers.Default) { rows.mapNotNull {it.change(fields,fill=true,origin="批量补全")} }
                if(changes.isEmpty())empty=true else preview(changes)
            }
        },Modifier.fillMaxWidth(),enabled=fields.any { it.value.isNotBlank() }){Text("预览差异")}
    }
}

@Composable
internal fun LabelPreview(rows:List<LabelChange>,close:()->Unit,save:(List<LabelChange>)->Unit) {
    var excluded by remember(rows) { mutableStateOf(emptySet<String>()) }
    val count = rows.size - excluded.size
    LibrarySheet("确认修订",close,"已选 $count / ${rows.size} 首 · 只写入本机曲库") {
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            items(rows,key={ it.after.key }) { item ->
                PanelBox(color=Paper,pad=14) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Strong(item.before.track.name, 17, modifier = Modifier.weight(1f))
                        if (rows.size > 1) {
                            val key = item.after.key
                            TextButton({ excluded = if (key in excluded) excluded - key else excluded + key }) {
                                Text(if (key in excluded) "已跳过" else "本次保存")
                            }
                        }
                    }
                    Small(item.source,Tide)
                    for(field in item.fields) {
                        if(field==LabelField.ART) {
                            Row(horizontalArrangement=Arrangement.spacedBy(9.dp),verticalAlignment=Alignment.CenterVertically) {
                                Cover(item.before.track,54.dp); Small("改为");Cover(item.after,54.dp)
                            }
                        } else {
                            Small(field.title,Quiet,Modifier.padding(top=5.dp))
                            Small(item.before.track.field(field).ifBlank {"未填"},lines=4)
                            Strong(item.after.field(field).ifBlank {"清空"},16,Tide,lines=5)
                        }
                    }
                    if(item.before.locked!=item.locks)Small("锁定 · "+item.locks.joinToString("、"){it.title}.ifEmpty { "无" },lines=3)
                }
            }
        }
        Button({ save(rows.filterNot { it.after.key in excluded }) }, Modifier.fillMaxWidth().testTag("apply-labels"),
            enabled = count > 0) { Text("保存 $count 首") }
    }
}
