package site.litzs.pulse.interests

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.TopicDraft
import site.litzs.pulse.ui.*

@Composable
internal fun InterestSheet(model: InterestDeskState, gallery: Gallery, overlay: Overlay) {
    val title = when (overlay) {
        Overlay.ADD -> "添加收藏"
        Overlay.SEARCH -> if (model.row == null) "搜索 GitHub 仓库" else "收藏详情"
        Overlay.PREVIEW -> "导入预览"
        Overlay.FILTER -> "筛选与排序"
        Overlay.DETAILS -> "收藏详情"
        Overlay.SUBJECT -> "兴趣依据"
        Overlay.PROFILE -> "分析设置"
        Overlay.REPORT -> "来源与空间"
    }
    LibrarySheet(title, close = {
        if (overlay == Overlay.SEARCH) {
            model.cancel()
            model.hint("")
            if (model.row != null) model.row = null else model.overlay = Overlay.ADD
        } else if (overlay == Overlay.PREVIEW) {
            model.cancel()
            model.review = null
            model.hint("")
            model.overlay = Overlay.ADD
        } else model.dismiss()
    }) {
        OperationLine(model)
        key(overlay) {
            when (overlay) {
                Overlay.ADD -> AddSources(model)
                Overlay.SEARCH -> model.row?.let { ItemDetails(model, it) } ?: FindRepository(model, gallery.index)
                Overlay.PREVIEW -> model.review?.let { Preview(model, it) }
                Overlay.FILTER -> FilterList(model, gallery)
                Overlay.DETAILS -> model.row?.let { ItemDetails(model, it) }
                Overlay.SUBJECT -> model.portrait?.let { TopicDetail(model, it) }
                Overlay.PROFILE -> ProfileControls(model)
                Overlay.REPORT -> Report(model, gallery.atlas)
            }
        }
    }
}

private val space = Arrangement.spacedBy(12.dp)
private val padding = PaddingValues(bottom = 22.dp)

@Composable
private fun AddSources(model: InterestDeskState) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.fromFile(uri)
    }
    val ready = model.busy.isEmpty()
    Options(listOf("粘贴与文件","GitHub","B 站"), model.inputPage) {
        if (ready) { model.inputPage = it; model.hint("") }
    }
    key(model.inputPage) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 15.dp),
            verticalArrangement = space) {
            when (model.inputPage) {
                0 -> {
                    OutlinedTextField(model.pasted, {
                        if (it.length <= 65_536) model.pasted = it
                        else model.hint("粘贴最多 65,536 个字符，大清单请从文件导入。", true)
                    }, Modifier.fillMaxWidth().testTag("interest-paste"), enabled = ready,
                        label = { Text("分享文字或链接") }, minLines = 3, maxLines = 7,
                        shape = RoundedCornerShape(16.dp))
                    Button(onClick = model::fromText, enabled = ready && model.pasted.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text("在本机预览") }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = ready,
                        modifier = Modifier.fillMaxWidth()) { Text("选择清单文件") }
                    Small("支持 GitHub 项目、B 站视频、小红书笔记与短链接。也可从其他应用分享文字到这里。不会自动打开短链。", lines = 5)
                    Small("文件支持 UTF-8 文本、JSON、CSV、TSV，最多 8 MB 和一万条。用 bvid 或 url 标识内容，fav_time 或 saved_at 表示收藏日期。", lines = 6)
                    Small("缺日期的收藏只参与查找，不用今天的日期补填。", Tide, lines = 3)
                }
                1 -> {
                    OutlinedButton(onClick = {
                        model.hint("")
                        model.row = null
                        model.overlay = Overlay.SEARCH
                    }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("搜索 GitHub 仓库") }
                    OutlinedTextField(model.user, { model.user = it.take(50) }, Modifier.fillMaxWidth()
                        .testTag("star-username"), enabled = ready, singleLine = true, label = { Text("GitHub 公开用户名") })
                    Small("按每页 100 条读取公开 Stars，单次最多 50 页。只发用户名，不需要令牌。", lines = 4)
                    val other = model.cabinet.github.isNotBlank() && !model.user.trim().equals(model.cabinet.github, true)
                    if (other) Notice("保存时会切换到这个用户的独立空间，当前收藏、备注与动态继续保留。")
                    Button(onClick = { model.sync(true) }, enabled = ready && model.user.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text("预览公开 Stars") }
                    Small("首次保存会将本机收藏归到该空间。同步按项目 ID 合并改名，未读完的页面不会清空旧记录。", lines = 6)
                }
                else -> {
                    OutlinedTextField(model.folder, { model.folder = it.take(2048) }, Modifier.fillMaxWidth()
                        .testTag("public-folder"), enabled = ready, label = { Text("公开收藏夹链接或编号") }, maxLines = 3)
                    Small("支持含 fid 的收藏夹页面或数字编号。单次最多 150 页，只请求匿名可见的视频。不需要登录或 Cookie。", lines = 5)
                    Button(onClick = { model.sync(false) }, enabled = ready && model.folder.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text("预览公开收藏夹") }
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = ready,
                        modifier = Modifier.fillMaxWidth()) { Text("导入自己的导出文件") }
                    Small("私密收藏无需改成公开。可选择 JSON 列表，或包含 bvid、title、fav_time、folder 的表格。同一视频在多个文件夹只计算一次。", lines = 6)
                }
            }
        }
    }
}

@Composable
private fun FindRepository(model: InterestDeskState, index: EntryIndex) {
    val ready = model.busy.isEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = space) {
        item {
            OutlinedTextField(model.search, { model.search = it.take(100) },
                Modifier.fillMaxWidth(), enabled = ready, singleLine = true, label = { Text("项目关键词") })
        }
        item {
            Options(listOf("星标最多", "最近推送"), if (model.latest) 1 else 0) {
                if (ready) model.latest = it == 1
            }
        }
        item {
            Button(model::discover, Modifier.fillMaxWidth(), enabled = ready && model.search.isNotBlank()) {
                Text("搜索 GitHub")
            }
        }
        model.found?.let { results ->
            item { Section(model.foundLabel) }
            if (results.isEmpty()) item { Small("没有匹配的项目") }
            items(results.distinctBy { it.key }, key = { it.key }) { item ->
                val previous = index.find(item)
                KeepsakeTile(item, listOfNotNull(item.language.takeIf(String::isNotEmpty), "${item.stars} Stars",
                    if (previous != null) "已收藏" else "查看详情").joinToString("  ·  ")) {
                    if (ready) model.row = previous ?: item
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Preview(model: InterestDeskState, review: Review) {
    val batch = review.batch
    val rows = batch.rows
    var excluded by remember(review) { mutableStateOf(emptySet<String>()) }
    val selected = rows.size - excluded.size
    val log = batch.capture
    var search by remember(review) { mutableStateOf("") }
    val matches by produceState("" to rows, review, search) {
        val term = search.trim()
        if (term.isEmpty()) value = term to rows
        else {
            delay(120)
            value = term to withContext(Dispatchers.Default) {
                rows.filter { it.searchable.contains(term, ignoreCase = true) }
            }
        }
    }
    val settled = matches.first == search.trim()
    val visible = if (settled) matches.second else emptyList()
    val undated = remember(review) { rows.count { it.saved == null } }
    Strong("${log.rows} 条原始  ·  ${rows.size} 条可选", 17)
    Small("重复 ${batch.repeats}  ·  跳过 ${log.skipped}  ·  已有 ${review.existing.size}  ·  缺少日期 $undated", lines = 3)
    if (log.pages > 0) Small("${log.label}  ·  已读 ${log.pages} 页", Tide)
    if (log.partial) Small(log.gap.ifBlank { "未识别的记录会跳过，已有资料保留。" }, Copper, lines = 4)
    if (review.noLongerListed > 0 && excluded.isEmpty()) {
        Small("本次公开列表缺少原先的 ${review.noLongerListed} 条。确认后将保留本机记录和备注，暂停这些项目的版本检查。", Copper, lines = 5)
    }
    if (rows.isEmpty()) {
        Spacer(Modifier.height(14.dp))
        Button(onClick = { model.commit(emptySet()) }, enabled = model.busy.isBlank(),
            modifier = Modifier.fillMaxWidth().testTag("interest-commit")) { Text("保留记录并标为不可见") }
        return
    }
    if (rows.size > 12) {
        OutlinedTextField(search, { search = it.take(100) }, Modifier.fillMaxWidth().testTag("interest-preview-query"),
            label = { Text("在本次清单内查找") }, singleLine = true,
            trailingIcon = { if (search.isNotEmpty()) IconButton(onClick = { search = "" }) {
                Glyph(Mark.CLOSE, Quiet, 18.dp, "清除预览搜索")
            } })
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = model.busy.isEmpty(), onClick = { excluded = emptySet() }) { Text("全选") }
        TextButton(enabled = model.busy.isEmpty(), onClick = { excluded = review.existing }) { Text("仅新增") }
        TextButton(enabled = model.busy.isEmpty(), onClick = {
            excluded = rows.mapTo(hashSetOf()) { it.key }
        }) { Text("全不选") }
        if (search.isNotBlank()) TextButton(enabled = model.busy.isEmpty() && visible.isNotEmpty(),
            onClick = {
                val keys = visible.mapTo(hashSetOf()) { it.key }
                excluded = rows.mapNotNullTo(hashSetOf()) { it.key.takeUnless(keys::contains) }
            }) { Text("仅选匹配的 ${visible.size} 条") }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("interest-preview"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (!settled) item { Small("正在筛选") }
        else if (visible.isEmpty()) item { Small("没有匹配的记录，已选内容未改变。") }
        items(visible, key = { it.key }) { row ->
            val checked = row.key !in excluded
            Row(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(16.dp))
                .clickable(enabled = model.busy.isBlank()) {
                    excluded = if (checked) excluded + row.key else excluded - row.key
                }.padding(vertical = 9.dp, horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Checkbox(checked, onCheckedChange = null)
                Column(Modifier.weight(1f)) {
                    Strong(row.title, 15, lines = 2)
                    Small(listOf(row.origin.label, row.saved?.toString() ?: "收藏日期未知",
                        if (row.key in review.existing) "已有" else "新增").joinToString("  ·  "))
                }
            }
        }
    }
    Button(onClick = { model.commit(excluded) }, enabled = selected > 0 && model.busy.isBlank(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp).testTag("interest-commit")) {
        Text("保存 $selected / ${rows.size} 条")
    }
}

@Composable
private fun ColumnScope.FilterList(state: InterestDeskState, gallery: Gallery) {
    var choice by remember { mutableStateOf(state.filter) }
    var term by remember { mutableStateOf("") }
    val years = if (choice.byImport) gallery.imports else gallery.years + 0
    val options = remember(term) { gallery.topics.filter { it.contains(term.trim(), ignoreCase = true) } }
    LazyColumn(Modifier.weight(1f), verticalArrangement = space) {
        item { Strong("来源") }
        item {
            Options(listOf("全部") + Origin.entries.map { it.label }, (choice.origin?.ordinal ?: -1) + 1) {
                choice = choice.copy(origin = Origin.entries.getOrNull(it - 1))
            }
        }
        item {
            Options(listOf("所有记录", "失效或不可见"), if (choice.unavailableOnly) 1 else 0) {
                choice = choice.copy(unavailableOnly = it == 1)
            }
        }
        item { Strong("时间") }
        item {
            Options(listOf("收藏日期", "导入日期"), if (choice.byImport) 1 else 0) {
                choice = choice.copy(byImport = it == 1, year = null, month = null)
            }
        }
        item {
            Options(listOf("全部年份") + years.map { if (it == 0) "日期未知" else it.toString() },
                years.indexOf(choice.year ?: -1) + 1) { choice = choice.copy(year = years.getOrNull(it - 1), month = null) }
        }
        if (choice.year != null && choice.year != 0) item {
            Options(listOf("全年") + (1..12).map { "$it 月" }, choice.month ?: 0) {
                choice = choice.copy(month = it.takeIf { m -> m > 0 })
            }
        }
        item { Options(listOf("最新在前", "早期在前"), if (choice.recentFirst) 0 else 1) { choice = choice.copy(recentFirst = it == 0) } }
        item {
            OutlinedTextField(term, { term = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("查找主题、专题或收藏夹") })
        }
        item { TextButton(onClick = { choice = choice.copy(theme = "") }) { Text("所有主题") } }
        items(options) { topic ->
            Row(Modifier.fillMaxWidth().clickable { choice = choice.copy(theme = topic) }.padding(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Strong(topic, 15, modifier = Modifier.weight(1f))
                if (choice.theme == topic) Glyph(Mark.DONE, Tide, 18.dp, "已选")
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), horizontalArrangement = space) {
        TextButton(onClick = { state.browse(Browse()) }) { Text("清除") }
        Button(onClick = { state.browse(choice) }, modifier = Modifier.weight(1f)) {
            Text(if (choice.theme.isBlank()) "应用筛选" else "查看 " + choice.theme.take(12))
        }
    }
}

@Composable
private fun ColumnScope.ItemDetails(model: InterestDeskState, item: Keepsake) {
    val c = LocalContext.current
    val saved = model.gallery?.index?.find(item) != null
    var title by remember(item) { mutableStateOf(item.displayTitle) }
    var topics by remember(item) { mutableStateOf(item.topics.joinToString("，")) }
    var note by remember(item) { mutableStateOf(item.note) }
    var track by remember(item) { mutableStateOf(item.tracking) }
    var confirming by remember { mutableStateOf(false) }
    val groups = remember(topics) {
        topics.split(',', '，', '、', '\n').map { it.trim() }.filter(String::isNotBlank).toSet()
    }
    val valid = groups.size <= 20 && groups.all { it.length <= 40 } && title.isNotBlank()
    val github = item.origin == Origin.GITHUB
    val repo = if (github && saved && !item.key.startsWith("past:") && Part.BLOG in LocalParts.current)
        TopicSources.repo(item.url) else null
    var planning by remember(item, repo) { mutableStateOf(false) }
    if (planning && repo != null) TopicDesk(remember(repo) { TopicDraft(repo, TopicSource.STARS) }) { planning = false }
    fun open(suffix: String = "") {
        val normal = ShareLinks.parse(item.url, item.imported)
        if (normal == null || normal.key != item.key) {
            model.hint("原始地址已失效。", true)
            return
        }
        try {
            c.startActivity(Intent(Intent.ACTION_VIEW, (normal.url + suffix).toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            model.hint("当前没有可打开该链接的应用。", true)
        } catch (_: SecurityException) {
            model.hint("系统未允许打开此链接。", true)
        }
    }
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = space) {
        Strong(item.displayTitle, 21, lines = 4)
        Small(listOf(item.origin.label, item.by, item.language, item.license, item.stars?.let { "$it Stars" }.orEmpty())
            .filter(String::isNotBlank).joinToString("  ·  "), Lime, lines = 4)
        if (item.unavailable) Notice("来源失效或上次完整同步时不再可见。本机备注和专题保留。", true)
        if (item.caption.isNotBlank()) Text(item.caption, color = Print)
        if (item.words.isNotEmpty()) Small(item.words.joinToString(" · "), lines = 4)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!item.key.startsWith("past:")) {
                OutlinedButton(onClick = { open() }) { Text(if (github) "仓库与 README" else "打开原文") }
                if (github) OutlinedButton(onClick = { open("/releases") }) { Text("版本发布页") }
            }
        }
        if (repo != null) OutlinedButton({ planning = true }, modifier = Modifier.fillMaxWidth()) {
            Text("加入选题工作台")
        }
        PanelBox(color = Paper, pad = 13) {
            if (saved) {
                Strong("收藏  ·  " + (item.saved?.toString() ?: "日期未知"), 15)
                Small("导入  ·  " + item.imported.whenImported())
            } else Small("添加时记为今天在 Litz 的收藏，不修改 GitHub Star。", Tide, lines = 3)
            item.published?.let { Small((if (github) "创建" else "发布") + "  ·  $it") }
            item.updated?.let { Small("最近推送  ·  $it") }
            Small("主题  ·  " + item.theme)
            if (item.folders.isNotEmpty()) Small("来源分组  ·  " + item.folders.joinToString("、"), lines = 6)
        }
        if (!github) OutlinedTextField(title, { title = it.take(180) }, Modifier.fillMaxWidth(),
            label = { Text("显示标题") }, maxLines = 3)
        OutlinedTextField(topics, { topics = it.take(840) }, Modifier.fillMaxWidth().testTag("interest-topics"),
            maxLines = 4, label = { Text("加入专题，用逗号分隔") })
        if (!valid) Small("请填写标题，每项最多 20 个专题，每个专题最多 40 个字符。", Copper)
        val existing = remember { model.cabinet.entries.flatMap { it.topics }.distinct().take(20) }
        if (existing.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState())) {
            existing.forEach { name ->
                TextButton(onClick = {
                    topics = (if (name in groups) groups - name else groups + name).joinToString("，")
                }) { Text(if (name in groups) "移出 $name" else "加入 $name") }
            }
        }
        OutlinedTextField(note, { note = it.take(2000) }, Modifier.fillMaxWidth().testTag("interest-note"),
            minLines = 2, maxLines = 6, label = { Text("本机备注") })
        if (github) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Strong("跟踪正式版本", 16)
                    Small("在动态中手动检查，不自动向外发送请求。", lines = 3)
                }
                Switch(checked = track, enabled = !item.unavailable || track, onCheckedChange = { track = it })
            }
        }
        if (saved) {
            if (!confirming) TextButton(onClick = { confirming = true }) { Text("移除本机收藏", color = Copper) }
            else PanelBox(color = SoftOrange, pad = 12) {
                Small("移除后本机备注和专题归属会一并删除。原平台收藏不变。", Copper, lines = 4)
                Row {
                    TextButton(onClick = { confirming = false }) { Text("保留") }
                    TextButton(onClick = { model.remove(item) }, enabled = model.busy.isBlank()) { Text("确认移除", color = Copper) }
                }
            }
        }
    }
    Button(onClick = {
        model.save(item.copy(localTitle = title.trim().takeUnless { it == item.title }.orEmpty(), note = note.trim(), topics = groups, tracking = track,
            edition = if (track) item.edition?.copy(unseen = false) else null))
    }, enabled = valid && model.busy.isEmpty(), modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
        Text(if (saved) "保存更改" else "收藏到本机")
    }
}

@Composable
private fun TopicDetail(model: InterestDeskState, stats: Portrait) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = space) {
        item {
            PanelBox(color = SoftPlum) {
                Strong(stats.topic, 22, Plum, lines = 2)
                Strong(stats.label + "  ·  置信度 ${stats.confidence} / 100", 15)
                Small("近 30 天 ${stats.recent} 条  ·  90 天 ${stats.quarter} 条  ·  一年 ${stats.lastYear} 条", lines = 3)
                Small("共 ${stats.days} 个不同收藏日，横跨 ${stats.years} 个年份，最近一次 ${stats.newest}。", lines = 4)
            }
        }
        item { Small("同一天的批量收藏降低权重。近期记录、跨月及跨年出现共同决定顺序。置信度衡量证据充分程度，缺页会降低它，不代表喜爱程度。", lines = 6) }
        item {
            Row {
                TextButton(onClick = { model.browse(Browse(theme = stats.topic)) }) { Text("查看全部") }
                TextButton(onClick = { model.hide(stats.topic) }) { Text("从时光中隐藏", color = Copper) }
            }
            Strong("参与判断的收藏", 16)
        }
        items(stats.items, key = { it.key }) { row ->
            PanelBox(color = Paper, pad = 14, click = { model.details(row) }) {
                Strong(row.displayTitle, 15, lines = 2)
                Small("${row.origin.label}  ·  ${row.saved}")
            }
        }
    }
}

@Composable
private fun ProfileControls(model: InterestDeskState) {
    val cabinet = model.cabinet
    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp), verticalArrangement = space) {
        Strong("只在本机分析", 20)
        Small("用收藏标题、标签与分组在设备上归类。没有读取浏览记录、点赞或收听历史。只根据有日期的可见收藏计算。", lines = 6)
        Small("兴趣结论按需计算，不另存画像。关闭后不再生成主题趋势，原收藏、检索和按日期回顾保留。", lines = 6)
        Button(onClick = { model.analysis(!cabinet.analyze) }, enabled = model.busy.isBlank()) {
            Text(if (cabinet.analyze) "关闭分析并清除画像" else "开启本机分析")
        }
        if (cabinet.hidden.isNotEmpty()) {
            Small("已隐藏  ·  " + cabinet.hidden.joinToString("、"), lines = 6)
            TextButton(onClick = { model.hide(null) }) { Text("恢复全部主题") }
        }
    }
}

@Composable
private fun Report(model: InterestDeskState, atlas: Atlas) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = space) {
        item {
            Section("本机空间", "添加来源") { model.openAdd() }
            Small("不同 GitHub 用户分别保存。分享与文件只导入当前空间。资料在本机加密保存，未纳入通用备份。", lines = 5)
        }
        itemsIndexed(atlas.spaces) { index, room ->
            PanelBox(color = if (index == atlas.current) SoftSea else Paper, pad = 14,
                click = { if (index != atlas.current) model.selectSpace(index) }) {
                Strong(room.name + if (index == atlas.current) "  ·  当前空间" else "", 16, Tide)
                Small("${room.entries.size} 条收藏")
            }
        }
        if (atlas.active.github.isNotBlank()) item {
            OutlinedButton(onClick = { model.openAdd(1) }) { Text("重新同步 Stars") }
        }
        item { Section("最近的来源检查") }
        if (atlas.active.imports.isEmpty()) item { Small("还没有导入记录。") }
        items(atlas.active.imports) { report ->
            PanelBox(color = Paper, pad = 14) {
                Strong(report.label, 16, lines = 2)
                Small(report.date.whenImported() + (if (report.pages > 0) "  ·  ${report.pages} 页" else "") +
                    "  ·  ${report.rows} 条  ·  跳过 ${report.skipped} 条")
                if (report.partial) {
                    Small(report.gap.ifBlank { "部分条目未能识别。" }, Copper, lines = 6)
                    report.lastFull?.let { Small("上次完整读取  ·  " + it.whenImported()) }
                } else Small("已读取本次可见内容", Tide)
                if (report.label.startsWith("B 站 · ")) TextButton(onClick = {
                    model.openAdd(2)
                    model.folder = report.label.substringAfter("B 站 · ")
                }) { Text("重新读取收藏夹") }
            }
        }
    }
}
