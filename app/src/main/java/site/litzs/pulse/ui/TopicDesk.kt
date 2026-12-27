package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.*
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.ReaderSchedule

@Composable
internal fun TopicDesk(seed: TopicDraft? = null, close: () -> Unit) {
    val session by BlogStudio.session.collectAsStateWithLifecycle()
    val c = LocalContext.current
    val parts = LocalParts.current
    val serviceRevision by ServiceProfile.revision.collectAsStateWithLifecycle()
    val available = Part.BLOG in parts && Part.BLOG.enabled(c)
    val studio = remember(session, serviceRevision) {
        session?.takeIf { !it.usingPhone || it.site == BlogStudio.phoneSite() }
    }
    if (!available || studio !== session) {
        LaunchedEffect(Unit) { close() }
        return
    }
    // An editor and its callbacks belong to exactly one authentication session.
    val openedWith = remember { studio }
    if (openedWith !== studio) {
        LaunchedEffect(Unit) {
            android.widget.Toast.makeText(c, "博客工作室会话已更改，请重新连接后打开选题。", android.widget.Toast.LENGTH_LONG).show()
            close()
        }
        return
    }
    val scope = rememberCoroutineScope()
    val state = remember { TopicDeskState(c, scope, studio) }
    val list = rememberLazyListState()
    val editing = state.editor
    LaunchedEffect(state) { state.load(seed) }
    if (studio != null) {
        val access by studio.topicPermission.collectAsStateWithLifecycle()
        LaunchedEffect(access) { if (access.denied) state.denyTopics() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { state.stop() }
    DisposableEffect(state) { onDispose { state.stop() } }
    fun back() {
        when {
            state.busy -> state.stop()
            editing != null -> if (seed != null && !editing.dirty) close() else state.finish()
            state.page != TopicPage.LIST -> state.page = TopicPage.LIST
            else -> close()
        }
    }
    LibrarySheet(
        if (editing == null) "选题工作台" else "编辑选题", ::back,
        sub = "GitHub Repo Insight", initiallyFull = true,
    ) {
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (editing != null) {
            key(editing) { TopicEditor(state, editing) }
            return@LibrarySheet
        }
        if (state.local == null) {
            if (state.warning.isNotBlank()) {
                Notice(state.warning, true)
                TextButton({ state.load(seed) }) { Text("重新读取本机副本") }
            }
            return@LibrarySheet
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TopicPage.entries.forEach { page ->
                FilterChip(selected = state.page == page, onClick = {
                    state.page = page
                    state.notice = ""
                    state.warning = ""
                }, label = { Text(page.label) }, enabled = !state.busy,
                    modifier = Modifier.testTag("topics-page-" + page.name))
            }
        }
        if (state.warning.isNotBlank()) Notice(state.warning, true)
        else if (state.notice.isNotBlank()) Small(state.notice, Tide)
        when (state.page) {
            TopicPage.LIST -> TopicLibrary(state, list)
            TopicPage.MANUAL -> ManualTopic(state)
            else -> TopicPicker(state)
        }
    }
}

@Composable
private fun TopicLibrary(state: TopicDeskState, list: LazyListState) {
    val pending = state.local.orEmpty()
    val combined = remember(state.local, state.remote) {
        val updates = pending.mapTo(hashSetOf()) { it.repo.lowercase() }
        pending + state.remote.orEmpty().map { it.draft }.filterNot { it.repo.lowercase() in updates }
    }
    val filter = state.filter
    val query = state.query
    val pendingIds = remember(pending) { pending.mapTo(hashSetOf()) { it.local } }
    val byId = remember(state.remote) { state.remote.orEmpty().associateBy { it.draft.id } }
    val rows = remember(combined, filter, query) {
        combined.filter {
            val included = when (filter) {
                1 -> it.fields.selected
                2 -> it.local in pendingIds
                3 -> it.fields.stage == TopicStage.WRITING
                4 -> it.fields.stage == TopicStage.ARCHIVED
                else -> true
            }
            included && (it.repo.contains(query.trim(), true) || it.fields.tag.contains(query.trim(), true))
        }
    }
    val scope = rememberCoroutineScope()
    fun resetPosition() { scope.launch { list.scrollToItem(0) } }
    LazyColumn(Modifier.fillMaxSize().testTag("topics-list"), state = list,
        verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            PanelBox(color = Navy, pad = 16) {
                val count = combined.count { it.fields.selected }
                Strong("下期已选 $count 个项目", 20, Ink, lines = 2)
                Spacer(Modifier.height(4.dp))
                val site = state.studio?.site?.removePrefix("https://")
                Small(when {
                    site == null -> "可离线记录。回到博客工作室登录后，再读取并同步选题。"
                    state.remote == null -> "$site · 当前只显示本机副本"
                    else -> "$site · 站点 ${state.remote.orEmpty().size} 条，本机待同步 ${pending.size} 条"
                }, Cloud, lines = 4)
                if (site != null) {
                    Spacer(Modifier.height(10.dp))
                    Button(state::refresh, enabled = !state.busy, colors = ButtonDefaults.buttonColors(Foam, Navy),
                        modifier = Modifier.fillMaxWidth().testTag("topics-refresh")) {
                        Text(if (state.remote == null) "读取站点选题" else "刷新站点选题")
                    }
                }
            }
        }
        item {
            Small("逐条确认后才同步。下期名单可在网页版工作室汇成草稿，私人笔记不会编入正文。", lines = 4)
        }
        if (combined.isEmpty()) {
            item {
                Notice("还没有选题。点上方「星标」或「雷达」挑选项目，也可以手填 GitHub 链接。")
            }
            return@LazyColumn
        }
        item {
            OutlinedTextField(query, { state.query = it.take(140); resetPosition() }, Modifier.fillMaxWidth(),
                singleLine = true, leadingIcon = { Glyph(Mark.SEARCH) }, placeholder = { Text("搜索仓库或标签") })
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("全部", "下期", "待同步", "写作中", "已归档").forEachIndexed { index, label ->
                    FilterChip(filter == index, { state.filter = index; resetPosition() }, { Text(label) })
                }
            }
        }
        if (rows.isEmpty()) item { Small("没有符合筛选的选题") }
        items(rows, key = { it.local }) { item ->
            val fields = item.fields
            val server = byId[item.id]
            PanelBox(color = if (fields.selected) SoftSea else Paper, pad = 14, click = {
                if (!state.busy) state.edit(item)
            }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Strong(item.repo, 17, Print, Modifier.weight(1f), lines = 3)
                    Glyph(Mark.NEXT, Quiet, 18.dp, "编辑选题")
                }
                Small(listOfNotNull(
                    if (fields.selected) "下期" else null, fields.stage.label,
                    fields.score?.let { "$it 分" }, fields.tag.takeIf { it.isNotBlank() }?.let { "#$it" },
                    if (item.local in pendingIds) "待同步" else "站点第 ${item.version} 版",
                ).joinToString("  ·  "), Tide, lines = 3)
                server?.dateLabel()?.let { Small(it, Quiet) }
                if (fields.summary.isNotBlank()) Small(fields.summary, Print, lines = 3)
                if (server != null && (server.drafts.isNotEmpty() || server.publishedIn.isNotEmpty()))
                    Small("相关草稿 ${server.drafts.size} 篇  ·  已发 ${server.publishedIn.size} 篇", Plum)
            }
        }
    }
}

@Composable
private fun ManualTopic(state: TopicDeskState) {
    val focus = LocalFocusManager.current
    val repo = remember(state.manual) { TopicSources.repo(state.manual) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Small("填写 owner/repo 或 GitHub 仓库首页的 HTTPS 地址，参数不会保留。", lines = 3)
        OutlinedTextField(state.manual, { state.manual = it }, Modifier.fillMaxWidth().testTag("topics-manual"),
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            label = { Text("GitHub 仓库") }, placeholder = { Text("owner/repo") },
            isError = state.manual.isNotBlank() && repo == null)
        if (state.manual.isNotBlank() && repo == null) Small("请检查仓库名、域名和链接格式。", Copper)
        if (repo != null) Strong(repo, lines = 3)
        Button({
            focus.clearFocus()
            state.pick(checkNotNull(repo), TopicSource.MANUAL)
        }, enabled = repo != null && !state.busy, modifier = Modifier.fillMaxWidth().testTag("topics-use-manual")) {
            Text("编辑选题")
        }
    }
}

internal enum class RadarMode(val label: String) { CURRENT("最新简报"), SAVED("简报收藏"), PASTE("粘贴链接"), RATED("我的评分") }

@Composable
private fun TopicPicker(state: TopicDeskState) {
    val app = LocalContext.current.applicationContext
    val parts = LocalParts.current
    val space by InterestVault.spaceRevision.collectAsStateWithLifecycle()
    val incoming by InterestVault.incomingRevision.collectAsStateWithLifecycle()
    val account by ReaderSchedule.accountsChanged.collectAsStateWithLifecycle()
    val stars = state.page == TopicPage.STARS
    val interests = Part.INTERESTS in parts && Part.INTERESTS.enabled(app)
    val rss = Part.READ_YOU in parts && Part.READ_YOU.enabled(app)
    val mode = state.radar ?: if (interests && rss) RadarMode.CURRENT else RadarMode.PASTE
    val pasted = !stars && mode == RadarMode.PASTE
    val current = !stars && mode == RadarMode.CURRENT
    var query by remember(stars, mode) { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var retry by remember { mutableIntStateOf(0) }
    // Re-key immediately on account/space changes, before a previous cache read can reach the UI.
    key(stars, mode, space, incoming, account, interests, rss, retry) {
        var rows by remember { mutableStateOf<List<String>?>(if (pasted) state.pastedRepos else null) }
        var note by remember { mutableStateOf("") }
        var scores by remember { mutableStateOf(emptyMap<String, Int>()) }
        var sourceAccount by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            list.scrollToItem(0)
            if (pasted) return@LaunchedEffect
            if (!interests || (current && !rss)) {
                note = if (!interests) "收藏夹已停用，可手填仓库或在雷达粘贴链接。" else "RSS 阅读已停用，可切换到简报收藏或粘贴链接。"
                rows = emptyList()
                return@LaunchedEffect
            }
            InterestSessions.register(currentCoroutineContext().job)
            try {
                val active = withContext(Dispatchers.IO) { InterestVault(app).load().active }
                if (!stars) scores = active.brief.scores
                if (current) {
                    val doc = withContext(Dispatchers.IO) { BriefSource.latestForCurrent(app) }
                    if (doc != null && BriefSource.isCurrentAccount(app, doc.account)) {
                        sourceAccount = doc.account
                        note = "本机缓存  ·  " + doc.title.ifBlank { doc.day?.toString().orEmpty() }
                        rows = TopicSources.issue(doc.digest)
                    } else {
                        note = "没有缓存的项目雷达。可先在 RSS 阅读打开一期，或在这里粘贴链接。"
                        rows = emptyList()
                    }
                } else {
                    val repos = withContext(Dispatchers.Default) {
                        when {
                            stars -> TopicSources.stars(active)
                            mode == RadarMode.RATED -> active.brief.scores.entries
                                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                                .mapNotNull { TopicSources.repo(it.key.removePrefix("g:")) }
                            else -> TopicSources.savedBrief(active)
                        }
                    }
                    note = active.name + "  ·  " + when {
                        stars -> "当前收藏夹的 GitHub Stars 和仓库收藏"
                        mode == RadarMode.RATED -> "本机项目评分，从高到低排列"
                        else -> "已在简报中收藏的仓库"
                    }
                    if (repos.isEmpty()) note += "。此来源暂时没有可选仓库。"
                    rows = repos
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                note = "暂时无法读取本机来源，请解锁后重试。"
                rows = emptyList()
            }
        }
        val filtered = remember(rows, query) { rows.orEmpty().filter { it.contains(query.trim(), true) } }
        LazyColumn(Modifier.fillMaxSize().testTag("topics-picker"), state = list,
            contentPadding = PaddingValues(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!stars) item {
                Column(Modifier.fillMaxWidth()) {
                    RadarMode.entries.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { option ->
                                FilterChip(mode == option, { state.radar = option }, { Text(option.label) },
                                    modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            if (pasted) item {
                OutlinedTextField(state.paste,
                    { raw ->
                        if (raw.length <= 65_536) {
                            state.paste = raw
                            state.pastedRepos = emptyList()
                            rows = emptyList()
                            note = ""
                        } else note = "内容超过 65,536 个字符，请分批粘贴。"
                    }, Modifier.fillMaxWidth().testTag("topics-paste"),
                    minLines = 3, maxLines = 6, label = { Text("粘贴多条雷达链接或 owner/repo") })
                Button({
                    focus.clearFocus()
                    query = ""
                    val input = state.paste
                    scope.launch {
                        val found = withContext(Dispatchers.Default) { TopicSources.pasted(input) }
                        if (state.paste == input) {
                            state.pastedRepos = found
                            rows = found
                            note = if (found.isEmpty()) "没有找到 GitHub 仓库，请检查链接。"
                                else "已在本机识别 ${found.size} 个不同仓库，请逐个点选。"
                        }
                    }
                }, enabled = state.paste.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("识别仓库") }
            }
            if (note.isNotBlank()) item { Small(note, lines = 4) }
            if (!pasted && rows?.isEmpty() == true) item {
                if (interests && (!current || rss)) TextButton({ retry++ }) { Text("重新读取本机来源") }
            }
            if (rows == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (!rows.isNullOrEmpty()) item {
                Small(if (scores.isEmpty()) "只带入仓库名，收藏备注和简报原文留在本机。"
                    else "新选题带入本机项目评分。已有选题保留原记录，确认同步后才发送到博客。", Tide, lines = 3)
                OutlinedTextField(query, { query = it.take(140) }, Modifier.fillMaxWidth(),
                    singleLine = true, placeholder = { Text("筛选 ${rows.orEmpty().size} 个仓库") })
                if (filtered.isEmpty()) Small("没有匹配的仓库")
            }
            items(filtered, key = { it }) { repo ->
                val score = scores[repoBriefKey(repo)]
                val known = state.local.orEmpty().any { it.repo.equals(repo, true) } ||
                    state.remote.orEmpty().any { it.draft.repo.equals(repo, true) }
                PanelBox(color = Paper, pad = 14, click = {
                    focus.clearFocus()
                    if (!pasted && (!Part.INTERESTS.enabled(app) || space != InterestVault.spaceRevision.value ||
                        (current && (!Part.READ_YOU.enabled(app) || !BriefSource.isCurrentAccount(app, sourceAccount.orEmpty()))))) {
                        retry++
                    } else state.pick(repo, if (stars) TopicSource.STARS else TopicSource.RADAR, score)
                }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Strong(repo, 16, modifier = Modifier.weight(1f), lines = 4)
                        if (score != null) Small("$score 分  ", Tide)
                        Small(if (known) "继续编辑" else "选用", Tide)
                        Glyph(Mark.NEXT, Tide, 17.dp)
                    }
                }
            }
        }
    }
}
