package site.litzs.pulse.interests

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.TopicDraft
import site.litzs.pulse.data.TopicFields
import site.litzs.pulse.data.RadarFeedback
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.widget.SourceSchedule
import site.litzs.pulse.rss.BRIEF_FEED_TITLE
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.ReaderImageCache
import site.litzs.pulse.rss.ReaderSession
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.ReadingStyle
import site.litzs.pulse.ui.*

/**
 * Native illustrated recommendation page for a locally cached GitHub daily briefing.
 * Illustrations reuse the current reader session's signed/cache loading under its
 * display settings; explicit local save/ignore feedback never uploads history or preferences
 * and never writes back to GitHub.
 */
@Composable
internal fun BriefDesk(
    document: BriefDocument,
    close: () -> Unit,
    accountCurrent: () -> Boolean = { true },
    onAtlasChanged: (Atlas) -> Unit = {},
    session: ReaderSession? = null,
    style: ReadingStyle? = null,
    radar: ((String) -> RadarFeedback)? = null,
) {
    val c = LocalContext.current
    val parts = LocalParts.current
    val partRevision by Part.revision.collectAsStateWithLifecycle()
    if (Part.INTERESTS !in parts || Part.READ_YOU !in parts ||
        !remember(c, partRevision) { Part.INTERESTS.enabled(c) && Part.READ_YOU.enabled(c) }) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val scope = rememberCoroutineScope()
    val briefList = rememberLazyListState()
    val vault = remember(c) { InterestVault(c) }
    var atlas by remember { mutableStateOf<Atlas?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loadIssue by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var undoable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var original by remember(document.account, document.entryId) { mutableStateOf(true) }
    var jump by remember { mutableIntStateOf(0) }
    var directory by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var scoring by remember { mutableStateOf<BriefItem?>(null) }
    var feedback by remember { mutableStateOf<BriefItem?>(null) }
    var topic by remember(document.account, document.entryId) { mutableStateOf<TopicDraft?>(null) }
    val canPlan = Part.BLOG in parts && remember(c, partRevision) { Part.BLOG.enabled(c) }
    val space by InterestVault.spaceRevision.collectAsStateWithLifecycle()
    val initialSpace = remember { space }
    fun activeSpace() = accountCurrent() && initialSpace == InterestVault.spaceRevision.value &&
        Part.INTERESTS.enabled(c) && Part.READ_YOU.enabled(c)
    fun openTopic(item: BriefItem, score: Int?) {
        if (activeSpace() && Part.BLOG.enabled(c)) TopicSources.repo(item.repo)?.let {
            topic = TopicDraft(it, TopicSource.RADAR, TopicFields(score = score))
        }
    }
    val accountRevision by ReaderSchedule.accountsChanged.collectAsStateWithLifecycle()
    val briefSession = session?.takeIf { it.account == document.account }
    val mediaAccountCurrent: () -> Boolean =
        if (session != null && briefSession == null) ({ false }) else accountCurrent
    val readingStyle = when {
        style != null -> style
        briefSession != null -> briefSession.shelf.collectAsStateWithLifecycle().value.style
        else -> key(document.account) {
            produceState(
                ReadingStyle(showImage = false, autoImages = false),
                c,
                document.account,
            ) {
                value = withContext(Dispatchers.IO) {
                    runCatching { BriefSource.loadStyle(c, document.account) }.getOrDefault(ReadingStyle())
                }
            }
        }.value
    }
    val pictures = remember(c, document.account) { ReaderImageCache(c.cacheDir, document.account) }
    DisposableEffect(pictures) { onDispose { pictures.close() } }
    LaunchedEffect(accountRevision, space) { if (!activeSpace()) close() }
    LaunchedEffect(retry) {
        atlas = null
        loadIssue = ""
        try {
            atlas = withContext(Dispatchers.IO) { vault.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadIssue = "暂时无法读取本机推荐状态，请稍后重试"
        }
    }
    val current = atlas
    val active = current?.active
    val state = active?.brief ?: BriefState()
    val plan = remember(document.digest, current) {
        planBrief(document.digest.items, active?.entries.orEmpty(), active?.brief ?: BriefState())
    }
    val full = remember(document.digest) { originalBrief(document.digest.items) }
    // A lazy interval can be evaluated while its parent is recomposing. Keep each row
    // and its optional reason together so switching modes never indexes the other list.
    val showingOriginal = original
    val rows: List<Pair<BriefItem, BriefPick?>> = remember(showingOriginal, full, plan) {
        if (showingOriginal) full.map { it to null } else plan.picks.map { it.item to it }
    }

    fun fail(message: String) {
        notice = message
        undoable = false
    }

    suspend fun checkedVault(): Atlas {
        val snapshot = current ?: throw StaleInterestSnapshot()
        val fresh = vault.load()
        if (!activeSpace() || fresh.revision != snapshot.revision ||
            fresh.active.github != snapshot.active.github || fresh.active.brief != snapshot.active.brief)
            throw StaleInterestSnapshot()
        return fresh
    }

    fun rate(item: BriefItem, score: Int?, create: Boolean) {
        if (busy || !activeSpace()) return
        busy = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    val fresh = checkedVault()
                    val next = fresh.active.brief.rate(item.repo, score)
                    if (next == fresh.active.brief) fresh else vault.save(fresh.change(fresh.active.copy(brief = next)))
                }
                if (!activeSpace()) return@launch
                atlas = updated
                onAtlasChanged(updated)
                scoring = null
                undoable = false
                notice = if (score == null) "已清除本机项目评分" else "本机已保存  ·  $score / 10 分"
                if (create) openTopic(item, score)
            } catch (e: CancellationException) {
                throw e
            } catch (_: StaleInterestSnapshot) {
                scoring = null
                fail("本机选题状态已变化，请核对后重新评分。")
                retry++
            } catch (_: Exception) {
                scoring = null
                fail("项目评分未保存，请检查本机存储后重试。")
            } finally {
                busy = false
            }
        }
    }

    fun record(item: BriefItem, pick: BriefPick?, save: Boolean) {
        if (busy) return
        if (!accountCurrent()) {
            fail("当前 RSS 账号或本机缓存已变化，请重新打开日报。")
            return
        }
        if (!Part.INTERESTS.enabled(c)) {
            fail("收藏夹已停用，本次未保存。")
            return
        }
        val target = if (save) BriefDisposition.SAVED else BriefDisposition.IGNORED
        if (state.disposition(item.key) == target) {
            notice = if (save) "已收藏" else "已忽略"
            undoable = false
            return
        }
        busy = true
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { checkedVault() }
                val activeNow = fresh.active
                val bucket = pick?.bucket ?: briefBucket(item, activeNow.entries, activeNow.brief)
                val at = System.currentTimeMillis()
                val next = if (save) activeNow.brief.save(item, bucket, at)
                else activeNow.brief.ignore(item, bucket, at)
                if (next == activeNow.brief) {
                    notice = if (save) "已收藏" else "已忽略"
                    undoable = false
                    return@launch
                }
                val updated = withContext(Dispatchers.IO) {
                    if (!activeSpace()) throw StaleInterestSnapshot()
                    vault.save(fresh.change(activeNow.copy(brief = next)))
                }
                if (!activeSpace()) return@launch
                atlas = updated
                onAtlasChanged(updated)
                notice = (if (save) "已收藏" else "已忽略，减少同类推荐") + " · 可撤销"
                undoable = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: StaleInterestSnapshot) {
                fail("另一个窗口已更新推荐状态，请重试。")
                retry++
            } catch (_: Exception) {
                fail("无法保存本次选择，推荐状态未更改。")
            } finally {
                busy = false
            }
        }
    }

    fun undo() {
        if (busy) return
        if (!accountCurrent()) {
            fail("当前 RSS 账号或本机缓存已变化，请重新打开日报。")
            return
        }
        if (!Part.INTERESTS.enabled(c)) {
            fail("收藏夹已停用，本次未保存。")
            return
        }
        busy = true
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { checkedVault() }
                val activeNow = fresh.active
                val next = activeNow.brief.undoLast()
                if (next == activeNow.brief) {
                    notice = "没有可撤销的操作"
                    undoable = false
                    return@launch
                }
                val updated = withContext(Dispatchers.IO) {
                    if (!activeSpace()) throw StaleInterestSnapshot()
                    vault.save(fresh.change(activeNow.copy(brief = next)))
                }
                if (!activeSpace()) return@launch
                atlas = updated
                onAtlasChanged(updated)
                notice = "已撤销刚才的收藏或忽略"
                undoable = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: StaleInterestSnapshot) {
                fail("另一个窗口已更新推荐状态，请重试。")
                retry++
            } catch (_: Exception) {
                fail("无法撤销，本次选择仍保留。")
            } finally {
                busy = false
            }
        }
    }

    ReturnDialog(close, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        PanelSystemBars(lightTop = true)
        Column(
            Modifier.fillMaxSize().background(Paper).safeDrawingPadding().testTag("brief-page"),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(close, Modifier.size(48.dp)) {
                    Glyph(Mark.BACK, Navy, 21.dp, "返回")
                }
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Strong(BRIEF_FEED_TITLE, 20, Navy, lines = 2)
                    Small(
                        listOfNotNull(
                            if (original) "全部原刊" else "本机精选",
                            document.day?.toString(),
                            document.title.takeUnless { it.isBlank() || it == document.feedTitle },
                        ).joinToString("  ·  "),
                        lines = 2,
                    )
                }
                if (current != null && full.isNotEmpty()) {
                    TextButton({ directory = true }, Modifier.heightIn(min = 48.dp).testTag("brief-directory")) {
                        Text("目录 · ${full.size}", color = Tide)
                    }
                }
            }
            if (current == null) {
                if (loadIssue.isNotBlank()) {
                    Notice(loadIssue, true)
                    TextButton({ retry++ }, Modifier.heightIn(min = 48.dp)) { Text("重试") }
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                return@Column
            }
            if (notice.isNotBlank()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 17.dp, vertical = 2.dp)
                        .clip(RoundedCornerShape(16.dp)).background(SoftSea)
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Small(notice, Tide, Modifier.weight(1f).padding(vertical = 4.dp), lines = 3)
                    if (undoable) {
                        TextButton(
                            { undo() },
                            Modifier.heightIn(min = 48.dp).testTag("brief-undo"),
                            enabled = !busy,
                        ) {
                            Text("撤销")
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = 17.dp).height(4.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxSize(), color = Tide)
            }
            LaunchedEffect(original) {
                val destination = jump
                jump = 0
                briefList.scrollToItem(destination)
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().testTag("brief-list"),
                state = briefList,
                contentPadding = PaddingValues(start = 17.dp, end = 17.dp, bottom = 30.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                item(key = "brief-head") {
                    PanelBox(Modifier.testTag(if (showingOriginal) "brief-all-head" else "brief-quota"), color = Navy, pad = 15) {
                        Strong("本期图文推荐", 21, Panel)
                        Small(if (showingOriginal) "全部原刊 ${full.size} 项  ·  按原文顺序，重复项目已合并"
                            else "本机精选 ${rows.size} 项  ·  按收藏与忽略调整", Cloud, lines = 3)
                        if (!showingOriginal && rows.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                if (plan.count(BriefBucket.FRESH) > 0)
                                    Tag("新发现 ${plan.count(BriefBucket.FRESH)}", Tide, SoftSea)
                                if (plan.count(BriefBucket.PREFERENCE) > 0)
                                    Tag("常看主题 ${plan.count(BriefBucket.PREFERENCE)}", Lime, SoftBlue)
                                if (plan.count(BriefBucket.HOT) > 0)
                                    Tag("热门 ${plan.count(BriefBucket.HOT)}", Apricot, SoftOrange)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton({ original = !showingOriginal }, Modifier.weight(1f, fill = false)
                                .heightIn(min = 48.dp).testTag(if (showingOriginal) "brief-all-back" else "brief-all-open")) {
                                Text(if (showingOriginal) "本机精选 · ${plan.picks.size}" else "查看全部原刊 · ${full.size}", color = Foam)
                            }
                            TextButton({ help = true }, Modifier.heightIn(min = 48.dp).testTag("brief-help")) {
                                Text("说明", color = Foam)
                            }
                        }
                    }
                }
                if (rows.isEmpty()) item {
                    Notice(if (showingOriginal) "这一期没有可显示的条目。" else "本期精选都已处理，可以切换到全部原刊。")
                }
                rows.forEachIndexed { index, (row, pick) ->
                    val score = state.scores[repoBriefKey(row.repo)]
                    item(key = "brief-card-$index-${row.key}") {
                        BriefCard(
                            index, row, pick, state.disposition(row.key), busy, pictures, briefSession,
                            document.account, mediaAccountCurrent, readingStyle, score,
                            onScore = { scoring = row },
                            onFeedback = { feedback = row },
                            onSave = { record(row, pick, true) },
                            onIgnore = { record(row, pick, false) },
                            onPlan = if (canPlan) ({ openTopic(row, score) }) else null,
                        )
                    }
                }
            }
        }
    }
    if (directory) BriefDirectory(full, { directory = false }) { index ->
        directory = false
        if (original) scope.launch { briefList.scrollToItem(index + 1) }
        else {
            jump = index + 1
            original = true
        }
    }
    scoring?.let { item ->
        ProjectRating(item.repo, state.scores[repoBriefKey(item.repo)], busy, canPlan,
            close = { if (!busy) scoring = null }, save = { score, create -> rate(item, score, create) })
    }
    feedback?.let { item ->
        val binding by SourceSchedule.bindingRevision.collectAsStateWithLifecycle()
        val service by ServiceProfile.revision.collectAsStateWithLifecycle()
        val ticket by RssRequests.reading.generation.collectAsStateWithLifecycle()
        val generation = listOf(binding, service, ticket, accountRevision, space)
        val opened = remember { generation }
        if (generation != opened || !activeSpace()) {
            LaunchedEffect(Unit) {
                feedback = null
                fail("已切换账号或服务，请重新打开题材反馈核对评分。")
            }
            return@let
        }
        val client = remember(document.account, item.repo) {
            radar?.invoke(item.repo) ?: RadarFeedback(c, document.account, item.repo)
        }
        TopicFeedback(item.repo, client, { activeSpace() }) { feedback = null }
    }
    if (canPlan) topic?.let { TopicDesk(it) { topic = null } }
    LaunchedEffect(canPlan) { if (!canPlan) topic = null }
    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("简报说明") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("默认显示全部原刊。本机精选最多 10 项，只在设备上计算，收藏或忽略后自动补位，可以撤销。")
                    Text("项目评分保存在本机收藏夹，可带入选题。打开题材反馈时用仓库名查询分类，确认发送后才会修改后续雷达偏好。")
                    Text("插图沿用 RSS 阅读的图片开关。可按需加载，点开后双指缩放。")
                }
            },
            confirmButton = {
                TextButton({ help = false }, Modifier.heightIn(min = 48.dp)) { Text("知道了") }
            },
        )
    }
}

@Composable
private fun BriefCard(
    index: Int,
    item: BriefItem,
    pick: BriefPick?,
    disposition: BriefDisposition,
    busy: Boolean,
    pictures: ReaderImageCache,
    session: ReaderSession?,
    account: String,
    accountCurrent: () -> Boolean,
    style: ReadingStyle,
    score: Int?,
    onScore: () -> Unit,
    onFeedback: () -> Unit,
    onSave: () -> Unit,
    onIgnore: () -> Unit,
    onPlan: (() -> Unit)?,
) {
    val c = LocalContext.current
    val display = if (item.kind == BriefItemKind.REPOSITORY) item.repo else item.title
    PanelBox(Modifier.testTag("brief-item-$index"), pad = 14) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Badge(
                if (item.kind == BriefItemKind.REPOSITORY) Mark.GRID else Mark.NOTE,
                if (item.kind == BriefItemKind.REPOSITORY) Lime else Plum,
                if (item.kind == BriefItemKind.REPOSITORY) SoftBlue else SoftPlum,
                38.dp,
            )
            Column(Modifier.weight(1f)) {
                Small(
                    listOfNotNull(
                        item.serial?.toString()?.padStart(2, '0') ?: (index + 1).toString().padStart(2, '0'),
                        if (item.kind == BriefItemKind.REPOSITORY) "仓库" else "文章",
                    ).joinToString("  ·  "),
                    Tide, lines = 2,
                )
                if (item.section.isNotBlank()) {
                    Small(item.section, Tide, lines = 1, modifier = Modifier.testTag("brief-section-$index"))
                }
                Strong(
                    if (item.kind == BriefItemKind.REPOSITORY) display else item.title,
                    17, Print, Modifier.fillMaxWidth().testTag("brief-title-$index"), lines = Int.MAX_VALUE,
                )
                if (item.tagline.isNotBlank()) {
                    Small(item.tagline, Print, lines = Int.MAX_VALUE, modifier = Modifier.padding(top = 2.dp))
                }
            }
        }
        if (pick != null) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Tag("推荐 · " + pick.bucket.label, Tide, SoftSea)
            }
            Small(
                "推荐理由  ·  " + pick.reason,
                Tide, lines = 3,
                modifier = Modifier.padding(top = 5.dp).testTag("brief-reason-$index"),
            )
        }
        if (disposition == BriefDisposition.SAVED) {
            Tag("已收藏", Tide, SoftSea)
        } else if (disposition == BriefDisposition.IGNORED) {
            Tag("已忽略", Copper, SoftOrange)
        }
        if (style.showImage && (item.image.isNotBlank() || item.caption.isNotBlank())) {
            Spacer(Modifier.height(9.dp))
            BriefFigure(session, pictures, account, accountCurrent, item.image, item.caption, index, style)
        }
        if (item.summary.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                item.summary, color = Print, fontSize = 14.sp, lineHeight = 21.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.fillMaxWidth().testTag("brief-summary-$index"),
            )
        }
        Spacer(Modifier.height(7.dp))
        if (item.kind == BriefItemKind.REPOSITORY && TopicSources.repo(item.repo) == item.repo) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(onScore, Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-rate-$index"),
                    enabled = !busy, contentPadding = PaddingValues(4.dp)) {
                    Text(if (score == null) "项目评分" else "已评 $score 分")
                }
                FilledTonalButton(onFeedback, Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-feedback-$index"),
                    enabled = !busy, contentPadding = PaddingValues(4.dp)) { Text("题材反馈") }
                if (onPlan != null)
                    Button(onPlan, Modifier.weight(1f).heightIn(min = 48.dp).testTag("brief-plan-$index")
                        .semantics { contentDescription = "加入选题 $display" },
                        enabled = !busy, contentPadding = PaddingValues(4.dp)) { Text("加入选题") }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (item.kind == BriefItemKind.REPOSITORY && item.url.startsWith("https://github.com/")) {
                TextButton(
                    { visit(c, item.url) },
                    Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = "查看仓库 $display" },
                ) { Text("查看仓库") }
            }
            TextButton(
                onSave,
                Modifier.heightIn(min = 48.dp).testTag("brief-save-$index")
                    .semantics { contentDescription = "收藏 $display" },
                enabled = !busy && disposition != BriefDisposition.SAVED,
            ) { Text(if (disposition == BriefDisposition.SAVED) "已收藏" else "收藏") }
            TextButton(
                onIgnore,
                Modifier.heightIn(min = 48.dp).testTag("brief-ignore-$index")
                    .semantics { contentDescription = "忽略 $display" },
                enabled = !busy && disposition != BriefDisposition.IGNORED,
            ) { Text(if (disposition == BriefDisposition.IGNORED) "已忽略" else "忽略") }
        }
    }
}
