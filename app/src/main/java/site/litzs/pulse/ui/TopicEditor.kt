package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.RatingScale

@Composable
internal fun ColumnScope.TopicEditor(state: TopicDeskState, edit: TopicEdit) {
    val c = LocalContext.current
    val focus = LocalFocusManager.current
    val draft = edit.value
    val fields = draft.fields
    val server = state.remote?.firstOrNull { it.draft.repo.equals(draft.repo, true) }
    val latest = server?.draft
    val needsRead = state.remote == null || state.refreshRequired
    val differentId = draft.id.isNotEmpty() && latest?.id != draft.id
    val conflict = latest != null && draft.version != latest.version
    val enabled = !state.busy
    var send by remember { mutableStateOf<TopicDraft?>(null) }
    var remove by remember { mutableStateOf(false) }
    var compare by remember { mutableStateOf(false) }
    fun update(value: TopicFields) {
        if (!state.busy) edit.value = draft.copy(fields = value)
    }
    LaunchedEffect(draft) {
        if (edit.dirty) {
            delay(650)
            state.autoSave(edit)
        }
    }
    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).testTag("topic-form"),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PanelBox(color = SoftSea, pad = 14) {
            Strong(draft.repo, 19, Print, lines = 4)
            Small(listOfNotNull(draft.source.label,
                if (draft.id.isNotEmpty()) "第 ${draft.version} 版" else null,
                when {
                    edit.dirty -> "修改待保存"
                    edit.stored != null -> "已存本机"
                    draft.id.isNotEmpty() -> "站点选题"
                    else -> "新选题"
                }).joinToString("  ·  "), Tide, lines = 3)
            server?.takeIf { it.draft.id == draft.id }?.dateLabel()?.let { Small(it, Quiet) }
            TextButton({ visit(c, "https://github.com/${draft.repo}") }) { Text("查看 GitHub 仓库") }
            if (server != null) {
                server.drafts.forEach { Small("相关草稿  ·  $it", Plum, lines = 3) }
                server.publishedIn.forEach { Small("已发表  ·  $it", Lime, lines = 3) }
            }
        }
        TopicToggle("选入下一期", fields.selected, enabled && fields.stage != TopicStage.ARCHIVED) {
            update(fields.copy(selected = it))
        }
        if (fields.stage == TopicStage.ARCHIVED) Small("已归档的项目不列入下期。请先更改进度再选择。", lines = 3)
        TopicToggle("我已试用", fields.tried, enabled && fields.stage != TopicStage.TRIED) {
            update(fields.copy(tried = it))
        }
        Strong("跟进进度")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TopicStage.entries.forEach { stage ->
                FilterChip(fields.stage == stage, {
                    update(fields.copy(stage = stage).withStageRules())
                }, { Text(stage.label) }, enabled = enabled)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Strong("我的评分  ·  " + (fields.score?.let { "$it / 10" } ?: "未评分"),
                modifier = Modifier.weight(1f), lines = 2)
            TextButton({ update(fields.copy(score = null)) }, enabled = enabled && fields.score != null) {
                Text("不评分")
            }
        }
        RatingScale(fields.score, enabled) { update(fields.copy(score = it)) }
        edit.radarScore?.takeIf { it != fields.score }?.let { score ->
            OutlinedButton({ update(fields.copy(score = score)) }, enabled = enabled) {
                Text("采用雷达里的本机评分  ·  $score 分")
            }
        }
        TopicField("私人笔记", fields.note, 2000, enabled, "topic-note", lines = 4) {
            update(fields.copy(note = it))
        }
        Small("同步时笔记也会存到工作室，仅供自己查看。组稿时不写入正文。", Tide, lines = 3)
        HorizontalDivider()
        Strong("可用于文章的内容")
        TopicField("标签 · 一个关键词", fields.tag, 30, enabled, "topic-tag") {
            update(fields.copy(tag = it))
        }
        TopicField("摘要", fields.summary, 600, enabled, "topic-summary", lines = 3) {
            update(fields.copy(summary = it))
        }
        TopicField("参考链接", fields.referenceUrl, 500, enabled, "topic-reference", url = true) {
            update(fields.copy(referenceUrl = it))
        }
        TopicField("配图链接", fields.imageUrl, 500, enabled, "topic-image", url = true) {
            update(fields.copy(imageUrl = it))
        }
        Small("请填写可公开访问的 HTTPS 链接，避免带有私密参数。此处不会自动加载链接或图片。", lines = 4)
        if (state.studio == null) Small("本机副本加密保存在这台手机上，不随备份导出。请从博客工作室登录后再同步。", lines = 4)
        if (edit.stored != null || edit.dirty) TextButton({ remove = true }, enabled = enabled) {
            Text("移除本机副本", color = Copper)
        }
        Spacer(Modifier.height(8.dp))
    }
    val problem = when {
        state.warning.isNotBlank() -> state.warning
        !needsRead && differentId -> "站点没有匹配的选题编号。本机副本会保留，请核对站点。"
        !needsRead && conflict -> "此仓库已有第 ${latest?.version} 版。请先逐项对照。"
        else -> fields.forStudio().error
    }
    if (problem != null) Small(problem, Copper, lines = 4)
    else if (state.notice.isNotEmpty()) Small(state.notice, Tide, lines = 2)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ focus.clearFocus(); state.finish(save = true) },
            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("topic-keep"), enabled = enabled) {
            Text("存本机")
        }
        if (state.studio != null) {
            val read = needsRead || differentId
            Button({
                focus.clearFocus()
                when {
                    read -> state.refresh()
                    conflict -> compare = true
                    else -> send = draft
                }
            }, enabled = enabled && (read || conflict || fields.forStudio().error == null),
                modifier = Modifier.weight(1.25f).heightIn(min = 48.dp).testTag("topic-sync")) {
                Text(when {
                    state.busy -> "处理中"
                    read -> "读取站点"
                    conflict -> "对照版本"
                    else -> "同步到站点"
                })
            }
        }
    }
    if (compare && latest != null) {
        TopicComparison(draft, latest, { compare = false }) {
            edit.value = it
            compare = false
            state.notice = "已采用所选内容，请复核后再同步。"
        }
    }
    send?.let { approved ->
        AlertDialog(onDismissRequest = { send = null }, title = { Text("同步这条选题？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(approved.repo)
                    Text(state.studio?.site.orEmpty())
                    Text("只同步当前选题，包含私人笔记和下期选择。不会发布文章或更改原收藏。")
                }
            }, dismissButton = { TextButton({ send = null }) { Text("取消") } },
            confirmButton = {
                Button({ send = null; state.sync(edit, approved) },
                    enabled = enabled && approved == draft, modifier = Modifier.testTag("topic-confirm")) {
                    Text("确认同步")
                }
            })
    }
    if (remove) {
        AlertDialog(onDismissRequest = { remove = false }, title = { Text("移除本机副本？") },
            text = { Text("此选题尚未同步的更改将丢失，站点内容和原收藏会保留。") },
            dismissButton = { TextButton({ remove = false }) { Text("取消") } },
            confirmButton = { TextButton({ remove = false; state.discard() }) { Text("移除", color = Copper) } })
    }
}

@Composable
private fun TopicToggle(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Strong(label, modifier = Modifier.weight(1f), lines = 2)
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun TopicField(label: String, value: String, limit: Int, enabled: Boolean, tag: String,
                       lines: Int = 1, url: Boolean = false, change: (String) -> Unit) {
    val length = value.topicLength()
    OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag(tag), enabled = enabled,
        label = { Text(label) }, singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else 8,
        keyboardOptions = if (url) KeyboardOptions(keyboardType = KeyboardType.Uri) else KeyboardOptions.Default,
        isError = length > limit, supportingText = { Text("$length / $limit") })
}

private val fieldLabels = linkedMapOf(
    "stage" to "跟进进度", "tried" to "已试用", "selected" to "下期", "score" to "评分",
    "tag" to "标签", "summary" to "摘要", "note" to "私人笔记",
    "referenceUrl" to "参考链接", "imageUrl" to "配图链接",
)

private fun JSONObject.fieldLabel(key: String): String = when {
    isNull(key) -> "未设置"
    key == "stage" -> TopicStage.entries.first { it.key == getString(key) }.label
    get(key) is Boolean -> if (getBoolean(key)) "是" else "否"
    else -> get(key).toString().ifEmpty { "空白" }
}

/** Each changed field must be explicitly resolved. The new version token alone never authorizes an upload. */
@Composable
private fun TopicComparison(draft: TopicDraft, latest: TopicDraft, close: () -> Unit, apply: (TopicDraft) -> Unit) {
    val local = remember(draft) { draft.fields.json() }
    val remote = remember(latest) { latest.fields.json() }
    val differences = fieldLabels.keys.filter { local.get(it) != remote.get(it) }
    var choices by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    LibrarySheet("对照选题", close, "站点第 ${latest.version} 版", initiallyFull = true) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Strong(draft.repo, 18, lines = 3)
            if (differences.isEmpty()) Notice("所有字段已经相同。可返回后移除本机副本，不必再同步。")
            else Small("请为每项差异选择一份内容。应用后只更新本机副本，仍需另行确认同步。", lines = 5)
            differences.forEach { field ->
                PanelBox(color = Paper, pad = 12) {
                    Strong(fieldLabels.getValue(field))
                    SelectionContainer { Text("本机   " + local.fieldLabel(field)) }
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer { Text("站点   " + remote.fieldLabel(field)) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(choices[field] == true, { choices = choices + (field to true) }, { Text("保留本机") })
                        FilterChip(choices[field] == false, { choices = choices + (field to false) }, { Text("采用站点") })
                    }
                }
            }
        }
        if (differences.isNotEmpty()) Button({
            val merged = latest.fields.json()
            choices.filterValues { it }.keys.forEach { merged.put(it, local.get(it)) }
            apply(latest.copy(fields = TopicFields.parse(merged).withStageRules(), local = draft.local))
        }, enabled = choices.size == differences.size, modifier = Modifier.fillMaxWidth()) {
            Text("应用到本机  ·  ${choices.size} / ${differences.size}")
        }
    }
}
