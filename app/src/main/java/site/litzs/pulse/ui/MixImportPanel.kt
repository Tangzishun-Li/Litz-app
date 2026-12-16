package site.litzs.pulse.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import android.net.Uri

@Composable
internal fun MixImportPanel(uri: Uri, close: () -> Unit, open: (Mix) -> Unit) {
    val c = LocalContext.current
    var preview by remember(uri) { mutableStateOf<MixImport?>(null) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var choice by remember { mutableIntStateOf(-1) }
    var picks by remember { mutableStateOf<Map<Int, Track>>(emptyMap()) }
    LaunchedEffect(uri) {
        try {
            preview = withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                val text = requireNotNull(c.contentResolver.openInputStream(uri)).use { PlaylistImport.read(it) }
                PlaylistImport.preview(text, ListeningLibrary.catalog(c).map { it.track })
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LibrarySheet("导入歌单", close, "匹配已收录的音乐，保留重复项与原顺序") {
        val plan = preview
        if (failed) Notice("无法打开歌单。请选择 4 MB 以内的 UTF-8 M3U 或 M3U8 文件，最多 20,000 首。", true)
        else if (plan == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val ready = plan.matches + picks.size
            Strong("可导入 " + ready + " / " + plan.lines.size + " 首", 20)
            Small("待选择 " + (plan.ambiguous - picks.size) + "  ·  未找到 " + plan.missing +
                "  ·  未匹配的条目会跳过，文件中的地址不会被访问。", lines = 3)
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(plan.lines) { index, item ->
                    val chosen = item.candidates.singleOrNull() ?: picks[index]
                    Row(Modifier.fillMaxWidth().clickable(enabled = item.candidates.size > 1) { choice = index }
                        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Small((index + 1).toString(), modifier = Modifier.width(42.dp))
                        Column(Modifier.weight(1f)) {
                            Strong(chosen?.name ?: item.title)
                            Small(chosen?.subtitle ?: if (item.candidates.isEmpty()) "未收录" else "有多个版本", lines = 1)
                        }
                        if (item.candidates.size > 1) Small(if (chosen == null) "选择版本" else "更改", Tide)
                    }
                }
            }
            Button({ saving = true }, enabled = ready > 0, modifier = Modifier.fillMaxWidth()) {
                Text("保存匹配的 " + ready + " 首")
            }
            if (saving) SaveMix(remember(plan, picks) { plan.resolve(picks) }, { saving = false }) { mix ->
                close(); open(mix)
            }
            if (choice in plan.lines.indices) {
                val selected = choice
                LibrarySheet("选择曲目版本", { choice = -1 }) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(plan.lines[selected].candidates) { t ->
                            Column(Modifier.fillMaxWidth().clickable { picks = picks + (selected to t); choice = -1 }
                                .padding(vertical = 10.dp)) {
                                Strong(t.name)
                                Small(t.subtitle + "  ·  " + t.length, lines = 3)
                            }
                        }
                    }
                    TextButton({ picks = picks - selected; choice = -1 }) { Text("跳过这一项") }
                }
            }
        }
    }
}

@Composable
internal fun AddFromCatalog(room: Int, close: () -> Unit, add: (List<Track>) -> Unit) {
    val c = LocalContext.current
    var term by rememberSaveable { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<Map<String, Track>>(emptyMap()) }
    val records by produceState<List<Track>?>(null, term) {
        val q = term
        if (q.isNotEmpty()) delay(130)
        try {
            value = withContext(Dispatchers.IO) {
                ListeningLibrary.entries(c, MusicView.ALL, q).map { it.track }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { issue = "无法读取曲库，请重新打开" }
    }
    LibrarySheet("添加歌曲", close, "按勾选顺序追加，可再次添加已在歌单中的歌曲") {
        OutlinedTextField(term, { term = it.take(72) }, Modifier.fillMaxWidth().testTag("add-song-filter"),
            placeholder = { Text("查找已收录的音乐") }, singleLine = true, shape = Corners)
        val songs = records
        when {
            issue.isNotEmpty() -> Small(issue, Copper)
            songs == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            songs.isEmpty() -> Small(if (term.isBlank()) "曲库为空。听过的歌曲会自动收录，也可在音乐管理中导入。" else "没有匹配的歌曲")
        }
        LazyColumn(Modifier.weight(1f).testTag("songs-to-add")) {
            items(songs.orEmpty(), key = { it.key }) { t ->
                val checked = t.key in chosen
                val allowed = checked || chosen.size < room
                fun toggle() {
                    if (!allowed) return
                    chosen = LinkedHashMap(chosen).apply { if (checked) remove(t.key) else put(t.key,t) }
                }
                Row(Modifier.fillMaxWidth().clip(Corners).clickable(enabled = allowed) { toggle() }
                    .padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Cover(t, 44.dp)
                    Column(Modifier.weight(1f)) { Strong(t.name); Small(t.subtitle, lines = 1) }
                    Checkbox(checked, { toggle() }, enabled = allowed)
                }
            }
        }
        Button({ add(chosen.values.toList()) }, enabled = chosen.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) { Text("添加 " + chosen.size + " 首") }
    }
}
