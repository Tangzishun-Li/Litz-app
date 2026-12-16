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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import site.litzs.pulse.data.AccountCard
import site.litzs.pulse.data.AccountLibrary
import site.litzs.pulse.data.FollowState
import site.litzs.pulse.data.LinkCode
import site.litzs.pulse.data.PulseServiceError

private fun followTime(seconds: Long) = Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("M 月 d 日 HH:mm"))

private fun syncIssue(issue: String): String = when (issue) {
    "account" -> "账号没有返回这张歌单，请检查网易云授权和收藏状态。"
    "playlist_size" -> "歌单超过 3000 首，请分成较小的歌单后再试。"
    "incomplete" -> "歌单为空或返回的歌曲不全。待歌曲数量核对一致后，才能同步。"
    else -> "暂时读不到完整歌单，请稍后重试。"
}

private fun syncError(error: Exception): String = when {
    error is PulseServiceError && error.message.orEmpty().contains("HTTP 404") ->
        "服务器还不支持歌单同步，请更新音乐服务。仍可多选歌曲，手动交给飞牛。"
    error is PulseServiceError -> error.message ?: "暂时无法取得同步状态"
    else -> "没有收到完整结果。请刷新状态，核对操作是否生效。"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaylistFollow(api: AccountLibrary, card: AccountCard, chooseHistory: (() -> Unit)? = null) {
    if (card.key == null || !api.supportsFollow) return
    key(api, card) {
        val scope = rememberCoroutineScope()
        var info by remember { mutableStateOf<FollowState?>(null) }
        var busy by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf("") }
        var expanded by remember { mutableStateOf(false) }
        var ending by remember { mutableStateOf(false) }
        var pairCode by remember { mutableStateOf<LinkCode?>(null) }

        // Only an explicit tap may start, resume or end a subscription. The
        // initial effect is read-only, including after a configuration change.
        fun perform(op: String) {
            if (busy) return
            val revision = info?.revision
            busy = true
            problem = ""
            ending = false
            scope.launch {
                try {
                    val result = api.follow(card, op, revision)
                    ensureActive()
                    info = result
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    info = null
                    problem = syncError(e)
                } finally {
                    busy = false
                }
            }
        }
        LaunchedEffect(Unit) { perform("state") }
        val result = info
        val active = result?.state == "active"
        val paused = result?.state == "paused"
        val label = when {
            busy -> "检查中"
            result?.queuePaused == true -> "队列暂停"
            paused -> "已暂停"
            result?.state == "active" && (result.issue.isNotEmpty() || result.pending > 0) -> "待重试"
            active -> "仅新增"
            result?.state == "pair" -> "待配对"
            result?.state == "authorize" -> "待授权"
            else -> "设置"
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable {
            ending = false
            expanded = true
            if (!busy) perform("state")
        }.testTag("playlist-follow").heightIn(min = 48.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Glyph(Mark.SERVER, if (active) Tide else Quiet, 19.dp)
            Strong("飞牛自动入库", 15, Print, Modifier.weight(1f), lines = 2)
            Strong(label, 14, if (active) Tide else Quiet)
            Glyph(Mark.NEXT, Quiet, 16.dp)
        }

        pairCode?.let { code ->
            PairCodeView(code, "飞牛一次性配对码", "填入接收端的 config/pair.txt 并启动项目。绑定成功后可以清空这个文件。") {
                pairCode = null
                perform("state")
            }
        }
        if (expanded && pairCode == null) AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Strong(if (ending) "关闭这张歌单的同步？" else "飞牛自动入库", 20, lines = 2) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Strong(card.title, 17, Tide, lines = 2)
                    when {
                        ending -> Text("停止检查并清除这张歌单的同步记录。已入队的新歌与手动补齐任务会继续，可去「入库任务」单独取消等待中的歌曲。飞牛文件会保留，再次开启从当时的歌单开始。")
                        busy -> {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("正在和服务器核对，请稍候。")
                        }
                        problem.isNotBlank() -> Text(problem, color = Copper)
                        result?.state == "pair" -> {
                            Text("还没有绑定接收端。飞牛播放用于听歌，自动保存需要另一个接收端。")
                            Text("在飞牛 Docker 里用配套的 compose.yaml 创建接收项目。把 .env 里的 LITZ_SERVER 设为本机所连的服务器。")
                            Text("让接收端的 /library 和播放端的 /music/downloads 指向同一目录。生成配对码后按提示启动接收端，再回来刷新。")
                            api.issueNasCode?.let { create ->
                                Text("生成新码会替换之前未用的配对码。", color = Quiet)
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
                        result?.state == "authorize" -> Text("请先在网易云歌单里完成账号授权。重新连接账号后，需要再次确认想要同步的歌单。")
                        result != null -> {
                            if (result.issue.isNotEmpty()) Text(syncIssue(result.issue), color = Copper)
                            if (result.queuePaused) Text("入库队列已暂停，请先在入库任务里恢复。", color = Copper)
                            if (active || paused) {
                                Text("首次记录 " + result.baseline + " 首，未下载历史歌曲。")
                                Text("最近检查  " + followTime(result.checked))
                                if (result.issue.isNotEmpty()) Text("上次成功  " + followTime(result.success))
                                Text("上次入队 " + result.added + " 首，跳过已有 " + result.skipped + " 首。")
                                if (result.pending > 0) Text("队列已满，还有 " + result.pending +
                                    " 首待处理。腾出空间后会自动重试。", color = Copper)
                                if (paused) Text("已暂停检查。恢复后会补上暂停期间新增且仍在歌单里的曲目。")
                            } else {
                                Text("第一次只记录现有歌曲。之后新增的歌曲会自动交给已绑定的飞牛，请确认拥有下载权限。")
                            }
                            Text("飞牛在线时，服务器约每 30 分钟检查一次。退出手机应用后照常同步。")
                            if (chooseHistory != null) {
                                Text("补齐历史时自行勾选，再点「交给飞牛」。")
                                OutlinedButton({
                                    expanded = false
                                    chooseHistory()
                                }) { Text("选择历史歌曲") }
                            }
                            if (active || paused) {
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
                TextButton({ if (ending) ending = false else expanded = false }) {
                    Text(if (ending) "返回" else "收起")
                }
            },
            confirmButton = {
                when {
                    ending -> TextButton({ perform("stop") }) { Text("确认关闭", color = Copper) }
                    busy -> Unit
                    result?.state == "off" && !result.queuePaused -> Button({ perform("start") }) {
                        Text("仅同步新增歌曲")
                    }
                    result?.state == "active" && !result.queuePaused -> Button({ perform("check") }) {
                        Text(if (result.issue.isBlank()) "立即检查" else "重试检查")
                    }
                    else -> TextButton({ perform("state") }) { Text("刷新状态") }
                }
            },
        )
    }
}
