package site.litzs.pulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun LabelEditor(song:Track,close:()->Unit) {
    val c=LocalContext.current
    var original by remember(song.key) { mutableStateOf<LabelRow?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(song.key) {
        try { original=ListeningLibrary.label(c,song) } catch (e:CancellationException) { throw e } catch(_:Exception) {error=true}
    }
    val row=original
    if (row==null) {
        LibrarySheet("整理歌曲资料",close) {
            if(error)Small("曲库暂时无法读取",Copper) else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    } else key(row.track.key) { DetailsForm(row,close) }
}

@Composable
private fun DetailsForm(row:LabelRow,close:()->Unit) {
    val t=row.track
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var locked by remember {mutableStateOf(row.locked)}
    var fields by remember { mutableStateOf(LabelField.entries.associateWith(t::field)) }
    var matching by remember {mutableStateOf(false)}
    var saving by remember {mutableStateOf(false)}
    var issue by remember {mutableStateOf("")}
    var lookup by remember {mutableStateOf(ReleaseLookup.allowed(c,ReleaseLookup.INFO))}
    var images by remember {mutableStateOf(ReleaseLookup.allowed(c,ReleaseLookup.IMAGES))}
    var release by remember {mutableStateOf(t.pressing.releaseId)}
    var recording by remember {mutableStateOf(t.pressing.recordingId)}
    var proposed by remember {mutableStateOf(false)}
    var preview by remember {mutableStateOf<List<LabelChange>?>(null)}
    var selecting by remember {mutableStateOf<List<ReleaseCandidate>?>(null)}
    var decision by remember {mutableStateOf<ReleaseCandidate?>(null)}
    val list=rememberLazyListState()
    fun run(block:suspend ()->Unit) {
        if(matching || saving)return
        matching=true;issue=""
        scope.launch {
            try {block()}
            catch(e:CancellationException){throw e}
            catch(e:LookupIssue){issue=e.hint}
            catch(_:StreamRestricted){issue="请切回 Wi-Fi 或有线网络再查询"}
            catch(_:LabelConflict){issue="曲库已更新，请重新打开这首歌"}
            catch(_:Exception){issue="未能加载资料，请检查网络、文件或填写内容。原资料已保留。"}
            finally{matching=false;saving=false}
        }
    }
    fun update(field:LabelField,value:String) {
        if(field !in locked)fields=fields+(field to value.take(field.limit))
    }
    fun accept(item: ReleaseCandidate, selected: Set<LabelField>) {
        item.fields().forEach { (key, value) -> if (key in selected) update(key, value) }
        // Borrowing text from a different edition must not silently relink future album lookups.
        if (item.matches(t) && (release.isBlank() || release == item.release)) {
            release = item.release
            recording = item.recording
        }
        proposed=true
        decision=null;selecting=null
        scope.launch {list.animateScrollToItem(0)}
    }
    val coverPick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri->
        if (uri!=null)run {update(LabelField.ART,ReleaseLookup.importImage(c,uri))}
    }
    val draft=t.copy(name=fields.getValue(LabelField.NAME),artist=fields.getValue(LabelField.ARTIST),
        album=fields.getValue(LabelField.ALBUM), pressing=t.pressing.copy(art=fields.getValue(LabelField.ART)))
    LibrarySheet("整理歌曲资料",close,"变更保存在 Litz，锁定的字段不受批量操作影响") {
        LazyColumn(Modifier.weight(1f).testTag("label-editor"),state=list,verticalArrangement=Arrangement.spacedBy(9.dp)) {
            item {
                PanelBox(color=SoftSea,pad=14) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Cover(draft,82.dp)
                        Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
                            Strong(draft.name,19,lines=2)
                            Small(draft.subtitle,lines=2)
                            if(row.source.isNotBlank())Small("上次 · "+row.source,Tide)
                        }
                        LockLabel(LabelField.ART,locked){locked=it}
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        TextButton({coverPick.launch(arrayOf("image/*"))},enabled=LabelField.ART !in locked && !matching){Text("选封面")}
                        if(draft.pressing.art.isNotBlank()) TextButton({update(LabelField.ART,"")},enabled=LabelField.ART !in locked){Text("还原封面")}
                        if(images && release.isNotBlank())TextButton({
                            run { update(LabelField.ART,ReleaseLookup.cover(c,release)) }
                        },enabled=LabelField.ART !in locked && !matching){Text("取发行封面")}
                    }
                }
                val clean=CreditRules.normalize(draft.artist)
                if(clean!=draft.artist && clean.isNotEmpty()) {
                    TextButton({update(LabelField.ARTIST,clean)},enabled=LabelField.ARTIST !in locked) {
                        Text("规范歌手为  "+clean,maxLines=2)
                    }
                }
            }
            items(LabelField.entries.filterNot { it==LabelField.ART },key={it.name}) { field ->
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    OutlinedTextField(fields.getValue(field), { value ->
                        update(field, if(field.limit==4)value.filter(Char::isDigit) else value.filterNot(Char::isISOControl))
                    },Modifier.weight(1f).testTag("label-"+field.name),label={Text(field.title)},singleLine=true,
                        readOnly=field in locked,shape=RoundedCornerShape(16.dp))
                    LockLabel(field,locked){locked=it}
                }
            }
            item {
                PanelBox(color=Paper,pad=15) {
                    Strong("音乐资料库",18)
                    BookSwitch("查询 MusicBrainz",lookup,"点查询时发送所填曲名与歌手，整张匹配使用发行编号。"){
                        lookup=it; ReleaseLookup.allow(c,ReleaseLookup.INFO,it)
                    }
                    BookSwitch("查询发行封面",images,"点取封面时将发行编号交给 Cover Art Archive。"){
                        images=it; ReleaseLookup.allow(c,ReleaseLookup.IMAGES,it)
                    }
                    if(lookup) {
                        FilledTonalButton({run {
                            val result=ReleaseLookup.suggestions(c,t,draft.name,draft.artist)
                            if(result.isEmpty())issue="未找到候选，可修改曲名或歌手后重试" else selecting=result
                        }},Modifier.fillMaxWidth(),enabled=!matching && draft.name.isNotBlank()) {Text("查询录音与发行版本")}
                        if(release.isNotBlank()) {
                            Small("整张补全会在曲库中寻找录音一致的歌曲。仅补空字段，不合并不同版本。",lines=4)
                            TextButton({run {
                                val all=ListeningLibrary.labels(c)
                                val album=ReleaseLookup.album(c,release)
                                val changes=withContext(Dispatchers.Default) {
                                    ReleaseLookup.albumEdits(all,album,draft.pressing.art)
                                }
                                if(changes.isEmpty()) issue="没有唯一匹配且有空缺的同版录音" else preview=changes
                            }},enabled=!matching){Text("预览整张专辑补全")}
                        }
                    }
                }
            }
        }
        if (matching || saving)LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue.isNotBlank()) Small(issue,Copper,lines=4)
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            TextButton({fields=LabelField.entries.associateWith(t::field);locked=row.locked
                release=t.pressing.releaseId;recording=t.pressing.recordingId;proposed=false;issue=""}){Text("还原草稿")}
            Spacer(Modifier.weight(1f))
            Button({
                try {
                    val diff=row.change(fields,locked,origin=if(proposed)"MusicBrainz · 手动确认" else "手动整理",
                        release=release,recording=recording)
                    if(diff==null) issue="没有需要保存的变更" else preview=listOf(diff)
                } catch(_:Exception){issue="曲名不能为空，年份和序号请用数字"}
            },enabled=!matching && draft.name.isNotBlank()){Text("预览修改")}
        }
    }
    selecting?.let { choices ->
        LibrarySheet("选择录音", {selecting=null},"同名版本分开显示，点选后再核对差异") {
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                items(choices) { result ->
                    val mismatch=result.differentVersion(t)
                    PanelBox(color=if(result.matches(t))SoftSea else Paper,pad=14,click={decision=result}) {
                        Strong(result.title,17,lines=2)
                        Small(listOf(result.artist,result.album,result.year).filter { it.isNotBlank() }.joinToString("  ·  "),lines=3)
                        if(result.remark.isNotBlank())Small(result.remark,lines=3)
                        Small((if(result.seconds>0)clockText(result.seconds*1000L)+"  ·  " else "")+
                            when {mismatch->"时长或版本不同";result.matches(t)->"录音匹配";else->"请核对歌手与发行版"},
                            if(mismatch)Copper else Tide)
                    }
                }
            }
        }
    }
    decision?.let { result ->
        CandidateReview(t, result, fields, locked, { decision = null }) { accept(result, it) }
    }
    preview?.let {changes ->
        LabelPreview(changes,{preview=null}) { approved ->
            preview=null
            run {
                saving=true
                ListeningLibrary.applyLabels(c,approved)
                LitzPlayer.refreshLabels(c,approved.map {it.after})
                close()
            }
        }
    }
}

@Composable
private fun LockLabel(field:LabelField,locked:Set<LabelField>,set:(Set<LabelField>)->Unit) {
    val on=field in locked
    TextButton({set(if(on)locked-field else locked+field)},Modifier.testTag("lock-"+field.name)) {
        Text(if(on)"已锁" else "锁定",color=if(on)Tide else Quiet)
    }
}

@Composable
internal fun CandidateReview(track: Track, candidate: ReleaseCandidate, draft: Map<LabelField, String>,
    locked: Set<LabelField>, close: () -> Unit, accept: (Set<LabelField>) -> Unit) {
    val changes = candidate.fields().filter { (key, value) -> value != draft[key].orEmpty().trim() }
    val available = changes.keys - locked
    val empty = available.filterTo(mutableSetOf()) { draft[it].isNullOrBlank() }
    val uncertain = !candidate.matches(track)
    var selection by remember(candidate, draft, locked) {
        mutableStateOf<Set<LabelField>>(if (uncertain) emptySet() else empty)
    }
    LibrarySheet("核对录音资料", close, "MusicBrainz  ·  仅勾选的字段会填入草稿") {
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                PanelBox(color = if (uncertain) SoftOrange else SoftSea, pad = 14) {
                    Strong(candidate.title, 18, lines = 2)
                    Small(listOf(candidate.artist, candidate.album, candidate.remark)
                        .filter(String::isNotBlank).joinToString("  ·  "), lines = 3)
                    fun duration(seconds: Int) = if (seconds > 0) clockText(seconds * 1000L) else "未知"
                    Small("原录音 " + duration(track.duration) + "  /  候选 " + duration(candidate.seconds), Print)
                    Small(when {
                        candidate.differentVersion(track) -> "版本、时长或录音编号不同。只借用文字，保留原录音关联。"
                        uncertain -> "歌手、专辑或时长尚未核实。请逐项选择，不更改录音关联。"
                        else -> "录音匹配。默认仅补空缺，已锁字段会保留。"
                    }, if (uncertain) Copper else Tide, lines = 4)
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    if (!uncertain) {
                        TextButton({ selection = empty }) { Text("只补空缺") }
                        TextButton({ selection = available }) { Text("选择全部差异") }
                    }
                    TextButton({ selection = emptySet() }) { Text("清空选择") }
                }
                if (available.isEmpty()) Small("没有可修改的差异，请检查锁定字段或返回选择其他版本。", lines = 3)
            }
            items(changes.keys.toList(), key = { it.name }) { field ->
                val enabled = field in available
                val checked = field in selection
                fun toggle() { selection = if (checked) selection - field else selection + field }
                Row(Modifier.fillMaxWidth().testTag("candidate-" + field.name).clickable(enabled = enabled) { toggle() }
                    .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Caption(field.title + if (!enabled) "  ·  已锁定" else "")
                        Small(draft[field].orEmpty().ifBlank { "未填" }, lines = 4)
                        Strong(changes.getValue(field), 16, if (checked) Tide else Print, lines = 4)
                    }
                    Checkbox(checked, onCheckedChange = null, enabled = enabled)
                }
                HorizontalDivider(color = Line)
            }
        }
        Button({ accept(selection.intersect(available)) }, Modifier.fillMaxWidth().testTag("candidate-apply"),
            enabled = selection.isNotEmpty()) { Text("填入草稿  ·  " + selection.size + " 项") }
    }
}
