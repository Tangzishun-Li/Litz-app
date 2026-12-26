package site.litzs.pulse.interests

import android.content.Context
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.rss.BRIEF_FEED_TITLE
import site.litzs.pulse.rss.BriefSource
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.GatewayImages
import site.litzs.pulse.rss.ReaderImageCache
import site.litzs.pulse.rss.ReaderSession
import site.litzs.pulse.rss.ReaderSchedule
import site.litzs.pulse.rss.ReadingStyle
import site.litzs.pulse.widget.SourceSchedule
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
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val briefList = rememberLazyListState()
    val vault = remember(c) { InterestVault(c) }
    var atlas by remember { mutableStateOf<Atlas?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loadIssue by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var undoable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var topic by remember(document.account, document.entryId) { mutableStateOf<TopicDraft?>(null) }
    val canPlan = Part.BLOG in LocalParts.current
    fun plan(item: BriefItem) {
        if (accountCurrent() && Part.INTERESTS.enabled(c) && Part.READ_YOU.enabled(c) && Part.BLOG.enabled(c))
            TopicSources.repo(item.repo)?.let { topic = TopicDraft(it, TopicSource.RADAR) }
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
    LaunchedEffect(accountRevision) { if (!accountCurrent()) close() }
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
    val picks = remember(plan) { plan.picks.associateBy { it.item.key } }
    val allSections = remember(document.digest.sections) {
        val seen = linkedSetOf<String>()
        document.digest.sections.mapNotNull { section ->
            val items = section.items.filter { seen.add(it.key) }
            if (items.isEmpty()) null else section.copy(items = items)
        }
    }

    fun fail(message: String) {
        notice = message
        undoable = false
    }

    fun record(item: BriefItem, pick: BriefPick?, save: Boolean) {
        if (busy) return
        if (!accountCurrent()) {
            fail("当前 RSS 账号或本机缓存已变化，请重新打开日报。")
            return
        }
        if (!Part.INTERESTS.enabled(c)) {
            fail("兴趣馆已停用，本次未保存。")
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
                val fresh = withContext(Dispatchers.IO) { vault.load() }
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
                    vault.save(fresh.change(activeNow.copy(brief = next)))
                }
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
            fail("兴趣馆已停用，本次未保存。")
            return
        }
        busy = true
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { vault.load() }
                val activeNow = fresh.active
                val next = activeNow.brief.undoLast()
                if (next == activeNow.brief) {
                    notice = "没有可撤销的操作"
                    undoable = false
                    return@launch
                }
                val updated = withContext(Dispatchers.IO) {
                    vault.save(fresh.change(activeNow.copy(brief = next)))
                }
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
                IconButton({ if (original) original = false else close() }, Modifier.size(48.dp)) {
                    Glyph(Mark.BACK, Navy, 21.dp, if (original) "返回推荐" else "返回")
                }
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Strong(BRIEF_FEED_TITLE, 20, Navy, lines = 2)
                    Small(
                        listOfNotNull(
                            if (original) "全部原刊" else "每日简报图文推荐",
                            document.day?.toString(),
                            document.title.takeUnless { it.isBlank() || it == document.feedTitle },
                        ).joinToString("  ·  "),
                        lines = 2,
                    )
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
                briefList.scrollToItem(0)
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().testTag("brief-list"),
                state = briefList,
                contentPadding = PaddingValues(start = 17.dp, end = 17.dp, bottom = 30.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                if (!original) {
                    item(key = "brief-head") {
                        PanelBox(color = Navy, pad = 17, modifier = Modifier.testTag("brief-quota")) {
                            Strong("本期图文推荐", 22, Panel)
                            Small(
                                "共 ${plan.picks.size} 条 · 按你的收藏与忽略在本机调整",
                                Cloud, lines = 2,
                            )
                            if (plan.picks.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    if (plan.count(BriefBucket.FRESH) > 0)
                                        Tag("新发现 ${plan.count(BriefBucket.FRESH)}", Tide, SoftSea)
                                    if (plan.count(BriefBucket.PREFERENCE) > 0)
                                        Tag("常看主题 ${plan.count(BriefBucket.PREFERENCE)}", Lime, SoftBlue)
                                    if (plan.count(BriefBucket.HOT) > 0)
                                        Tag("热门 ${plan.count(BriefBucket.HOT)}", Apricot, SoftOrange)
                                }
                            }
                            Spacer(Modifier.height(7.dp))
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TextButton(
                                    { help = true },
                                    Modifier.heightIn(min = 48.dp).testTag("brief-help"),
                                ) { Text("说明", color = Foam) }
                                TextButton(
                                    { original = true },
                                    Modifier.heightIn(min = 48.dp).testTag("brief-all-open"),
                                ) { Text("查看全部原刊", color = Foam) }
                            }
                        }
                    }
                    if (plan.picks.isEmpty()) item(key = "brief-empty") {
                        Notice("本期可推荐的条目都已处理，可查看全部原刊或撤销刚才的操作。")
                    }
                    plan.picks.forEachIndexed { index, pick ->
                        val row = pick.item
                        item(key = "brief-card-$index-${row.key}") {
                            BriefCard(
                                index = index,
                                item = row,
                                pick = pick,
                                disposition = state.disposition(row.key),
                                busy = busy,
                                pictures = pictures,
                                session = briefSession,
                                account = document.account,
                                accountCurrent = mediaAccountCurrent,
                                style = readingStyle,
                                onSave = { record(row, pick, true) },
                                onIgnore = { record(row, pick, false) },
                                onPlan = if (canPlan) ({ plan(row) }) else null,
                            )
                        }
                    }
                } else {
                    item(key = "brief-all-head") {
                        PanelBox(Modifier.testTag("brief-all-head"), color = SoftSea, pad = 15) {
                            Strong("全部原刊", 20, Tide)
                            Small("按原日报顺序显示；重复条目已合并。收藏、忽略和撤销仍会更新本期推荐。", lines = 3)
                            TextButton(
                                { original = false },
                                Modifier.heightIn(min = 48.dp).testTag("brief-all-back"),
                            ) { Text("返回推荐") }
                        }
                    }
                    if (allSections.isEmpty()) item { Notice("这一期没有可显示的条目。") }
                    var cardIndex = 0
                    allSections.forEach { section ->
                        item(key = "section-title-${cardIndex}-${section.title}") {
                            Section(section.title)
                        }
                        section.items.forEach { row ->
                            val index = cardIndex++
                            item(key = "brief-card-$index-${row.key}") {
                                BriefCard(
                                    index = index,
                                    item = row,
                                    pick = picks[row.key],
                                    disposition = state.disposition(row.key),
                                    busy = busy,
                                    pictures = pictures,
                                    session = briefSession,
                                    account = document.account,
                                    accountCurrent = mediaAccountCurrent,
                                    style = readingStyle,
                                    onSave = { record(row, picks[row.key], true) },
                                    onIgnore = { record(row, picks[row.key], false) },
                                    onPlan = if (canPlan) ({ plan(row) }) else null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (canPlan) topic?.let { TopicDesk(it) { topic = null } }
    LaunchedEffect(canPlan) { if (!canPlan) topic = null }
    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text("简报说明") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("收藏或忽略后会补充下一条，可撤销。只在设备上计算，不上传历史或偏好，不写回 GitHub；离线也可操作，失败可再次点按重试。")
                    Text("日报保存在本机 RSS 缓存；收藏、忽略和撤销随当前兴趣馆空间加密保存，不修改 GitHub Star 或原订阅。")
                    Text("插图沿用 RSS 阅读的图片开关；关闭自动载入时可在图注上方按需载入。")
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
                    Small(item.tagline, Print, lines = 3, modifier = Modifier.padding(top = 2.dp))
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
            if (onPlan != null && item.kind == BriefItemKind.REPOSITORY)
                TextButton(onPlan, Modifier.heightIn(min = 48.dp).testTag("brief-plan-$index")
                    .semantics { contentDescription = "加入选题 $display" }, enabled = !busy) {
                    Text("加入选题")
                }
        }
    }
}

@Composable
private fun BriefFigure(
    session: ReaderSession?,
    pictures: ReaderImageCache,
    account: String,
    accountCurrent: () -> Boolean,
    url: String,
    caption: String,
    index: Int,
    style: ReadingStyle,
) {
    val c = LocalContext.current
    if (url.isBlank()) {
        if (caption.isNotBlank()) {
            Small("图注  ·  $caption", Quiet, lines = 4, modifier = Modifier.testTag("brief-caption-$index"))
        }
        return
    }
    if (session != null) {
        ReaderBriefFigure(session, url, caption, index, style)
    } else {
        DetachedBriefFigure(c, account, accountCurrent, pictures, url, caption, index, style)
    }
    if (caption.isNotBlank()) {
        Small("图注  ·  $caption", Quiet, lines = 4,
            modifier = Modifier.padding(top = 5.dp).testTag("brief-caption-$index"))
    }
}

@Composable
private fun ReaderBriefFigure(
    session: ReaderSession, url: String, caption: String, index: Int, style: ReadingStyle,
) {
    val photo = readerPicture(session, url, 720, style.autoImages)
    val bitmap = photo.bitmap
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = caption.ifBlank { "简报插图" },
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().height(176.dp).clip(RoundedCornerShape(14.dp))
                .testTag("brief-image-$index"),
        )
    } else {
        PanelBox(color = SoftSea, pad = 12, modifier = Modifier.testTag("brief-placeholder-$index")) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (photo.busy) CircularProgressIndicator(Modifier.size(22.dp), color = Tide, strokeWidth = 2.dp)
                else Glyph(Mark.GRID, Tide, 24.dp, "插图占位")
                Column(Modifier.weight(1f)) {
                    Strong(
                        when {
                            photo.busy -> "正在载入插图"
                            photo.error -> "图片暂时不可用"
                            else -> "插图未载入"
                        }, 14, Tide, lines = 2,
                    )
                    Small(
                        when {
                            photo.busy -> "正在从本机缓存或已连接来源读取"
                            photo.error -> "可稍后重试，图注仍保留"
                            !style.autoImages -> "自动载入已关闭，可按需载入"
                            else -> "还没有可显示的缓存图片"
                        }, lines = 3,
                    )
                }
                if (!photo.busy) {
                    TextButton({ photo.load() }, Modifier.heightIn(min = 48.dp).testTag("brief-load-$index")) {
                        Text(if (photo.error) "重试" else "载入图片")
                    }
                }
            }
        }
    }
}

private data class BriefImageState(val bitmap: ImageBitmap?, val loading: Boolean, val error: Boolean)

@Composable
private fun DetachedBriefFigure(
    c: Context, account: String, accountCurrent: () -> Boolean, pictures: ReaderImageCache,
    url: String, caption: String, index: Int, style: ReadingStyle,
) {
    var ask by remember(url, style.autoImages) { mutableIntStateOf(if (style.autoImages) 1 else 0) }
    val loaded by produceState(
        BriefImageState(null, ask > 0, false), pictures, url, ask, account, style.autoImages,
    ) {
        value = BriefImageState(null, ask > 0, false)
        if (ask > 0) {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    loadBriefPicture(c, account, accountCurrent, pictures, url, style.autoImages && ask == 1)
                }
                value = BriefImageState(bitmap, false, false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                value = BriefImageState(null, false, true)
            }
        }
    }
    val bitmap = loaded.bitmap
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = caption.ifBlank { "简报插图" },
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().height(176.dp).clip(RoundedCornerShape(14.dp))
                .testTag("brief-image-$index"),
        )
    } else {
        PanelBox(color = SoftSea, pad = 12, modifier = Modifier.testTag("brief-placeholder-$index")) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loaded.loading) CircularProgressIndicator(Modifier.size(22.dp), color = Tide, strokeWidth = 2.dp)
                else Glyph(Mark.GRID, Tide, 24.dp, "插图占位")
                Column(Modifier.weight(1f)) {
                    Strong(
                        when {
                            loaded.loading -> "正在载入插图"
                            loaded.error -> "图片暂时不可用"
                            ask == 0 -> "插图未载入"
                            else -> "插图未缓存"
                        },
                        14, Tide, lines = 2,
                    )
                    Small(
                        when {
                            loaded.loading -> "正在从本机缓存或已连接来源读取"
                            loaded.error -> "可稍后重试，图注仍保留"
                            ask == 0 -> "自动载入已关闭，可按需载入"
                            else -> "本机未找到缓存图片"
                        }, lines = 3,
                    )
                }
                if (!loaded.loading) {
                    TextButton({ ask++ }, Modifier.heightIn(min = 48.dp).testTag("brief-load-$index")) {
                        Text(if (loaded.error) "重试" else "载入图片")
                    }
                }
            }
        }
    }
}

private suspend fun loadBriefPicture(
    c: Context,
    account: String,
    accountCurrent: () -> Boolean,
    pictures: ReaderImageCache,
    url: String,
    automatic: Boolean,
): ImageBitmap {
    fun check() {
        if (!accountCurrent()) throw IllegalStateException("当前 RSS 账号或缓存已变化")
    }
    check()
    val gateway = BriefSource.isGatewayAccount(c, account)
    val gatewayId = GatewayImages.id(url)
    val target = if (gatewayId != null) {
        if (!gateway) throw IllegalStateException("网关图片不可用")
        url
    } else {
        GatewayImages.image(url, gateway) ?: throw IllegalStateException("图片地址无效")
    }
    val ticket = RssRequests.reading.generation.value
    val bitmap = pictures.get(target, 720, automatic, fetch = {
        check()
        if (gatewayId != null) {
            val owner = SourceSchedule.account(c) ?: throw IllegalStateException("网关账号尚未绑定")
            val pairing = SettingsRepository(c).current().pairing ?: throw IllegalStateException("请先验证手机")
            RssRequests.gatewayImage(c, pairing, ticket, owner, gatewayId, null) { check() }
        } else {
            RssRequests.articleResource(c, ticket, target, image = true, transport = null, source = null)
        }
    }) { commit ->
        synchronized(RssRequests) {
            check()
            commit()
        }
    }
    check()
    return bitmap.asImageBitmap()
}
