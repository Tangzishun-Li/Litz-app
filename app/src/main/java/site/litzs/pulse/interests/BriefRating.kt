package site.litzs.pulse.interests

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.ui.*

@Composable
internal fun BriefDirectory(items: List<BriefItem>, close: () -> Unit, jump: (Int) -> Unit) {
    LibrarySheet("本期目录", close, "全部原刊  ·  ${items.size} 项") {
        LazyColumn(Modifier.fillMaxSize().testTag("brief-index"),
            verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
            itemsIndexed(items, key = { _, row -> row.key }) { index, row ->
                PanelBox(Modifier.testTag("brief-index-$index"), color = Paper, pad = 13, click = { jump(index) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Strong((row.serial ?: index + 1).toString().padStart(2, '0'), 16, Tide)
                        Column(Modifier.weight(1f)) {
                            Strong(row.repo.ifBlank { row.title }, lines = 3)
                            Small(row.tagline.ifBlank { row.section }, lines = 2)
                        }
                        Glyph(Mark.NEXT, Tide, 18.dp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RatingScale(selected: Int?, enabled: Boolean, choose: (Int) -> Unit) {
    for (row in 0..1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (offset in 1..5) {
                val value = row * 5 + offset
                val tag = Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-score-$value")
                    .semantics { contentDescription = if (value == selected) "已选 $value 分" else "$value 分" }
                if (value == selected)
                    Button({ choose(value) }, tag, enabled, contentPadding = PaddingValues(2.dp)) { Text(value.toString()) }
                else
                    OutlinedButton({ choose(value) }, tag, enabled, contentPadding = PaddingValues(2.dp)) { Text(value.toString()) }
            }
        }
    }
}

@Composable
internal fun ProjectRating(repo: String, initial: Int?, busy: Boolean, canPlan: Boolean,
                           close: () -> Unit, save: (Int?, Boolean) -> Unit) {
    var score by remember(repo, initial) { mutableStateOf(initial) }
    LibrarySheet("项目评分", close, repo) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PanelBox(color = SoftSea, pad = 14) {
                Strong(score?.let { "$it / 10 分" } ?: "你对这个项目有多感兴趣？", 18, Tide, lines = 3)
                Small("保存在当前收藏夹的加密空间。想调整以后推送的题材，可回到原刊点「题材反馈」。", lines = 5)
            }
            RatingScale(score, !busy) { score = it }
            Button({ save(score, false) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("brief-score-save"), enabled = !busy && score != null) { Text("保存评分") }
            if (canPlan) {
                OutlinedButton({ save(score, true) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("brief-score-plan"), enabled = !busy && score != null) { Text("带评分加入选题") }
                Small("新选题将填入项目评分。若已有同名选题，会先打开原记录，保留已有内容。", lines = 4)
            }
            if (initial != null) TextButton({ save(null, false) }, enabled = !busy) { Text("清除本机评分") }
        }
    }
}

/** Reading requires an explicit tap on 题材反馈. A vote always needs a second confirmation. */
@Composable
internal fun TopicFeedback(repo: String, client: RadarFeedback, current: () -> Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val isCurrent by rememberUpdatedState(current)
    var profile by remember(client) { mutableStateOf<RadarProfile?>(null) }
    var topic by remember(client) { mutableStateOf("") }
    var choosing by remember(client) { mutableStateOf(false) }
    var change by remember(client) { mutableStateOf<RadarVote?>(null) }
    var busy by remember(client) { mutableStateOf(false) }
    var issue by remember(client) { mutableStateOf("") }
    var receipt by remember(client) { mutableStateOf("") }
    var uncertain by remember(client) { mutableStateOf(false) }
    var request by remember(client) { mutableStateOf<Job?>(null) }
    fun submit(vote: RadarVote?) {
        if (busy || !isCurrent()) return
        busy = true
        issue = ""
        receipt = ""
        request = scope.launch {
            InterestSessions.register(currentCoroutineContext().job)
            try {
                val next = client.submit(vote)
                if (!isCurrent()) return@launch
                profile = next
                change = null
                uncertain = false
                topic = vote?.topic ?: next.suggested
                if (vote != null)
                    receipt = "已保存到雷达  ·  ${vote.topic}  ${vote.previous} → ${vote.expected} 分"
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                profile = null
                change = null
                issue = "连接已切换，请重新读取服务器评分。"
            } catch (_: RadarNotPaired) {
                profile = null
                change = null
                issue = "请使用已配对的 RSS 网关打开原刊。离线时仍可给项目评分、加入选题。"
            } catch (_: RadarChanged) {
                profile = null
                change = null
                uncertain = false
                issue = "服务器评分或账号已变化，请重新读取，核对后再选择。"
            } catch (_: Exception) {
                uncertain = uncertain || vote != null
                issue = if (vote == null) "暂时读不到雷达偏好，请检查网关连接和服务版本。"
                    else "尚未确认保存结果。可以重试同一条反馈，也可以重新读取服务器评分。"
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(client) { submit(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (busy) {
            request?.cancel()
            uncertain = change != null
            issue = "操作已中断，请重新读取服务器评分，核对保存结果。"
            busy = false
        }
    }
    LibrarySheet("题材反馈", { request?.cancel(); close() }, repo) {
        val base = profile
        if (choosing && base != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Strong("选择题材", modifier = Modifier.weight(1f))
                TextButton({ choosing = false }) { Text("返回") }
            }
            LazyColumn(Modifier.fillMaxSize().testTag("brief-topics"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                itemsIndexed(base.levels.keys.toList(), key = { _, name -> name }) { index, name ->
                    PanelBox(Modifier.testTag("brief-topic-$index"), color = if (topic == name) SoftSea else Paper,
                        pad = 14, click = {
                            topic = name
                            choosing = false
                            change = null
                            receipt = ""
                        }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Strong(name, modifier = Modifier.weight(1f), lines = 4)
                            Small("${base.levels.getValue(name)} / 10 分", Tide)
                        }
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (receipt.isNotEmpty()) {
                    Strong(receipt, 17, Tide, Modifier.testTag("brief-confirmed"), lines = 5)
                    Small("从下一次尚未选定项目的雷达开始生效。已发布和已排好的内容保持原样。", lines = 5)
                    Button(close, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("完成") }
                }
                if (issue.isNotEmpty()) {
                    Small(issue, Copper, Modifier.testTag("brief-feedback-error"), lines = 6)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton({ submit(null) }, Modifier.weight(1f).testTag("brief-reload"), enabled = !busy) {
                            Text("重新读取")
                        }
                        if (uncertain && change != null)
                            Button({ change?.let { submit(it) } }, Modifier.weight(1f).testTag("brief-retry"), enabled = !busy) {
                                Text("重试反馈")
                            }
                    }
                }
                if (base != null && receipt.isEmpty() && !uncertain) {
                    val old = base.levels[topic]
                    val vote = change
                    PanelBox(Modifier.testTag("brief-choose-topic"), color = SoftSea, pad = 13,
                        click = if (busy) null else ({ choosing = true })) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Small(if (topic.isNotEmpty() && topic == base.suggested) "原刊题材" else "雷达题材", Tide)
                                Strong(topic.ifEmpty { "请选择题材" }, 18, Navy, lines = 4)
                                if (old != null) Small("当前 $old 分" + (vote?.let { "  →  调整为 ${it.expected} 分" } ?: ""), Tide)
                            }
                            Text("更换", color = Tide)
                            Glyph(Mark.NEXT, Tide, 17.dp)
                        }
                    }
                    if (old != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton({ change = RadarVote(base, topic, signal = "dislike") },
                                Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-less"),
                                enabled = !busy && old > 1, contentPadding = PaddingValues(4.dp)) { Text("少推荐  −1") }
                            FilledTonalButton({ change = RadarVote(base, topic, signal = "like") },
                                Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-more"),
                                enabled = !busy && old < 10, contentPadding = PaddingValues(4.dp)) { Text("多推荐  +1") }
                        }
                        RatingScale(vote?.expected ?: old, !busy) { next ->
                            change = if (next == old) null else RadarVote(base, topic, rating = next)
                        }
                    }
                    Small("确认后，配对网关会保存仓库名、题材和你的选择，供后续雷达选题。低分题材仍有机会出现。", lines = 6)
                    Button({ vote?.let { submit(it) } }, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("brief-send"), enabled = !busy && vote != null) {
                        Text(vote?.let { "确认发送  ·  ${it.previous} → ${it.expected} 分" } ?: "请选择新的评分")
                    }
                }
            }
        }
    }
}
