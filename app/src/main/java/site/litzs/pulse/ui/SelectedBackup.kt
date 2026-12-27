package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*

internal val BackupItem.explanation: String get() = when (reason) {
    "found" -> if (detail == "marker") "飞牛已有入库文件" else "飞牛已匹配曲目"
    "queued" -> if (detail == "working") "接收端正在写入" else "已在入库队列"
    "deferred" -> "已有待处理任务，等待队列腾出空间"
    "removed" -> "曾经写入，本次扫描未找到原文件"
    "missing" -> "本次扫描未找到"
    "verify" -> if (detail == "written_after_scan") "扫描期间或之后写入，请重新扫描" else "需要先扫描曲库"
    "failed" -> "上次入库失败 · " + when (detail) {
        "unavailable" -> "来源暂不可用"
        "storage" -> "检查飞牛目录和可用空间"
        "invalid" -> "未取得有效音频"
        "timeout" -> "接收端领取超时"
        "engine" -> "下载服务不可用"
        else -> "未收到具体原因"
    }
    else -> musicQualityIssue(detail) ?: when (detail) {
        "ambiguous" -> "多个版本相近，请在歌曲操作里核对飞牛副本"
        "album_mismatch" -> "同名同歌手，专辑不同或缺失，请核对版本"
        "account" -> "请重新核对网易云账号和授权"
        "quality" -> "需手动核对入库音质和下载权限"
        "revoked" -> "飞牛接收端已解绑，请重新配对"
        else -> "需先在入库任务核对"
    }
}

private fun FollowState.blockedReason(): String? = when {
    state == "authorize" -> "请先授权网易云账号。"
    state == "pair" -> "请先在「飞牛自动入库」配对飞牛接收端。"
    !selective -> "音乐服务暂不支持逐首补入。更新服务后再试，原整单核库仍可使用。"
    issue.isNotEmpty() -> syncIssue(issue)
    catalog?.capable != true -> "请在飞牛接收端启用曲库扫描。"
    catalog.busy -> "扫描进行中，完成后请刷新核对。"
    !catalog.online -> "飞牛接收端离线，请连接后刷新核对。"
    !catalog.usable -> "尚无完整、有效的曲库清单，请扫描飞牛后刷新核对。"
    queuePaused -> "入库队列已暂停，请在入库任务中恢复。"
    state == "paused" -> "这张歌单已暂停，请先在「飞牛自动入库」恢复检查。"
    audit?.fill == 0 -> "没有需要补入的歌曲。"
    !mayRepairSelection -> "当前结果不能用于补入，请重新核对。"
    else -> null
}

/** The preview and its one-use proof live only in this sheet, never in saved state. */
@Composable
internal fun SelectedBackup(
    api: AccountLibrary, card: AccountCard, selection: List<Track>?,
    close: () -> Unit, queued: suspend (List<String>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val requested = remember(selection) { selection?.associateBy { it.key } }
    var status by remember { mutableStateOf<FollowState?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var busy by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var onlyMissing by remember { mutableStateOf(false) }

    fun checkLibrary(scan: Boolean = false) {
        if (busy || done) return
        val prior = status
        status = null
        busy = true
        note = ""
        selected = emptySet()
        scope.launch {
            try {
                val state = if (scan) api.follow(card, "scan", prior?.revision) else api.follow(card)
                val result = if (!scan && state.selective && state.revision != null && state.catalog?.busy != true)
                    api.inspectSelection(card, state) else state
                ensureActive()
                status = result
                if (scan) note = "已请求只读扫描。完成后请刷新核对。"
                if (result.mayRepairSelection && requested != null && requested.size <= 100) {
                    selected = result.audit?.items.orEmpty().filter { it.eligible && it.key in requested }
                        .mapTo(linkedSetOf()) { it.key }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note = syncError(e)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) { checkLibrary() }
    val result = status
    val rows = remember(result, requested) {
        result?.audit?.items.orEmpty().filter { requested == null || it.key in requested }
    }
    val shown = remember(rows, onlyMissing, query) {
        rows.filter { (!onlyMissing || it.eligible) &&
            (query.isBlank() || it.name.contains(query, true) || it.artist.contains(query, true)) }
    }
    val choices = remember(rows, selected) { rows.filter { it.key in selected && it.eligible } }
    val canSend = !busy && !done && result?.mayRepairSelection == true &&
        choices.size in 1..100 && choices.size == selected.size
    fun submit() {
        if (!confirming || !canSend || busy || done || result == null) return
        val keys = choices.map { it.key }
        confirming = false
        submitting = true
        busy = true
        status = null
        selected = emptySet()
        note = ""
        scope.launch {
            try {
                val reply = api.repairSelection(card, result, keys)
                ensureActive()
                if (reply.issue.isNotEmpty() || reply.revision == null) {
                    note = reply.blockedReason() ?: "请重新核对歌单。"
                } else {
                    done = true
                    note = "已提交 " + keys.size + " 首。请在入库任务里查看飞牛写入结果。"
                    try {
                        queued(keys)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        note += " 本机跟进未能开启，请手动核对任务。"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note = syncError(e) + " 请先查看入库任务，再重新核对。"
            } finally {
                submitting = false
                busy = false
            }
        }
    }
    LibrarySheet("核对飞牛曲库", { if (!submitting) close() }, card.title, initiallyFull = true) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (submitting) Small("正在核实这次提交的逐首回执…")
        LazyColumn(Modifier.weight(1f).testTag("backup-list"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 10.dp)) {
            item {
                if (note.isNotBlank()) Text(note, color = if (done) Tide else Copper)
                if (!done && !busy) {
                    val catalog = result?.catalog
                    if (catalog != null && catalog.updated > 0L) Small("曲库扫描  " + followTime(catalog.updated))
                    result?.blockedReason()?.let { Text(it, color = Copper) }
                    if (result?.selective == true && catalog?.capable == true && catalog.online && !catalog.busy) {
                        OutlinedButton({ checkLibrary(true) }, Modifier.testTag("backup-scan")) {
                            Text(if (catalog.usable) "重新扫描飞牛" else "扫描飞牛")
                        }
                    }
                    if (requested != null && result?.audit != null && rows.size < requested.size) {
                        Text("有 " + (requested.size - rows.size) + " 首已不在这张歌单中，无法提交。", color = Copper)
                    }
                }
            }
            if (rows.isNotEmpty()) item {
                Strong("核对 " + rows.size + " 首 · 可补项 " + rows.count { it.eligible } + " 首", 17)
                Small("仅同步新增不会自动补齐历史歌曲。这里只提交勾选内容，最多 100 首。", lines = 3)
                if (rows.size > 6) {
                    OutlinedTextField(query, { query = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("筛选曲名或歌手") })
                    TextButton({ onlyMissing = !onlyMissing }) { Text(if (onlyMissing) "显示全部" else "只看可补项") }
                    if (shown.isEmpty()) Small("没有匹配项。已勾选的歌曲会保留。", lines = 2)
                }
            }
            items(shown, key = { it.key }) { item ->
                val on = item.key in selected
                val allowed = item.eligible && result?.mayRepairSelection == true && (on || selected.size < 100)
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp)
                    .toggleable(on, enabled = allowed, role = Role.Checkbox) { checked ->
                        selected = if (checked) selected + item.key else selected - item.key
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(on, onCheckedChange = null, enabled = allowed)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Strong(item.name.ifBlank { "未命名歌曲" }, 16, lines = 2)
                        if (item.artist.isNotBlank()) Small(item.artist, lines = 2)
                        Small(item.explanation, if (allowed) Tide else Quiet, lines = 3)
                    }
                }
            }
        }
        if (done) {
            Button(close, Modifier.fillMaxWidth()) { Text("完成") }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ checkLibrary() }, enabled = !busy) { Text("刷新核对") }
                Spacer(Modifier.width(8.dp))
                Button({ confirming = true }, Modifier.weight(1f).testTag("backup-next"), enabled = canSend) {
                    Text("补入所选 · " + choices.size + " 首")
                }
            }
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("确认补入 " + choices.size + " 首？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("请只提交自有或获授权保存的歌曲。按现有授权交给飞牛，不改变新增歌曲的同步设置。")
                choices.forEach { item ->
                    Text(item.name + if (item.artist.isBlank()) "" else " · " + item.artist)
                    Small(item.explanation, lines = 3)
                }
            }
        },
        confirmButton = { Button(::submit, enabled = canSend) { Text("确认交给飞牛") } },
        dismissButton = { TextButton({ confirming = false }) { Text("返回核对") } },
    )
}
