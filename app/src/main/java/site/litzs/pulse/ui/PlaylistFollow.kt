package site.litzs.pulse.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import site.litzs.pulse.data.CLOUD_SCOPE
import site.litzs.pulse.data.AccountCard
import site.litzs.pulse.data.AccountLibrary
import site.litzs.pulse.data.FollowState
import site.litzs.pulse.data.LinkCode
import site.litzs.pulse.data.PulseServiceError

internal fun followTime(seconds: Long) = Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("M 月 d 日 HH:mm"))

internal fun syncIssue(issue: String): String = when (issue) {
    "account" -> "账号没有返回这张歌单，请检查网易云授权和收藏状态。"
    "playlist_size" -> "歌单超过 3000 首，请分成较小的歌单后再试。"
    "incomplete" -> "歌单为空或返回的歌曲不全。待歌曲数量核对一致后，才能同步。"
    else -> "暂时读不到完整歌单，请稍后重试。"
}

internal fun syncError(error: Exception): String = when {
    error is PulseServiceError && error.message.orEmpty().contains("HTTP 404") ->
        "服务器还不支持歌单同步，请更新音乐服务。仍可多选歌曲，手动交给飞牛。"
    error is PulseServiceError -> error.message ?: "暂时无法取得同步状态"
    else -> "没有收到完整结果。请刷新状态，核对操作是否生效。"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaylistFollow(
    api: AccountLibrary, card: AccountCard, chooseHistory: (() -> Unit)? = null,
    chooseBackup: (() -> Unit)? = null, queued: () -> Unit = {},
) {
    if (card.key == null || !api.supportsFollow) return
    key(api, card) {
        val scope = rememberCoroutineScope()
        var info by remember { mutableStateOf<FollowState?>(null) }
        var busy by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf("") }
        var expanded by remember { mutableStateOf(false) }
        var ending by remember { mutableStateOf(false) }
        var confirming by remember { mutableStateOf(false) }
        var startMirror by remember { mutableStateOf<FollowState?>(null) }
        var watching by remember { mutableStateOf(false) }
        var pairCode by remember { mutableStateOf<LinkCode?>(null) }

        // Only an explicit tap may start, resume or end a subscription. The
        // initial effect is read-only, including after a configuration change.
        fun perform(op: String) {
            if (busy) return
            val consent = startMirror
            if (op == "mirror" && (consent == null || consent.revision != info?.revision)) return
            startMirror = null
            val revision = info?.revision
            val proof = if (op == "repair") info?.audit?.proof else null
            confirming = false
            busy = true
            problem = ""
            ending = false
            scope.launch {
                try {
                    val result = if (op == "mirror") api.mirror(card, requireNotNull(consent))
                        else api.follow(card, op, revision, proof)
                    ensureActive()
                    info = result
                    if (op == "mirror") expanded = result.issue.isNotEmpty() || !result.mirroring
                    if (op == "scan" && expanded) watching = true
                    if (op in setOf("mirror", "repair", "check") && result.issue.isEmpty() && result.added > 0) queued()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    info = null
                    problem = syncError(e)
                    if (op == "mirror") expanded = true
                } finally {
                    busy = false
                }
            }
        }
        LaunchedEffect(Unit) { perform("state") }
        // Follow only a scan explicitly requested here. Never let a different
        // account, a new screen or a refresh turn a preview into a write.
        LaunchedEffect(expanded, watching) {
            if (!expanded || !watching) return@LaunchedEffect
            val revision = info?.revision
            try {
                repeat(90) { attempt ->
                    delay(if (attempt < 10) 2500L else 6000L)
                    val latest = api.follow(card)
                    ensureActive()
                    info = latest
                    if (latest.revision != revision) return@LaunchedEffect
                    if (latest.catalog?.busy != true) {
                        if (latest.catalog?.usable == true) perform("inspect")
                        return@LaunchedEffect
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                info = null
                problem = syncError(e)
            } finally {
                watching = false
            }
        }
        val result = info
        val active = result?.state == "active"
        val paused = result?.state == "paused"
        val catalog = result?.catalog
        val modern = result?.mirrorSupported == true && card.scope?.matches(CLOUD_SCOPE) == true
        // Progress reads only. The paired receiver can finish without this screen.
        LaunchedEffect(result?.revision, result?.preparing, busy, expanded) {
            if (result == null || !result.preparing || busy || expanded || !active || result.queuePaused)
                return@LaunchedEffect
            repeat(30) {
                delay(6000)
                val next = try {
                    api.follow(card)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { return@LaunchedEffect }
                ensureActive()
                if (busy || expanded || info?.revision != result.revision) return@LaunchedEffect
                info = next
                if (!next.preparing || next.revision != result.revision) {
                    if (next.mirroring && next.added > 0) queued()
                    return@LaunchedEffect
                }
            }
        }
        val audit = result?.audit
        val canScan = catalog?.capable == true && catalog.online && !catalog.busy
        val canRepair = canScan && catalog?.usable == true && audit != null && audit.fill > 0 &&
            audit.proof.isNotEmpty() && result?.queuePaused == false && !paused
        val label = when {
            busy -> "处理中"
            problem.isNotBlank() -> "重试"
            modern && result?.mirrorBound == false -> "待授权"
            result?.issue?.isNotEmpty() == true -> "检查失败"
            result?.queuePaused == true -> "队列暂停"
            paused -> "已暂停"
            result?.mirroring == true && catalog?.online == false -> "等待飞牛"
            result?.mirroring == true && catalog?.capable == false -> "请启用核库"
            result?.mirroring == true && catalog?.state == "failed" -> "核库失败"
            result?.mirroring == true && (catalog?.truncated == true || (catalog?.skipped ?: 0) > 0) -> "核库不全"
            result?.preparing == true -> "核库中"
            result?.mirroring == true && result.mirrorAudio == false -> "等待交付"
            result?.mirroring == true && result.pending > 0 -> "待处理 " + result.pending
            result?.mirroring == true && result.review > 0 -> "待确认 " + result.review
            result?.mirroring == true -> "已开启"
            modern && active -> "仅新增"
            modern -> "未开启"
            result?.state == "active" && (result.issue.isNotEmpty() || result.pending > 0) -> "待重试"
            result?.catalog?.busy == true -> "扫描中"
            result?.catalog?.usable == true && (result.audit?.fill ?: 0) > 0 -> "有缺歌"
            active -> "跟踪新增"
            result?.state == "pair" -> "待配对"
            result?.state == "authorize" -> "待授权"
            else -> "设置"
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable {
            ending = false
            confirming = false
            if (modern && result != null && result.mirrorBound && result.state == "off" && !result.queuePaused && !busy &&
                result.issue.isEmpty()) startMirror = result
            else {
                expanded = true
                if (!busy) perform("state")
            }
        }.testTag("playlist-follow").heightIn(min = 48.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(Mark.SERVER, if (active) Tide else Quiet, 19.dp)
            Strong("飞牛自动入库", 15, Print, Modifier.weight(1f), lines = 2)
            Strong(label, 14, if (active) Tide else Quiet)
            Glyph(Mark.NEXT, Quiet, 16.dp)
        }

        if (startMirror != null) {
            AlertDialog(onDismissRequest = { startMirror = null },
                title = { Text("开启飞牛自动入库？") },
                text = { Text("补齐「" + card.title + "」里飞牛缺少的歌曲，以后自动保存新歌。仅保存有权下载的内容。") },
                confirmButton = { Button({ perform("mirror") }, enabled = !busy) { Text("补齐并开启") } },
                dismissButton = { TextButton({ startMirror = null }) { Text("取消") } })
        }
        pairCode?.let { code ->
            PairCodeView(code, "飞牛一次性配对码", "填入接收端的 config/pair.txt 并启动项目。绑定成功后可以清空这个文件。") {
                pairCode = null
                perform("state")
            }
        }
        if (expanded && pairCode == null && startMirror == null) AlertDialog(
            onDismissRequest = { expanded = false; watching = false },
            title = { Strong(when {
                ending -> "关闭这张歌单的同步？"
                confirming -> "确认补齐到飞牛？"
                else -> "飞牛自动入库"
            }, 20, lines = 2) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Strong(card.title, 17, Tide, lines = 2)
                    when {
                        ending -> Text("停止检查，保留已入队的任务和飞牛文件。")
                        confirming && result?.audit != null -> {
                            Text("将补入 " + result.audit.fill + " 首有权保存的歌曲。")
                            if (!active) Text("同时开启新增入库。")
                        }
                        busy -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("正在和服务器核对，请稍候。")
                        }
                        problem.isNotBlank() -> Text(problem, color = Copper)
                        result?.state == "pair" -> {
                            Text("请配对飞牛接收端")
                            api.issueNasCode?.let { create ->
                                Text("生成新码会替换旧码。", color = Copper)
                                FilledTonalButton({
                                    if (!busy) {
                                        busy = true
                                        scope.launch {
                                            try {
                                                val code = create()
                                                ensureActive()
                                                if (expanded) pairCode = code
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                problem = syncError(e)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                }) { Text("生成飞牛配对码") }
                            }
                        }
                        result?.state == "authorize" -> Text("请先授权网易云")
                        modern && result != null -> {
                            if (!result.mirrorBound) Text("请重新授权网易云", color = Copper)
                            else if (result.issue.isNotEmpty()) Text(syncIssue(result.issue), color = Copper)
                            if (result.queuePaused) Text("请在入库任务中恢复队列", color = Copper)
                            if (result.mirroring && result.mirrorBound && !result.queuePaused) {
                                Text(when {
                                    paused -> "已暂停"
                                    catalog?.online == false -> "等待飞牛上线"
                                    catalog?.capable == false -> "请在飞牛接收端启用曲库扫描"
                                    catalog?.state == "failed" -> "核库失败，请检查音乐目录"
                                    catalog?.truncated == true || (catalog?.skipped ?: 0) > 0 -> "曲库清单不完整"
                                    result.preparing -> "正在核对飞牛曲库"
                                    result.mirrorAudio == false -> "请检查飞牛接收端与音乐服务的音频交付权限"
                                    result.pending > 0 -> "待入队 " + result.pending + " 首"
                                    result.added > 0 -> "上次入队 " + result.added + " 首"
                                    else -> "上次检查 " + followTime(result.checked)
                                })
                                if (result.review > 0 && chooseBackup != null && result.selective)
                                    TextButton({ expanded = false; chooseBackup() }) {
                                        Text("待确认 " + result.review + " 首")
                                    }
                            }
                            if (active || paused) FlowRow(Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween) {
                                TextButton({ perform(if (paused) "resume" else "pause") }) {
                                    Text(if (paused) "恢复检查" else "暂停检查")
                                }
                                TextButton({ ending = true }) { Text("关闭同步", color = Copper) }
                            }
                        }
                        result != null -> {
                            if (result.issue.isNotEmpty()) Text(syncIssue(result.issue), color = Copper)
                            if (result.queuePaused) Text("入库队列已暂停，请先在入库任务里恢复。", color = Copper)
                            if (!watching && chooseBackup != null && result.selective) {
                                OutlinedButton({
                                    expanded = false
                                    chooseBackup()
                                }, Modifier.fillMaxWidth()) { Text("逐首核对与补入") }
                            }
                            if (result.catalog != null) {
                                BackupCheck(result, watching, ::perform, canRepair)
                                HorizontalDivider()
                            } else {
                                Text("更新音乐服务后可自动补齐历史歌曲", color = Copper)
                            }
                            if (active || paused) {
                                Strong("新增歌曲自动入库", 16, Print)
                                Text("最近检查  " + followTime(result.checked))
                                if (result.pending > 0) Text("待处理 " + result.pending + " 首", color = Copper)
                            }
                            if (canScan && !watching && !result.queuePaused) {
                                if (active) TextButton({ perform("check") }) { Text("只检查新增") }
                                if (result.state == "off") TextButton({ perform("start") }) { Text("仅同步新增歌曲") }
                            }
                            if (!watching && chooseHistory != null) {
                                OutlinedButton({
                                    expanded = false
                                    chooseHistory()
                                }) { Text("选择历史歌曲") }
                            }
                            if (!watching && (active || paused)) {
                                HorizontalDivider()
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    TextButton({ perform(if (paused) "resume" else "pause") }) {
                                        Glyph(if (paused) Mark.PLAY else Mark.PAUSE, Tide, 18.dp)
                                        Spacer(Modifier.width(8.dp))
                                        Text(if (paused) "恢复检查" else "暂停检查", color = Tide)
                                    }
                                    TextButton({ ending = true }) { Text("关闭同步", color = Copper) }
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton({
                    if (ending || confirming) { ending = false; confirming = false }
                    else { expanded = false; watching = false }
                }) {
                    Text(if (ending || confirming) "返回" else "收起")
                }
            },
            confirmButton = {
                when {
                    ending -> TextButton({ perform("stop") }) { Text("确认关闭", color = Copper) }
                    busy || watching -> Unit
                    modern && result != null && result.mirrorBound && !result.mirroring && !result.queuePaused ->
                        Button({ startMirror = result }) { Text("开启自动入库") }
                    modern -> TextButton({ perform("state") }) { Text("刷新状态") }
                    confirming -> Button({ perform("repair") }) {
                        Text(if (active) "确认补齐" else "补齐并同步新增")
                    }
                    canRepair -> Button({ confirming = true }, Modifier.testTag("playlist-repair")) {
                        Text("补齐到飞牛  ·  " + audit?.fill + " 首")
                    }
                    catalog?.busy == true -> TextButton({ perform("state") }) { Text("刷新进度") }
                    canScan -> Button({ perform("scan") }, Modifier.testTag("playlist-scan")) {
                        Text(if (catalog?.usable == true) "重新扫描飞牛" else "扫描飞牛，核对缺歌")
                    }
                    result?.state == "off" && !result.queuePaused -> Button({ perform("start") }) {
                        Text("仅同步新增歌曲")
                    }
                    result?.state == "active" && !result.queuePaused -> Button({ perform("check") }) {
                        Text("只检查新增")
                    }
                    else -> TextButton({ perform("state") }) { Text("刷新状态") }
                }
            },
        )
    }
}

@Composable
private fun BackupCheck(result: FollowState, watching: Boolean, run: (String) -> Unit, canRepair: Boolean) {
    val scan = result.catalog ?: return
    val audit = result.audit
    Strong("整张歌单备份", 17, Print)
    if (!scan.online) Text("飞牛接收端暂未在线，请确认接收端正在运行。", color = Copper)
    if (scan.busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(if (scan.state == "pending") "等待飞牛领取扫描任务" else "已扫描 " + scan.received + " 首")
        return
    }
    if (!scan.online || !scan.capable) TextButton({ run("state") }) { Text("刷新接收端状态") }
    if (scan.updated > 0L) Text("曲库扫描  " + followTime(scan.updated), color = Quiet)
    if (!scan.usable) {
        if (audit != null) {
            Text("共 " + audit.total + " 首  ·  入库中 " + audit.queued + "  ·  失败 " + audit.failed)
        }
        Text(when {
            scan.state == "failed" && scan.detail == "empty" -> "扫描结果意外为空，请检查飞牛挂载目录。已保留上次清单。"
            scan.state == "failed" -> "扫描没有完成，请检查接收端和音乐目录后重新扫描。"
            scan.truncated -> "扫描达到数量上限，暂时无法核对全部文件。"
            scan.skipped > 0 -> "扫描跳过 " + scan.skipped + " 项，请检查文件与目录权限后重新扫描。"
            scan.updated > 0 -> "曲库清单已过期，请重新扫描后补齐。"
            else -> "尚未核对飞牛文件。即使歌单没有新增，历史歌曲也可能缺失。"
        }, color = Copper)
    } else if (audit != null) {
        Strong("共 " + audit.total + " 首  ·  飞牛找到 " + audit.found + " 首", 16, Tide, lines = 2)
        Text("缺少 " + audit.missing + "  ·  入库中 " + audit.queued + "  ·  失败可重试 " + audit.failed)
        if (audit.removed > 0) Text("有旧写入记录，本次未找到文件 " + audit.removed + " 首。", color = Copper)
        if (audit.verify > 0) Text("扫描期间或之后写入 " + audit.verify + " 首，请重新扫描核对。")
        if (audit.deferred > 0) Text("待分批入队 " + audit.deferred + " 首，飞牛在线时会继续。")
        if (audit.manual > 0) Text("需单独处理 " + audit.manual + " 首。请核对录音版本、下载权限、音质或账号。", color = Copper)
        if (audit.examples.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                audit.examples.forEach { Small(it, lines = 2) }
            }
        }
        if (audit.fill > 0) Text("待补齐 " + audit.fill + " 首。入队后仍需等待飞牛写入。", color = Copper)
        if (audit.found == audit.total) Text("本次扫描已匹配整张歌单。", color = Tide)
    }
    if (scan.usable) OutlinedButton({ run("inspect") }, Modifier.fillMaxWidth()) { Text("按本次扫描核对歌单") }
    if (scan.capable) {
        if (canRepair) OutlinedButton({ run("scan") }, Modifier.fillMaxWidth().testTag("playlist-scan")) {
            Text("重新扫描飞牛")
        }
    } else {
        Text("请在飞牛接收端启用曲库扫描，连接后再刷新。")
    }
}
