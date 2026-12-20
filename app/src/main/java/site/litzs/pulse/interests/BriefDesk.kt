package site.litzs.pulse.interests

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.BRIEF_FEED_TITLE
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.readerScope
import site.litzs.pulse.ui.*

/**
 * Native illustrated recommendation page for a locally cached GitHub daily briefing.
 * It reads cached illustrations only, applies explicit local save/ignore feedback, and
 * never uploads history or preferences or writes back to GitHub.
 */
@Composable
internal fun BriefDesk(
    document: BriefDocument,
    close: () -> Unit,
    accountCurrent: () -> Boolean = { true },
    onAtlasChanged: (Atlas) -> Unit = {},
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val vault = remember(c) { InterestVault(c) }
    var atlas by remember { mutableStateOf<Atlas?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loadIssue by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var undoable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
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
            notice = if (save) "已在本机收藏" else "已忽略"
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
                    notice = if (save) "已在本机收藏" else "已忽略"
                    undoable = false
                    return@launch
                }
                val updated = withContext(Dispatchers.IO) {
                    vault.save(fresh.change(activeNow.copy(brief = next)))
                }
                atlas = updated
                onAtlasChanged(updated)
                notice = (if (save) "已在本机收藏" else "已忽略，减少同类推荐") + " · 可撤销"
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
                IconButton({ close() }, Modifier.size(48.dp)) {
                    Glyph(Mark.BACK, Navy, 21.dp, "返回")
                }
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Strong(BRIEF_FEED_TITLE, 20, Navy, lines = 2)
                    Small(
                        listOfNotNull(
                            "每日简报图文推荐",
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
                        TextButton({ undo() }, Modifier.heightIn(min = 48.dp), enabled = !busy) {
                            Text("撤销")
                        }
                    }
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().testTag("brief-list"),
                contentPadding = PaddingValues(start = 17.dp, end = 17.dp, bottom = 30.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                item(key = "brief-head") {
                    PanelBox(color = Navy, pad = 17, modifier = Modifier.testTag("brief-quota")) {
                        Strong("本期图文推荐", 22, Panel)
                        Small(
                            "${plan.picks.size} 条推荐  ·  配额 ${plan.quotas.fresh} 新发现 / " +
                                "${plan.quotas.preference} 长期偏好 / ${plan.quotas.hot} 热门" +
                                if (plan.coldStart) "  ·  冷启动探索" else "",
                            Cloud, lines = 3,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Tag("新发现 ${plan.count(BriefBucket.FRESH)}", Tide, SoftSea)
                            Tag("长期偏好 ${plan.count(BriefBucket.PREFERENCE)}", Lime, SoftBlue)
                            Tag("热门 ${plan.count(BriefBucket.HOT)}", Apricot, SoftOrange)
                        }
                        Spacer(Modifier.height(7.dp))
                        Small(
                            "初始目标约三成新鲜、四成长期偏好、三成热门；按你的本机收藏与忽略调整，短缺时按新近补齐，冷启动保持探索。",
                            Cloud, lines = 4,
                        )
                        Small(
                            "只在设备本机解析和推荐，不上传历史或偏好，不写回 GitHub。插图只读取 RSS 已有缓存；无缓存时显示占位与图注。",
                            Cloud, lines = 4,
                        )
                    }
                }
                if (busy) item(key = "brief-busy") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                val allSections = document.digest.sections
                if (allSections.isEmpty()) item { Notice("这一期没有可显示的条目。") }
                var cardIndex = 0
                allSections.forEach { section ->
                    item(key = "section-title-${cardIndex}-${section.title}") {
                        Section(section.title)
                    }
                    section.items.forEach { item ->
                        val index = cardIndex++
                        item(key = "brief-card-$index-${item.key}") {
                            BriefCard(
                                index = index,
                                item = item,
                                pick = picks[item.key],
                                disposition = state.disposition(item.key),
                                busy = busy,
                                account = document.account,
                                onSave = { record(item, picks[item.key], true) },
                                onIgnore = { record(item, picks[item.key], false) },
                            )
                        }
                    }
                }
                item(key = "brief-bottom") {
                    Small(
                        "日报保存在本机 RSS 缓存中；收藏、忽略与撤销随当前兴趣馆空间加密保存。收藏和忽略只影响本机推荐，不修改 GitHub Star 或原订阅。",
                        Quiet, lines = 4, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BriefCard(
    index: Int,
    item: BriefItem,
    pick: BriefPick?,
    disposition: BriefDisposition,
    busy: Boolean,
    account: String,
    onSave: () -> Unit,
    onIgnore: () -> Unit,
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
                        item.section.takeIf { it.isNotBlank() },
                    ).joinToString("  ·  "),
                    Tide, lines = 2,
                )
                Strong(
                    if (item.kind == BriefItemKind.REPOSITORY) display else item.title,
                    17, Print, Modifier.fillMaxWidth(), lines = Int.MAX_VALUE,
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
                if (pick.fill) Tag("短缺补齐", Copper, SoftOrange)
            }
            Small(
                "推荐理由  ·  " + pick.reason,
                Tide, lines = 3,
                modifier = Modifier.padding(top = 5.dp).testTag("brief-reason-$index"),
            )
        }
        if (disposition == BriefDisposition.SAVED) {
            Tag("已在本机收藏", Tide, SoftSea)
        } else if (disposition == BriefDisposition.IGNORED) {
            Tag("已忽略", Copper, SoftOrange)
        }
        if (item.image.isNotBlank() || item.caption.isNotBlank()) {
            Spacer(Modifier.height(9.dp))
            BriefFigure(account, item.image, item.caption, index)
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
        }
    }
}

@Composable
private fun BriefFigure(account: String, url: String, caption: String, index: Int) {
    val c = LocalContext.current
    if (url.isBlank()) {
        if (caption.isNotBlank()) {
            Small("图注  ·  $caption", Quiet, lines = 4, modifier = Modifier.testTag("brief-caption-$index"))
        }
        return
    }
    val picture by produceState<ImageBitmap?>(null, account, url) {
        value = withContext(Dispatchers.IO) { cachedBriefPicture(c, account, url) }
    }
    val bitmap = picture
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = caption.ifBlank { "简报插图" },
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().height(176.dp).clip(RoundedCornerShape(14.dp))
                .testTag("brief-image-$index"),
        )
    } else {
        PanelBox(color = SoftSea, pad = 12) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Glyph(Mark.GRID, Tide, 24.dp, "插图占位")
                Column(Modifier.weight(1f)) {
                    Strong("插图未缓存", 14, Tide)
                    Small("只读取本机 RSS 已有图片，不联网加载", lines = 2)
                }
            }
        }
    }
    if (caption.isNotBlank()) {
        Small("图注  ·  $caption", Quiet, lines = 4,
            modifier = Modifier.padding(top = 5.dp).testTag("brief-caption-$index"))
    }
}

private fun cachedBriefPicture(c: android.content.Context, account: String, url: String): ImageBitmap? {
    if (url.isBlank() || !url.startsWith("https://")) return null
    val hash = runCatching { readerScope("image", account, url) }.getOrNull() ?: return null
    val file = File(c.cacheDir, "rss-media/$account/$hash")
    if (!file.isFile) return null
    val now = System.currentTimeMillis()
    val modified = file.lastModified()
    if (file.length() !in 1L..(5L * 1024 * 1024) || modified <= 0L ||
        now - modified !in 0L..(7L * 24 * 60 * 60 * 1000)) return null
    return runCatching { BitmapFactory.decodeFile(file.path)?.asImageBitmap() }.getOrNull()
}
