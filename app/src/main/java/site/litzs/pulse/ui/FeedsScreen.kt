package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.SourceSchedule
import site.litzs.pulse.widget.PlanEditor
import site.litzs.pulse.widget.caption

internal fun feedMatches(f: Feed, category: String, query: String, filter: String): Boolean =
    (category.contains(query.trim(), true) || f.title.contains(query.trim(), true)) &&
        when (filter) {
            "有未读" -> (f.unread ?: 0) > 0
            "异常" -> f.errors > 0 && !f.disabled
            "停用" -> f.disabled
            "视频" -> f.kind == "youtube" || f.kind == "bili"
            else -> true
        }

internal fun videoId(text: String, bili: Boolean): String? {
    val t = text.trim()
    val id =
        when {
            bili ->
                Regex("(?:https?://space[.]bilibili[.]com/)?([1-9][0-9]{0,18})(?:[/?#].*)?")
                    .matchEntire(t)
            else ->
                Regex(
                        "(?:https?://(?:(?:www|m)[.])?youtube[.]com/channel/)?(UC[A-Za-z0-9_-]{22})(?:[/?#].*)?"
                    )
                    .matchEntire(t)
        }
    return id?.groupValues?.get(1)
}

internal fun youtubeHandle(raw: String): String? {
    val pattern =
        Regex(
            "(?:https?://(?:(?:www|m)[.])?youtube[.]com/)?@([^/?#]+)(?:[/?#].*)?",
            RegexOption.IGNORE_CASE,
        )
    val part = pattern.matchEntire(raw.trim())?.groupValues?.get(1) ?: return null
    val decoded =
        runCatching { java.net.URLDecoder.decode(part, "UTF-8") }.getOrNull() ?: return null
    return decoded.takeIf {
        it.length in 1..64 && it.all { ch -> ch.isLetterOrDigit() || ch in "_.-·" }
    }
}

private fun checked(s: String) = runCatching { Instant.parse(s).epochSecond }.getOrNull()

internal fun sourceProblem(code: String) = when (code) {
    "auth", "401", "403" -> "来源拒绝访问，请检查订阅权限"
    "404" -> "来源地址已失效，请核对订阅"
    "limited", "429" -> "来源限制请求频率，请稍后重试"
    "network" -> "服务器无法连接来源"
    "timeout" -> "来源响应超时"
    "tls" -> "来源证书校验失败"
    "format", "parse" -> "来源未返回可解析的订阅内容"
    "upstream" -> "来源服务暂时不可用"
    else -> "服务器未提供具体原因，可检查服务健康和来源访问权限"
}

internal fun reportText(r: FeedReport, withTime: Boolean = true): String {
    val action =
        when {
            r.target.startsWith("add/") -> "添加视频源"
            r.target.startsWith("pause/") -> "暂停抓取"
            r.target.startsWith("resume/") -> "恢复抓取"
            r.target.startsWith("move/") -> "移动分类"
            r.target.startsWith("rename/") -> "修改名称"
            r.target.startsWith("rename-category/") -> "修改分类"
            else -> "抓取"
        }
    val text =
        when {
            r.duplicate -> "这个频道已经订阅"
            (r.error || r.failed > 0) && r.failureCode.isNotBlank() -> action + "未完成 · " + sourceProblem(r.failureCode)
            r.error && r.target.startsWith("add/bili") -> "哔哩哔哩源暂不可用，请核对 UID 或稍后再试"
            r.error -> action + "未完成，请检查来源和服务状态"
            r.changed && r.failed == 0 -> action + "成功"
            else ->
                (r.updated?.let { "检查 " + it + " 个源，" } ?: "抓取完成，") +
                    "新增 " +
                    r.added +
                    " 条" +
                    (if (r.failed > 0) "，失败 " + r.failed + " 个" else "")
        }
    return if (withTime) minuteTime(r.at) + "   " + text else text
}

@Composable
private fun RssSummary(data: FeedIndex) {
    val rows = data.feeds.filterNot { it.disabled }
    val errors = rows.count { it.errors > 0 }
    val categories =
        data.categories.sortedByDescending { cat ->
            rows.filter { it.categoryId == cat.id }.sumOf { it.unread ?: 0 }
        }
    val counts =
        categories.map { cat -> rows.filter { it.categoryId == cat.id }.sumOf { it.unread ?: 0 } }
    val colors =
        listOf(Foam, Lilac, Apricot, Color(0xffd6b2e4), Color(0xffb9d5ed), Color(0xffd6dc9a))
    PanelBox(color = Navy) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Glyph(Mark.RSS, Apricot, 17.dp)
            Caption("FreshRSS  ·  未读分布", Cloud)
            Spacer(Modifier.weight(1f))
            Small(
                if (data.busy) "处理中" else if (errors > 0) "异常 " + errors else "已启用 " + rows.size,
                if (errors > 0) Apricot else Foam,
            )
        }
        Spacer(Modifier.height(6.dp))
        Strong(counts.sum().toString(), 36, Color.White)
        if (counts.sum() > 0) {
            Row(
                Modifier.fillMaxWidth().height(12.dp).clip(CircleShape),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                counts.forEachIndexed { i, n ->
                    if (n > 0)
                        Box(
                            Modifier.weight(n.toFloat())
                                .fillMaxHeight()
                                .background(colors[i % colors.size])
                        )
                }
            }
            Spacer(Modifier.height(12.dp))
            categories.take(3).forEachIndexed { i, cat ->
                Row(
                    Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Dot(colors[i])
                    Small(cat.title, Color.White, Modifier.weight(1f), 1)
                    Small(counts[i].toString(), Color.White)
                }
            }
        } else Small("所有已启用的源都已读完", Cloud)
    }
}

@Composable
private fun RssHealth(data: FeedIndex) {
    PanelBox {
        Strong("服务状态", 18)
        if (data.layers.isEmpty()) Small("暂未取得容器状态")
        data.layers.forEach { r ->
            val name =
                when (r.id) {
                    "freshrss" -> "FreshRSS"
                    "redis" -> "Redis"
                    "translate" -> "LibreTranslate"
                    "rssbox" -> "RSSBox"
                    else -> r.id
                }
            Row(
                Modifier.fillMaxWidth().padding(top = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Dot(if (r.running) Tide else Copper)
                Column(Modifier.weight(1f)) {
                    Strong(name, 15)
                    Small(
                        if (r.health == "unconfigured") "尚未配置接口"
                        else if (data.capabilities != null && r.id == "freshrss")
                            if (r.running) "阅读器接口响应正常" else "请核对接口地址和 API 密码"
                        else if (checked(r.started) == null) "暂无启动记录"
                        else minuteTime(checked(r.started)) + " 启动  ·  重启 " + r.restarts + " 次"
                    )
                }
                Tag(
                    if (r.running) "运行中" else "未就绪",
                    if (r.running) Tide else Copper,
                    if (r.running) SoftSea else SoftOrange,
                )
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    val p = data.pipeline
    if (p == null && data.capabilities != null) {
        if (data.layers.any { it.health == "unconfigured" }) {
            Notice("在服务器的数据目录中配置 rss.json，选择与手机阅读器相同的 FreshRSS 账号。")
            ProjectGuideLink()
        } else Notice("已连接标准阅读器接口。容器状态与翻译记录由 FreshRSS 管理。")
    } else if (p == null) Notice("暂时无法读取翻译记录")
    else
        PanelBox {
            Strong("翻译处理", 18)
            Spacer(Modifier.height(9.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Small("已有正文译文")
                Strong(p.translated.toString() + " / " + p.entries, 15)
            }
            Spacer(Modifier.height(9.dp))
            LinearProgressIndicator(
                progress = { if (p.entries == 0) 0f else p.translated.toFloat() / p.entries },
                modifier = Modifier.fillMaxWidth(),
                color = Tide,
                trackColor = SoftSea,
            )
            Spacer(Modifier.height(10.dp))
            listOf(
                    "成功抓取" to (p.fetched.toString() + " / " + p.feeds + " 源"),
                    "翻译正常" to (p.ready.toString() + " / " + p.feeds + " 源"),
                    "等待处理" to (p.pending.toString() + " 条"),
                    "处理失败" to (p.failed.toString() + " 条"),
                    "最近抓取" to minuteTime(p.fetchAt),
                    "最近翻译" to minuteTime(p.translateAt),
                )
                .forEach { (k, v) ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 5.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Small(k)
                        Strong(v, 14)
                    }
                }
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NewVideo(
    profile: Pairing?,
    groups: List<FeedCategory>,
    allowBili: Boolean,
    account: String?,
    cancel: () -> Unit,
    confirm: (FeedAction) -> Unit,
) {
    val context = LocalContext.current
    val generation by RssRequests.generation.collectAsState()
    var platform by rememberSaveable { mutableIntStateOf(0) }
    val bili = allowBili && platform == 1
    var text by rememberSaveable { mutableStateOf("") }
    var nickname by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable {
        mutableLongStateOf(
            groups.firstOrNull { it.title.contains("视频") }?.id ?: groups.firstOrNull()?.id ?: -1
        )
    }
    val handle = if (bili) null else youtubeHandle(text)
    var resolved by rememberSaveable(handle) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember(text) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val src = videoId(text, bili) ?: resolved?.takeIf { handle != null }
    val cat = groups.firstOrNull { it.id == categoryId }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Strong("添加视频订阅", 20) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!allowBili) Small("YouTube 频道 · 服务器配置 RSSHub 后也可添加哔哩哔哩。", lines = 3)
                else Options(listOf("YouTube", "哔哩哔哩"), platform) {
                    if (!loading && platform != it) {
                        platform = it
                        text = ""
                        nickname = ""
                    }
                }
                OutlinedTextField(
                    text,
                    { text = it.take(400) },
                    singleLine = true,
                    enabled = !loading,
                    label = { Text(if (bili) "UP 主 UID 或空间链接" else "频道链接、ID 或 @名称") },
                    isError = text.isNotBlank() && src == null && handle == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (bili) Small("服务器会读取公开投稿。来源限制访问时可能延迟或失败。", lines = 4)
                else
                    when {
                        error.isNotEmpty() -> Small(error, Copper, lines = 4)
                        resolved != null -> Small("已识别  " + resolved, Tide, lines = 3)
                        else -> Small("支持 @频道名、频道主页或以 UC 开头的频道 ID。请使用频道地址。", lines = 3)
                    }
                OutlinedTextField(
                    nickname,
                    { nickname = it.take(48) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("显示名称（可选）") },
                    isError = !validFeedName(nickname),
                )
                Strong("加入分类", 15)
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    groups.forEach { group ->
                        val selected = group.id == categoryId
                        FilterChip(
                            selected = selected,
                            onClick = { categoryId = group.id },
                            label = { Text(group.title, fontSize = 13.sp) },
                            colors =
                                FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Navy,
                                    selectedLabelColor = Color.White,
                                ),
                            shape = RoundedCornerShape(15.dp),
                        )
                    }
                }
                Small("保存到服务器 FreshRSS，Read You 使用同一账号同步后即可查看。", lines = 4)
            }
        },
        confirmButton = {
            if (handle != null && src == null) {
                TextButton(
                    enabled = !loading && profile != null,
                    onClick = {
                        loading = true
                        error = ""
                        scope.launch {
                            try {
                                val body = org.json.JSONObject().put("handle", handle)
                                account?.let { body.put("account", it) }
                                val raw = RssRequests.call(context, checkNotNull(profile), "/rss/channel", body, generation)
                                resolved = checkNotNull(videoId(org.json.JSONObject(raw).getString("id"), false))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                error = "暂时没有识别出频道。请核对 @名称，或粘贴以 UC 开头的频道 ID。"
                            } finally {
                                loading = false
                            }
                        }
                    },
                ) {
                    Text(if (loading) "正在识别…" else "识别频道")
                }
            } else
                TextButton(
                    enabled = src != null && cat != null && validFeedName(nickname),
                    onClick = {
                        confirm(
                            FeedAction(
                                "add/" +
                                    (if (bili) "bili" else "youtube") +
                                    "/" +
                                    src +
                                    "/" +
                                    cat?.id,
                                "添加视频源",
                                nickname.trim(),
                            )
                        )
                    },
                ) {
                    Text("添加到 FreshRSS")
                }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
    )
}

@Composable
fun FeedsScreen(
    profile: Pairing?,
    ui: PulseUi,
    tab: Int,
    selectTab: (Int) -> Unit,
    onPair: () -> Unit,
    onReload: () -> Unit,
    onRefresh: (FeedAction) -> Unit,
) {
    val ctx = LocalContext.current
    val revision by Part.revision.collectAsState()
    val generation by RssRequests.generation.collectAsState()
    val active = remember(revision, generation) { Part.RSS.enabled(ctx) }
    if (!active) {
        Notice("RSS 已停用。订阅和刷新计划已保留。")
        return
    }
    val owner = ui.index?.account
    val mounted = profile != null && (ui.index?.session == null || ui.index.belongsTo(ctx))
    key(profile?.url, owner, generation) {
        val visible = if (mounted) ui else PulseUi(feedError = if (profile != null) "订阅连接已变化，请重新读取状态" else null)
        val session = SourceSchedule.sessionKey(ctx)
        FeedDesk(profile, visible, tab, selectTab, onPair, onReload) { action ->
            val origin = visible.index
            if (origin != null && !visible.sending && !visible.checking && visible.feedError == null) {
                SourceSchedule.edit(ctx, session) {
                    if (origin.belongsTo(ctx) && origin.allows(action)) onRefresh(action)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedDesk(
    profile: Pairing?, ui: PulseUi, tab: Int, selectTab: (Int) -> Unit,
    onPair: () -> Unit, onReload: () -> Unit, onRefresh: (FeedAction) -> Unit,
) {
    val ctx = LocalContext.current
    val index = ui.index
    val feeds = index?.feeds.orEmpty()
    val categories = index?.categories.orEmpty()
    val groups = categories.filter { it.id > 0 }
    val busy = ui.sending || ui.checking || index?.busy == true
    val readOnly = profile == null || index?.feedUnavailable == true || index?.cached == true || ui.feedError != null
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmAll by remember { mutableStateOf(false) }
    var add by rememberSaveable { mutableStateOf(false) }
    var chosen by rememberSaveable { mutableLongStateOf(-1L) }
    var moving by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var closed by rememberSaveable { mutableStateOf<List<Long>>(arrayListOf()) }
    var planFeed by rememberSaveable { mutableLongStateOf(-1L) }
    val plansRevision by RefreshPlan.changed.collectAsState()
    val scheduled = remember(plansRevision, profile?.url) { SourceSchedule.all(ctx).associateBy { it.id } }
    val plans = remember(feeds, scheduled) { feeds.filter { it.id in scheduled } }
    var plansOnly by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(plans.size) { if (plans.isEmpty()) plansOnly = false }
    val options = listOf("全部", "异常", "有未读", "视频", "停用")
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Heading("订阅维护", "服务器  ·  " + categories.size + " 个分类  ·  " + feeds.size + " 个源") {
                Tool(Mark.REFRESH, "重新读取状态") { onReload() }
                if (index != null && index.supports("youtube") && groups.isNotEmpty() && !busy && !readOnly)
                    Tool(Mark.ADD, "添加视频订阅", Color.White, Navy) { add = true }
            }
        }
        if (profile == null) item { Shortcut(Mark.SETTINGS, "连接设置", "请先绑定手机") { onPair() } }
        if (ui.feedError != null)
            item { Notice(ui.feedError + if (index != null) "，显示最近一次保存的状态" else "", true) }
        if(busy)item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if(profile!=null && !busy && index==null && ui.feedError==null)
            item{Shortcut(Mark.REFRESH,"读取订阅状态","点此读取订阅源、视频与服务健康",Iris,SoftSea,click=onReload)}
        item{site.litzs.pulse.widget.RssPlanRow()}
        item { Options(listOf("订阅源", "服务健康", "视频订阅"), tab, selectTab) }
        if (plans.isNotEmpty() && tab != 1) item {
            FilterChip(plansOnly, { plansOnly = !plansOnly }, { Text("只看单源计划  ·  " + plans.size) })
        }
        if (index != null) {
            if (readOnly)
                item {
                    Notice(
                        "服务器仍可连接，FreshRSS 的订阅列表暂时无法读取。" +
                            (if (feeds.isEmpty()) "请检查服务健康。" else "下面是上次同步的订阅。"),
                        true,
                    )
                }
            if (busy) item { Notice(ui.submitted ?: "FreshRSS 正在处理任务") }
            else
                index.report?.let { result ->
                    item { Notice(reportText(result), result.error || result.failed > 0) }
                }
            if (tab == 1) {
                item { Column { RssHealth(index) } }
            } else {
                if (tab == 0 && (!readOnly || feeds.isNotEmpty())) item { RssSummary(index) }
                if (tab == 2 && !readOnly && index.supports("youtube"))
                    item {
                        if (busy || groups.isEmpty())
                            Notice(if (busy) "本次操作结束后可以添加频道" else "还没有可以添加频道的分类")
                        else
                            Shortcut(Mark.ADD, "新增视频频道", if (index.supports("bili")) "YouTube 或哔哩哔哩" else "YouTube 频道", Copper, SoftOrange) {
                                add = true
                            }
                    }
                if (tab == 0 && !readOnly && !index.supports("refresh"))
                    item { Notice("自动抓取由 FreshRSS 管理。刷新计划会同步分类、未读数与服务状态。") }
                if (tab == 0 && index.supports("refresh"))
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(
                                onClick = { confirmAll = true },
                                enabled = !busy && !readOnly,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("抓取全部")
                            }
                            if (index.supports("retry")) OutlinedButton(
                                onClick = { onRefresh(FeedAction("errors", "重试异常源")) },
                                enabled =
                                    !busy &&
                                        !readOnly &&
                                        feeds.any { it.errors > 0 && !it.disabled },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("重试异常源")
                            }
                        }
                    }
                item {
                    OutlinedTextField(
                        query,
                        { query = it },
                        Modifier.fillMaxWidth(),
                        placeholder = { Text("搜索订阅源或分类") },
                        leadingIcon = { Glyph(Mark.SEARCH, Quiet, 19.dp) },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                    )
                }
                if (tab == 0) item { Options(options, filter) { filter = it } }
                val sections =
                    categories.mapNotNull { cat ->
                        val entries =
                            feeds.filter {
                            (!plansOnly || it.id in scheduled) && it.categoryId == cat.id &&
                                    feedMatches(
                                        it,
                                        cat.title,
                                        query,
                                        if (tab == 2) "视频" else options[filter],
                                    )
                            }
                        if (entries.isEmpty()) null else cat to entries
                    }
                if (sections.isEmpty())
                    item {
                        Notice(if (tab == 2) "尚无匹配的视频源。添加频道后可在这里检查更新时间、抓取状态和未读数。" else "没有匹配的订阅源")
                    }
                sections.forEach { (cat, entries) ->
                    val folded = cat.id in closed
                    item(key = "c" + cat.id) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Row(
                                Modifier.weight(1f)
                                    .clip(CircleShape)
                                    .clickable {
                                        closed =
                                            ArrayList(
                                                if (folded) closed - cat.id else closed + cat.id
                                            )
                                    }
                                    .padding(vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Glyph(if (folded) Mark.NEXT else Mark.DOWN, Quiet, 15.dp)
                                Spacer(Modifier.width(5.dp))
                                Strong(cat.title, 16, modifier = Modifier.weight(1f))
                                Small(entries.size.toString() + " 个")
                            }
                            if (cat.id > 0 && tab == 0 && index.supports("group"))
                                TextButton(
                                    enabled = !busy && !readOnly,
                                    onClick = {
                                        onRefresh(FeedAction("category/" + cat.id, cat.title))
                                    },
                                ) {
                                    Text("抓取整组")
                                }
                        }
                    }
                    if (!folded)
                        items(entries, key = { it.id }) { f ->
                            val checked = checked(f.checked)
                            val overdue =
                                checked != null &&
                                    System.currentTimeMillis() / 1000 - checked >
                                        maxOf(7200, f.period * 3)
                            val state =
                                when {
                                    f.disabled -> "已暂停"
                                    f.errors > 0 -> "抓取失败"
                                    overdue -> "长时间未更新"
                                    else -> minuteTime(checked)
                                }
                            Shortcut(
                                if (f.kind == "rss") Mark.RSS else Mark.PLAY,
                                f.title,
                            scheduled[f.id]?.let { "单源 · " + it.clock.caption() + if (it.notify) " · 提醒" else "" }
                                ?: if (f.period == 0) f.unread?.let { "未读 $it 条" } ?: "已订阅"
                                   else state + "  ·  " + (f.entries?.toString() ?: "—") + " 条",
                                if (f.errors > 0) Copper else Lime,
                                if (f.errors > 0) SoftOrange else SoftBlue,
                                if (f.period == 0) "" else f.unread?.toString().orEmpty(),
                            ) {
                                chosen = f.id
                                moving = false
                                renaming = false
                            }
                        }
                }
            }
        }
    }
    if (confirmAll && !busy && !readOnly && index?.supports("refresh") == true) {
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            title = { Text("抓取全部订阅源？") },
            text = { Text("将向服务器提交全部订阅源的抓取请求。当前搜索和筛选不会缩小范围。") },
            confirmButton = { TextButton({
                confirmAll = false
                onRefresh(FeedAction("all", "抓取全部"))
            }) { Text("确认抓取") } },
            dismissButton = { TextButton({ confirmAll = false }) { Text("取消") } },
        )
    }
    if (add && !busy && !readOnly && index?.supports("youtube") == true)
        NewVideo(profile, groups, index.supports("bili"), index.account, { add = false }) {
            add = false
            onRefresh(it)
        }
    if (profile != null) feeds.find { it.id == planFeed }?.let { selected ->
        PlanEditor(RefreshPlan.RSS, selected, index) { planFeed = -1L }
    }
    feeds
        .find { it.id == chosen }
        ?.let { f ->
            fun send(action: String, label: String) {
                chosen = -1
                onRefresh(FeedAction(action, label))
            }
            ModalBottomSheet(onDismissRequest = { chosen = -1 }, containerColor = Panel) {
                Column(
                    Modifier.fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 22.dp, end = 22.dp, bottom = 35.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Strong(f.title, 20, lines = 3)
                    if (f.period == 0) Small("由 FreshRSS 自动抓取")
                    else Small(
                        "最近抓取 " +
                            minuteTime(checked(f.checked)) +
                            "  ·  间隔约 " +
                            (f.period / 60) +
                            " 分钟"
                    )
                    if (renaming) {
                        var nickname by remember(f.id) { mutableStateOf(f.title.take(48)) }
                        OutlinedTextField(
                            nickname,
                            { nickname = it.take(48) },
                            label = { Text("订阅源名称") },
                            singleLine = true,
                            isError = !validFeedName(nickname),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Small("保存到服务器 FreshRSS。同一账号下的阅读器同步后会收到新名称。", lines = 4)
                        Button(
                            enabled =
                                !busy &&
                                    !readOnly &&
                                    nickname.isNotBlank() &&
                                    nickname.trim() != f.title &&
                                    validFeedName(nickname),
                            onClick = {
                                chosen = -1
                                onRefresh(FeedAction("rename/" + f.id, "修改名称", nickname.trim()))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("保存名称")
                        }
                        TextButton(onClick = { renaming = false }) { Text("返回") }
                    } else if (!moving) {
                        if (index?.supports("single") == true) Button(
                            enabled = !busy && !readOnly && !f.disabled,
                            onClick = { send(f.id.toString(), f.title) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("现在抓取此源")
                        }
                        if (profile != null && ServiceProfile.routes.ready) OutlinedButton(
                            onClick = { planFeed = f.id; chosen = -1 },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Glyph(Mark.CLOCK, Tide, 18.dp)
                            Spacer(Modifier.width(6.dp))
                            Text("单源刷新与提醒")
                        }
                        if (index?.supports("rename") == true) FilledTonalButton(
                            enabled = !busy && !readOnly,
                            onClick = { renaming = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("修改名称")
                        }
                        if (index?.supports("move") == true) FilledTonalButton(
                            enabled = !busy && !readOnly,
                            onClick = { moving = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("移动到其他分类")
                        }
                        if (index?.supports("pause") == true) TextButton(
                            enabled = !busy && !readOnly,
                            onClick = {
                                send((if (f.disabled) "resume/" else "pause/") + f.id, f.title)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (f.disabled) "恢复自动抓取" else "暂停自动抓取")
                        }
                    } else
                        groups.forEach { g ->
                            TextButton(
                                enabled = g.id != f.categoryId && !busy && !readOnly,
                                onClick = { send("move/" + f.id + "/" + g.id, "移动分类") },
                            ) {
                                Text(g.title + if (g.id == f.categoryId) "  ·  当前" else "")
                            }
                        }
                }
            }
        }
}
