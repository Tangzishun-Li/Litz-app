package site.litzs.pulse.interests

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
 * Native issue reader. Each published occurrence keeps its own position and content.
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
    initialItem: Int? = null,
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
    val rows = remember(document.digest) { document.digest.items }
    // The issue line occupies list position zero. The directory uses zero-based row positions.
    val briefList = rememberLazyListState(initialFirstVisibleItemIndex = initialItem?.let { it + 1 } ?: 0)
    val vault = remember(c) { InterestVault(c) }
    var atlas by remember { mutableStateOf<Atlas?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loadIssue by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var undoable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var directory by remember { mutableStateOf(false) }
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
            loadIssue = "暂时无法读取收藏和评分，请稍后重试"
        }
    }
    val current = atlas
    val state = current?.active?.brief ?: BriefState()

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

    fun record(item: BriefItem, save: Boolean) {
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
                val (fresh, bucket) = withContext(Dispatchers.IO) {
                    val snapshot = checkedVault()
                    // Preserve the existing local undo format without ranking the issue.
                    snapshot to briefBucket(item, snapshot.active.entries, snapshot.active.brief)
                }
                val activeNow = fresh.active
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
                notice = (if (save) "已收藏" else "已忽略") + " · 可撤销"
                undoable = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: StaleInterestSnapshot) {
                fail("收藏状态已更新，请重试。")
                retry++
            } catch (_: Exception) {
                fail("本次选择未保存，请重试。")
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
                fail("收藏状态已更新，请重试。")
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
                Strong(BRIEF_FEED_TITLE, 18, Navy, Modifier.weight(1f).testTag("brief-name"), lines = 2)
                if (current != null && rows.isNotEmpty()) {
                    TextButton({ directory = true }, Modifier.heightIn(min = 48.dp).testTag("brief-directory")) {
                        Text("目录", color = Tide)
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
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().testTag("brief-list"),
                state = briefList,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 30.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                item(key = "brief-head") {
                    Small(document.issueLine(rows.size), Quiet, Modifier.fillMaxWidth()
                        .padding(horizontal = 8.dp).testTag("brief-all-head"), lines = Int.MAX_VALUE)
                }
                if (rows.isEmpty()) item { Notice("本期暂无条目") }
                itemsIndexed(rows, key = { index, row -> "brief-card-$index-${row.key}" }) { index, row ->
                    BriefSectionTitle(rows, index)
                    val score = state.scores[repoBriefKey(row.repo)]
                    BriefCard(
                        index, row, state.disposition(row.key), busy, pictures, briefSession,
                        document.account, mediaAccountCurrent, readingStyle, score,
                        onScore = { scoring = row },
                        onFeedback = { feedback = row },
                        onSave = { record(row, true) },
                        onIgnore = { record(row, false) },
                        onPlan = if (canPlan) ({ openTopic(row, score) }) else null,
                    )
                }
            }
        }
    }
    if (directory) BriefDirectory(rows, { directory = false }) { index ->
        directory = false
        scope.launch { briefList.scrollToItem(index + 1) }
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
}

internal fun BriefDocument.issueLine(count: Int): String {
    val edition = BriefSource.displayIssueTitle(title.trim()).removePrefix(BRIEF_FEED_TITLE)
        .trimStart(' ', '·', '｜', '|', ':', '：', '-', '—')
    return listOfNotNull(
        day?.toString()?.takeUnless { it in edition },
        edition.takeIf(String::isNotBlank),
        "全部原刊 $count 项",
    ).joinToString("  ·  ")
}

@Composable
internal fun BriefSectionTitle(rows: List<BriefItem>, index: Int, preview: Boolean = false) {
    val title = rows[index].section
    if (title.isBlank() || title == "简报" || rows.getOrNull(index - 1)?.section == title) return
    Strong(title, 14, Tide, Modifier.fillMaxWidth().padding(start = 6.dp, top = 4.dp, bottom = 6.dp)
        .testTag(if (preview) "discovery-section-$index" else "brief-section-$index").semantics { heading() }, lines = Int.MAX_VALUE)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BriefCard(
    index: Int,
    item: BriefItem,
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
    PanelBox(Modifier.testTag("brief-item-$index"), pad = 13) {
        BriefItemHeading(item, index)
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
        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = Line)
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val action = Modifier.heightIn(min = 48.dp)
            val inset = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            if (item.kind == BriefItemKind.REPOSITORY && TopicSources.repo(item.repo) == item.repo) {
                FilledTonalButton(onScore, action.testTag("brief-rate-$index"),
                    enabled = !busy, contentPadding = inset) {
                    Text(if (score == null) "项目评分" else "已评 $score 分")
                }
                FilledTonalButton(onFeedback, action.testTag("brief-feedback-$index"),
                    enabled = !busy, contentPadding = inset) { Text("题材反馈") }
                if (onPlan != null) {
                    Button(onPlan, action.testTag("brief-plan-$index")
                        .semantics { contentDescription = "加入选题 $display" },
                        enabled = !busy, contentPadding = inset) { Text("加入选题") }
                }
            }
            if (item.kind == BriefItemKind.REPOSITORY && item.url.startsWith("https://github.com/")) {
                TextButton({ visit(c, item.url) }, action.semantics { contentDescription = "查看仓库 $display" },
                    contentPadding = inset) { Text("查看仓库") }
            }
            TextButton(
                onSave, action.testTag("brief-save-$index").semantics { contentDescription = "收藏 $display" },
                enabled = !busy && disposition != BriefDisposition.SAVED, contentPadding = inset,
            ) { Text(if (disposition == BriefDisposition.SAVED) "已收藏" else "收藏") }
            TextButton(
                onIgnore, action.testTag("brief-ignore-$index").semantics { contentDescription = "忽略 $display" },
                enabled = !busy && disposition != BriefDisposition.IGNORED, contentPadding = inset,
            ) { Text(if (disposition == BriefDisposition.IGNORED) "已忽略" else "忽略") }
        }
    }
}

@Composable
internal fun BriefItemHeading(item: BriefItem, index: Int, preview: Boolean = false) {
    val title = item.repo.ifBlank { item.title }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top) {
        Strong((item.serial ?: index + 1).toString().padStart(2, '0'), 14, Tide,
            Modifier.padding(top = 1.dp))
        Strong(title, 16, Navy, Modifier.weight(1f)
            .testTag(if (preview) "discovery-title-$index" else "brief-title-$index")
            .semantics { heading() }, lines = if (preview) 2 else Int.MAX_VALUE)
    }
    val description = item.tagline.ifBlank { if (preview) item.summary else "" }
    if (description.isNotBlank()) {
        Text(description, color = Quiet, fontSize = 14.sp, lineHeight = 20.sp,
            maxLines = if (preview) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(top = 3.dp))
    }
}
