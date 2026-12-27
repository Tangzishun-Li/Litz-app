package site.litzs.pulse.interests

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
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
            itemsIndexed(items, key = { index, row -> "$index-${row.key}" }) { index, row ->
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

/** Session-only state. Never source the AI note from a private project or blog draft. */
private class FeedbackDraft(val base: RadarProfile) {
    var topic by mutableStateOf(base.suggested)
        private set
    var choosing by mutableStateOf(false)
    var changes by mutableStateOf(emptyMap<String, Int>())
        private set
    var note by mutableStateOf("")
    var single by mutableStateOf<RadarVote?>(null)
        private set

    fun select(name: String) {
        if (topic != name) single = null
        topic = name
        choosing = false
    }

    fun reset(name: String) {
        changes = changes - name
    }

    fun canEdit(name: String) = name in changes || changes.size < MAX_RADAR_CHANGES

    fun score(next: Int, signal: String? = null) {
        val old = base.levels[topic] ?: return
        if (next !in 1..10 || !canEdit(topic)) return
        if (base.feedbackV2) {
            changes = if (next == old) changes - topic else changes + (topic to next)
        } else {
            single = when {
                next == old -> null
                signal != null -> RadarVote(base, topic, signal = signal)
                else -> RadarVote(base, topic, rating = next)
            }
        }
    }
}

@Composable
private fun TopicPicker(draft: FeedbackDraft) {
    val base = draft.base
    Row(verticalAlignment = Alignment.CenterVertically) {
        Strong(if (draft.changes.size == MAX_RADAR_CHANGES) "已选满 $MAX_RADAR_CHANGES 项" else "选择题材",
            modifier = Modifier.weight(1f), lines = 2)
        TextButton({ draft.choosing = false }) { Text("返回") }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("brief-topics"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        itemsIndexed(base.levels.keys.toList(), key = { _, name -> name }) { index, name ->
            val old = base.levels.getValue(name)
            val next = draft.changes[name]
            val enabled = draft.canEdit(name)
            PanelBox(Modifier.testTag("brief-topic-$index"), color = if (draft.topic == name) SoftSea else Paper,
                pad = 14, click = if (enabled) ({ draft.select(name) }) else null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, modifier = Modifier.weight(1f), color = if (enabled) Navy else Quiet)
                    Text(if (next == null) "$old 分" else "$old → $next 分", color = if (enabled) Tide else Quiet)
                }
            }
        }
    }
}

@Composable
private fun TopicScore(draft: FeedbackDraft) {
    val base = draft.base
    val topic = draft.topic
    val old = base.levels[topic]
    val next = draft.changes[topic] ?: draft.single?.expected
    PanelBox(Modifier.testTag("brief-choose-topic"), color = SoftSea, pad = 13, click = { draft.choosing = true }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (topic.isNotEmpty()) Small(if (topic == base.suggested) "原刊题材" else "当前题材", Tide)
                Text(topic.ifEmpty { "选择题材" }, style = MaterialTheme.typography.titleMedium, color = Navy)
                if (old != null) Text(if (next == null) "当前 $old 分" else "$old → $next 分", color = Tide)
            }
            if (old != null) Text(when (draft.changes.size) {
                0 -> "更换"
                MAX_RADAR_CHANGES -> "修改"
                else -> "再选题材"
            }, color = Tide)
            Glyph(Mark.NEXT, Tide, 17.dp)
        }
    }
    if (old != null) {
        // Older gateways interpret a signal relative to the original level, once.
        val current = if (base.feedbackV2) next ?: old else old
        val enabled = draft.canEdit(topic)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ draft.score(current - 1, "dislike") },
                Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-less"),
                enabled = enabled && current > 1, contentPadding = PaddingValues(4.dp)) { Text("少推荐  −1") }
            FilledTonalButton({ draft.score(current + 1, "like") },
                Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-more"),
                enabled = enabled && current < 10, contentPadding = PaddingValues(4.dp)) { Text("多推荐  +1") }
        }
        RatingScale(next ?: old, enabled) { draft.score(it) }
    }
}

@Composable
private fun FeedbackEditor(draft: FeedbackDraft, send: (RadarEvent) -> Unit) {
    val base = draft.base
    TopicScore(draft)
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("brief-send")
    if (!base.feedbackV2) {
        val vote = draft.single
        Text("当前网关仅保存仓库名和单项评分，暂不支持备注。", color = Quiet)
        Button({ vote?.let(send) }, button, enabled = vote != null) {
            Text(vote?.let { "确认发送  ·  ${it.previous} → ${it.expected} 分" } ?: "请选择新的评分")
        }
        return
    }

    val changes = draft.changes
    if (changes.isNotEmpty()) {
        PanelBox(Modifier.testTag("brief-changes"), color = Paper, pad = 12) {
            Strong("仅调整以下 ${changes.size} 项", color = Tide, lines = 2)
            changes.entries.forEachIndexed { index, (name, score) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$name  ${base.levels.getValue(name)} → $score 分", Modifier.weight(1f), color = Navy)
                    TextButton({ draft.reset(name) }, Modifier.testTag("brief-reset-$index")
                        .semantics { contentDescription = "撤销$name 的调整" }) { Text("撤销") }
                }
            }
            if (changes.size == MAX_RADAR_CHANGES) Text("一次最多调整 $MAX_RADAR_CHANGES 项", color = Quiet)
        }
    }
    val focus = LocalFocusManager.current
    val note = draft.note.trim()
    val count = note.codePointCount(0, note.length)
    val valid = validRadarNote(note)
    OutlinedTextField(
        value = draft.note,
        onValueChange = { draft.note = it.replace("\r\n", "\n") },
        modifier = Modifier.fillMaxWidth().testTag("brief-feedback-note"),
        label = { Text("给选题 AI 的备注（选填）") },
        placeholder = { Text("喜欢什么、不喜欢什么？") },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        minLines = 2, maxLines = 6, isError = !valid,
        supportingText = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when {
                    count > MAX_RADAR_NOTE -> "请缩短备注"
                    !valid -> "仅支持可见字符和换行"
                    changes.isEmpty() -> "可以只发备注，评分不变"
                    else -> "供后续选题参考"
                }, Modifier.weight(1f))
                Text("$count / $MAX_RADAR_NOTE")
            }
        },
    )
    val summary = when {
        changes.isEmpty() && note.isEmpty() -> "调整题材或填写备注"
        changes.isEmpty() -> "确认只发送备注"
        note.isEmpty() -> "确认发送 ${changes.size} 项调整"
        else -> "确认发送 ${changes.size} 项调整和备注"
    }
    Button({
        focus.clearFocus()
        // If the keyboard just committed more text, let the user see the updated draft before sending.
        if (draft.note.trim() == note && changes == draft.changes) send(RadarBatch(base, changes, note))
    }, button, enabled = valid && (changes.isNotEmpty() || note.isNotEmpty())) { Text(summary) }
}

private fun RadarEvent.summary(): String = when (this) {
    is RadarVote -> "$topic  $previous → $expected 分"
    is RadarBatch -> when {
        changes.isEmpty() -> "选题备注 · 评分未变"
        note.isEmpty() -> "${changes.size} 项题材调整"
        else -> "${changes.size} 项题材调整和选题备注"
    }
}

/** Reading requires an explicit tap on 题材反馈. Writing always needs a second confirmation. */
@Composable
internal fun TopicFeedback(repo: String, client: RadarFeedback, current: () -> Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val isCurrent by rememberUpdatedState(current)
    var draft by remember(client) { mutableStateOf<FeedbackDraft?>(null) }
    var pending by remember(client) { mutableStateOf<RadarEvent?>(null) }
    var issue by remember(client) { mutableStateOf("") }
    var receipt by remember(client) { mutableStateOf("") }
    var request by remember(client) { mutableStateOf<Job?>(null) }
    fun stopRequest() {
        request?.cancel()
        request = null
    }
    fun submit(event: RadarEvent?) {
        if (request != null || !isCurrent() || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (receipt.isNotEmpty() || (event != null && event.base !== draft?.base)) return
        if (pending != null && event != null && pending !== event) return
        issue = ""
        // Discard before reloading. A failed read must not resurrect the previous note or retry.
        pending = event
        if (event == null) draft = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val running = currentCoroutineContext().job
            InterestSessions.register(running)
            try {
                val next = client.submit(event)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@launch
                pending = null
                draft = if (event == null) FeedbackDraft(next) else null
                if (event != null) receipt = "已保存 · ${event.summary()}"
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is CancellationException || e is RadarNotPaired || e is RadarChanged) {
                    draft = null
                    pending = null
                }
                issue = when (e) {
                    is CancellationException -> "连接已切换，请重新读取评分。"
                    is RadarNotPaired -> "请使用已配对的 RSS 网关。离线时仍可给项目评分。"
                    is RadarChanged -> "账号或评分已变化，请重新读取后核对。"
                    is RadarTooLarge -> {
                        pending = null
                        "反馈过长，请减少题材或缩短备注。"
                    }
                    else -> if (event == null) "暂时读不到题材评分，请检查网关连接。"
                        else "暂未收到有效回执，保存结果待确认。"
                }
            } finally {
                if (request === running) request = null
            }
        }
        request = job
        job.start()
    }
    DisposableEffect(client) { onDispose { stopRequest() } }
    key(client) {
        LifecycleEventEffect(Lifecycle.Event.ON_START) {
            if (draft == null && issue.isEmpty() && receipt.isEmpty()) submit(null)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (request != null) {
            stopRequest()
            issue = if (pending != null) "发送已中断，保存结果待确认。" else "读取已中断，请重试。"
        }
    }
    fun leave() {
        if (draft?.choosing == true) draft?.choosing = false
        else {
            stopRequest()
            close()
        }
    }
    LibrarySheet("题材反馈", ::leave, repo) {
        // Include the text field's internal state in the same memory-only lifetime as its draft.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            val editor = draft
            val retry = pending
            if (editor?.choosing == true) {
                TopicPicker(editor)
            } else {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    when {
                        request != null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        receipt.isNotEmpty() -> {
                            Strong(receipt, 17, Tide, Modifier.testTag("brief-confirmed"), lines = 5)
                            Text("用于后续选题，已排好的内容保持原样。", color = Quiet)
                            Button(close, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("完成") }
                        }
                        else -> {
                            if (issue.isNotEmpty()) Text(issue, Modifier.testTag("brief-feedback-error"), color = Copper)
                            if (retry != null) {
                                Text(retry.summary(), color = Navy)
                                Button({ submit(retry) }, Modifier.fillMaxWidth().testTag("brief-retry")) {
                                    Text("重试同一条反馈")
                                }
                            }
                            if (retry != null || editor == null) {
                                OutlinedButton({ submit(null) }, Modifier.fillMaxWidth().testTag("brief-reload")) {
                                    Text(if (retry == null) "重新读取" else "放弃本次草稿并重新读取")
                                }
                            } else FeedbackEditor(editor) { submit(it) }
                        }
                    }
                }
            }
        }
    }
}
