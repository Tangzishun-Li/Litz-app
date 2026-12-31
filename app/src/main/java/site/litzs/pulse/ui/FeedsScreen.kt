package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.matchesReaderTitle
import site.litzs.pulse.rss.readerTitle
import site.litzs.pulse.widget.RefreshPlan
import site.litzs.pulse.widget.SourceSchedule
import site.litzs.pulse.widget.PlanEditor

internal fun feedMatches(f: Feed, category: String, query: String, filter: String): Boolean =
    (category.contains(query.trim(), true) || f.matchesReaderTitle(query.trim())) &&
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
                Regex("(?:https?://(?:space[.]bilibili[.]com/|m[.]bilibili[.]com/space/))?" +
                    "([1-9][0-9]{0,18})(?:[/?#].*)?")
                    .matchEntire(t)
            "/feeds/videos.xml?" in t ->
                Regex("https?://(?:(?:www|m)[.])?youtube[.]com/feeds/videos[.]xml[?]channel_id=" +
                    "(UC[A-Za-z0-9_-]{22})(?:[&#].*)?").matchEntire(t)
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

internal fun checkedAt(s: String) = runCatching { Instant.parse(s).epochSecond }.getOrNull()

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
    val distribution = remember(data.feeds, data.categories) { data.unreadDistribution() }
    val errors = distribution.errors
    val unknown = distribution.unknown
    val colors = listOf(Foam, Lilac, Apricot, Color(0xffb9d5ed))
    PanelBox(color = Navy) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Glyph(Mark.RSS, Apricot, 17.dp)
            Caption(if (unknown > 0) "FreshRSS  ·  已知未读" else "FreshRSS  ·  未读分布", Cloud)
            Spacer(Modifier.weight(1f))
            Small(
                if (data.busy) "处理中" else if (errors > 0) "异常 " + errors else "已启用 " + distribution.enabled,
                if (errors > 0) Apricot else Foam,
            )
        }
        Spacer(Modifier.height(6.dp))
        Strong(distribution.total?.toString() ?: "—", 34, Color.White)
        if (unknown > 0) Small(unknown.toString() + " 个源未返回未读数", Apricot)
        if (distribution.groups.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().height(12.dp).clip(CircleShape),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                distribution.groups.forEachIndexed { i, group ->
                    Box(Modifier.weight(group.count.toFloat()).fillMaxHeight().background(colors[i]))
                }
            }
            Spacer(Modifier.height(12.dp))
            distribution.groups.forEachIndexed { i, group ->
                Row(
                    Modifier.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Dot(colors[i])
                    Small(group.label, Color.White, Modifier.weight(1f), 1)
                    Small(group.count.toString(), Color.White)
                }
            }
        } else if (distribution.enabled == 0) Small("暂无启用中的订阅", Cloud)
        else if (unknown == 0) Small("所有已启用的源都已读完", Cloud)
    }
}

internal fun rssProblem(code: String): String = when (code) {
    "unconfigured" -> "尚未配置 FreshRSS，请在网关设置阅读器接口。"
    "config" -> "服务器配置不完整，请检查 FreshRSS 地址和账号。"
    "account" -> "网关没有返回原有账号标识。请核对网关版本，再重新读取。"
    "auth" -> "FreshRSS 登录失败，请核对账号与 API 密码。"
    "api" -> "阅读器接口未找到，请检查安装路径与 API 开关。"
    "limited" -> "FreshRSS 限制了请求频率，请稍后重试。"
    "timeout" -> "FreshRSS 响应超时，请稍后重试。"
    "network" -> "网关无法连接 FreshRSS，请检查网络与证书。"
    "upstream" -> "FreshRSS 服务暂时不可用，请检查服务进程。"
    "format" -> "FreshRSS 响应格式异常，请检查接口版本。"
    "counts" -> "未读统计不完整，缺失的数量显示为「—」。"
    "folders" -> "无法核对完整分类，空分类可能缺失。"
    else -> "未能读取服务状态，请稍后重试。"
}

@Composable
private fun RssHealth(data: FeedIndex, checking: Boolean, reload: () -> Unit) {
    PanelBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Strong("服务状态", 18, modifier = Modifier.weight(1f))
            TextButton(reload, enabled = !checking) {
                Glyph(Mark.REFRESH, Tide, 16.dp)
                Spacer(Modifier.width(5.dp))
                Text(if (checking) "检查中" else "重新诊断")
            }
        }
        Small("只检查连接和订阅状态，不会触发抓取。", lines = 3)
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
                        if (r.health in data.problems) rssProblem(r.health)
                        else if (r.health == "unconfigured") "尚未配置接口"
                        else if (data.capabilities != null && r.id == "freshrss")
                            if (r.running) "阅读器接口响应正常" else "请核对接口地址和 API 密码"
                        else if (checkedAt(r.started) == null) "暂无启动记录"
                        else minuteTime(checkedAt(r.started)) + " 启动  ·  重启 " + r.restarts + " 次",
                        lines = 4,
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
        } else if (!data.feedUnavailable) PanelBox {
            Strong("可用操作", 17)
            Spacer(Modifier.height(10.dp))
            val features = listOf(
                "preview" to "只读文章预览", "renameCategory" to "分类改名",
                "move" to "分类移动", "rename" to "订阅改名", "single" to "单源抓取",
                "group" to "分类抓取", "refresh" to "全量抓取", "retry" to "重试异常源",
                "youtube" to "YouTube", "bili" to "哔哩哔哩",
            ).filter { data.supports(it.first) }.joinToString("  ·  ") { it.second }
            Small(features.ifBlank { "仅查看状态" }, Print, lines = 8)
            if (!data.supports("single")) Small("服务器未提供单源抓取。可独立检查未读变化。", lines = 4)
        }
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
    writable: Boolean,
    allowBili: Boolean,
    account: String?,
    restore: FeedAction?,
    cancel: () -> Unit,
    confirm: (FeedAction) -> Unit,
) {
    val context = LocalContext.current
    val draft = restore?.path?.split("/").orEmpty()
    var platform by rememberSaveable { mutableIntStateOf(if (draft.getOrNull(1) == "bili") 1 else 0) }
    val bili = allowBili && platform == 1
    var text by rememberSaveable { mutableStateOf(draft.getOrNull(2).orEmpty()) }
    var nickname by rememberSaveable { mutableStateOf(restore?.title.orEmpty()) }
    var groupSearch by remember { mutableStateOf("") }
    var categoryId by rememberSaveable {
        mutableLongStateOf(
            draft.getOrNull(3)?.toLongOrNull()
                ?: groups.firstOrNull { it.title.contains("视频") }?.id ?: groups.firstOrNull()?.id ?: -1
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
                        else -> Small("支持 @频道名、频道主页、频道订阅链接或以 UC 开头的频道 ID。", lines = 3)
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
                if (groups.size > 8) OutlinedTextField(groupSearch, { groupSearch = it.take(100) },
                    Modifier.fillMaxWidth(), singleLine = true, label = { Text("查找目标分类") })
                val shown = if (groups.size > 8) groups.filter {
                    it.title.contains(groupSearch.trim(), ignoreCase = true)
                } else groups
                if (shown.isEmpty()) Small("没有匹配的分类")
                FlowRow(
                    Modifier.fillMaxWidth().heightIn(max = 208.dp).verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    shown.forEach { group ->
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
                if (cat == null) Small("原分类已不可用，请重新选择。", Copper, lines = 2)
                if (src != null && cat != null)
                    Notice((if (bili) "哔哩哔哩" else "YouTube") + "  →  " + cat.title +
                        "\n" + nickname.trim().ifEmpty { src })
                if (writable) Small("保存后，同一账号的阅读器同步时会看到新频道。", lines = 4)
                else Small("当前暂不可提交，请等候服务恢复后再添加。", Copper, lines = 3)
            }
        },
        confirmButton = {
            if (handle != null && src == null) {
                TextButton(
                    enabled = writable && !loading && profile != null,
                    onClick = {
                        loading = true
                        error = ""
                        scope.launch {
                            try {
                                val body = org.json.JSONObject().put("handle", handle)
                                account?.let { body.put("account", it) }
                                val raw = RssRequests.call(context, checkNotNull(profile), "/rss/channel", body)
                                val id = org.json.JSONObject(raw).getString("id")
                                resolved = checkNotNull(videoId(id, false))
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
                    enabled = writable && src != null && cat != null && validFeedName(nickname),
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
        FeedDesk(profile, visible, tab, selectTab, onPair, onReload, onRefresh)
    }
}

private enum class SourcePanel { Details, Plan, Preview }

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
    val writable = !busy && !readOnly
    val canAdd = writable && index?.supports("youtube") == true && groups.isNotEmpty()
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var videoFilter by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf<Long?>(null) }
    val accountBinding by SourceSchedule.bindingRevision.collectAsState()
    val serviceBinding by ServiceProfile.bindingRevision.collectAsState()
    var chosen by remember(profile, index?.session, index?.route, accountBinding, serviceBinding) {
        mutableStateOf<Long?>(null)
    }
    val selected = chosen?.let { id -> feeds.firstOrNull { it.id == id } }
    if (chosen != null && selected == null) SideEffect { chosen = null }
    val readerEnabled = Part.READ_YOU in LocalParts.current && Part.READ_YOU.enabled(ctx)
    var reading by remember(readerEnabled) { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<FeedAction?>(null) }
    var closed by rememberSaveable { mutableStateOf<List<Long>>(arrayListOf()) }
    var managing by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<FeedAction?>(null) }
    var plansOnly by rememberSaveable { mutableStateOf(false) }
    val plansRevision by RefreshPlan.changed.collectAsState()
    val scheduled = remember(plansRevision, profile?.url, index?.syncedAt) { SourceSchedule.all(ctx).associateBy { it.id } }
    val plans = feeds.count { it.id in scheduled }
    val category = categories.find { it.id == categoryId }
    LaunchedEffect(plans) { if (plans == 0) plansOnly = false }
    LaunchedEffect(category) { if (category == null) categoryId = null }
    val options = listOf("全部", "异常", "有未读", "视频", "停用")
    val videoOptions = listOf("全部视频", "仅 YouTube", "仅哔哩哔哩")
    val sections = remember(feeds, categories, category, tab, filter, videoFilter, query, plansOnly, scheduled) {
        val grouped = feeds.groupBy { it.categoryId }
        categories.mapNotNull { cat ->
            if (tab == 0 && category != null && cat.id != category.id) return@mapNotNull null
            val entries = grouped[cat.id].orEmpty().filter {
                (!plansOnly || it.id in scheduled) &&
                    feedMatches(it, cat.title, query, if (tab == 2) "视频" else options[filter]) &&
                    (tab != 2 || videoFilter == 0 || it.kind == if (videoFilter == 1) "youtube" else "bili")
            }
            if (entries.isEmpty()) null else cat to entries
        }
    }
    val matching = sections.flatMap { it.second }
    val errors = matching.count { it.errors > 0 && !it.disabled }
    val list = rememberLazyListState()
    LaunchedEffect(ui.sending, ui.receipts) {
        if (ui.sending || ui.receipts.isNotEmpty()) list.scrollToItem(0)
    }
    fun send(action: FeedAction) {
        if (!writable || index?.allows(action) != true) return
        // The active account can change between a click being queued and the next composition.
        if (index.session != null && !index.belongsTo(ctx)) return
        chosen = null
        confirm = null
        retry = false
        managing = false
        add = false
        onRefresh(action)
    }
    fun resetFilters() {
        filter = 0
        videoFilter = 0
        query = ""
        plansOnly = false
        categoryId = null
        closed = arrayListOf()
    }
    LazyColumn(
        Modifier.fillMaxSize(), state = list,
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        item {
            val meta = when {
                index == null -> "FreshRSS  ·  订阅与服务状态"
                index.syncedAt > 0 -> "上次同步 " + minuteTime(index.syncedAt) +
                    if (readOnly) "  ·  只读" else "  ·  " + feeds.size + " 个源"
                else -> categories.size.toString() + " 个分类  ·  " + feeds.size + " 个源"
            }
            Heading("订阅维护", meta) {
                if (readerEnabled) Row(Modifier.clip(CircleShape).background(SoftSea)
                    .clickable(onClickLabel = "打开订阅阅读") { reading = true }
                    .heightIn(min = 44.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Glyph(Mark.READ, Tide, 18.dp)
                    Strong("阅读", 14, Tide)
                }
                if (profile != null && !ui.sending && !ui.checking)
                    Tool(Mark.REFRESH, "重新读取状态") { onReload() }
                if (canAdd) Tool(Mark.ADD, "添加视频订阅", Color.White, Navy) { draft = null; add = true }
            }
        }
        if (profile == null) item { Shortcut(Mark.SETTINGS, "账号设置", "维护订阅需绑定手机，阅读可直连 FreshRSS") { onPair() } }
        item { Options(listOf("订阅源", "服务健康", "视频订阅"), tab, selectTab) }
        if (busy) item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Small(ui.submitted ?: if (index?.busy == true) "FreshRSS 正在处理任务" else "正在读取状态")
            }
        }
        if (ui.feedError != null) item {
            Notice(ui.feedError + if (index != null) "，上次同步的数据仅供查看。" else "", true)
        }
        if (profile != null && !busy && (index == null || readOnly) && tab != 1) item {
            Shortcut(Mark.REFRESH, if (index == null && ui.feedError == null) "读取订阅状态" else "重新读取订阅",
                when {
                    index?.cached != true -> "仅同步列表、未读数与服务健康"
                    index.syncedAt <= 0 -> "缓存缺少上次同步时间，读取后可操作"
                    else -> "当前显示缓存，重新读取后可操作"
                },
                Tide, SoftSea, click = onReload)
        }
        if (profile != null && tab == 1 && index == null) item {
            Shortcut(Mark.REFRESH, "检查服务", "仅读取服务和订阅状态", Tide, SoftSea, click = onReload)
        }
        if (index != null) {
            if (index.feedUnavailable && tab != 1) item {
                Notice(index.problems.firstOrNull()?.let(::rssProblem) ?: "FreshRSS 订阅列表暂不可用，请检查服务健康。", true)
            }
            if (!index.feedUnavailable && index.problems.isNotEmpty()) item {
                Notice(index.problems.joinToString("\n", transform = ::rssProblem), true)
            }
            if (!ui.sending && ui.receipts.isNotEmpty()) item {
                FeedReceipts(ui.receipts, if (canAdd) { action -> draft = action; add = true } else null)
            }
            if (!busy && index.report != null && (ui.receipts.isEmpty() ||
                    index.report.at > ui.receipts.last().at)) item {
                Notice("上次任务  ·  " + reportText(index.report),
                    index.report.error || index.report.failed > 0 || index.report.duplicate)
            }
            if (tab == 1) {
                item { Column { RssHealth(index, ui.checking || ui.sending, onReload) } }
                val failed = feeds.filter { !it.disabled && it.errors > 0 }
                if (failed.isNotEmpty()) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Strong("抓取异常  ·  " + failed.size, 18, modifier = Modifier.weight(1f))
                            if (index.supports("single")) TextButton({ retry = true }, enabled = writable) {
                                Text("选择重试")
                            }
                        }
                    }
                    items(failed, key = { "failure-" + it.id }) { f ->
                        Shortcut(Mark.ALERT, f.readerTitle, sourceProblem(f.failureCode), Copper, SoftOrange) {
                            chosen = f.id
                        }
                    }
                }
            }
            if (tab == 0 && (!index.feedUnavailable || feeds.isNotEmpty())) item { RssSummary(index) }
        }
        if (profile != null) item { site.litzs.pulse.widget.RssPlanRow() }
        if (index != null && tab != 1) {
            if (tab == 2 && index.supports("youtube") && !readOnly) item {
                if (busy || groups.isEmpty())
                    Notice(if (busy) "本次操作结束后可以添加频道" else "请先在 FreshRSS 创建分类")
                else Shortcut(Mark.ADD, "新增视频频道",
                    if (index.supports("bili")) "YouTube 或哔哩哔哩" else "YouTube 频道", Copper, SoftOrange) {
                    draft = null
                    add = true
                }
            }
            if (tab == 0 && !readOnly && !index.supports("refresh")) item {
                Small("刷新计划同步列表与未读数。抓取由 FreshRSS 安排。", lines = 3)
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    OutlinedTextField(query, { query = it.take(160) }, Modifier.weight(1f),
                        placeholder = { Text(if (tab == 2) "搜索视频频道" else "搜索订阅源或分类") },
                        leadingIcon = { Glyph(Mark.SEARCH, Quiet, 19.dp) },
                        trailingIcon = if (query.isBlank()) null else ({
                            IconButton({ query = "" }) { Glyph(Mark.CLOSE, Quiet, 18.dp, "清空搜索") }
                        }),
                        singleLine = true, shape = RoundedCornerShape(18.dp))
                    if (tab == 0) Tool(Mark.FOLDER, "管理分类", Tide, SoftSea) { managing = true }
                }
            }
            item {
                if (tab == 0) Options(options, filter) { filter = it }
                else Options(videoOptions, videoFilter) { videoFilter = it }
            }
            if ((tab == 0 && category != null) || plans > 0) item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (tab == 0 && category != null) FilterChip(true, { categoryId = null }, {
                        Text("分类 · " + category.title)
                    }, trailingIcon = { Glyph(Mark.CLOSE, Tide, 15.dp, "取消分类筛选") })
                    if (plans > 0) FilterChip(plansOnly, { plansOnly = !plansOnly }, {
                        Text("只看单源计划  ·  " + plans)
                    })
                }
            }
            if (tab == 0 && (index.supports("refresh") || index.supports("single") || index.supports("retry"))) item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (index.supports("single") || index.supports("retry")) FilledTonalButton(
                        onClick = {
                            if (index.supports("single")) retry = true
                            else confirm = FeedAction("errors", "重试全部异常源")
                        },
                        enabled = writable && errors > 0, modifier = Modifier.weight(1f),
                    ) { Text("重试异常源") }
                    if (index.supports("refresh")) OutlinedButton(
                        onClick = { confirm = FeedAction("all", "抓取全部订阅") },
                        enabled = writable && feeds.any { !it.disabled }, modifier = Modifier.weight(1f),
                    ) { Text("抓取全部") }
                }
            }
            if (sections.isEmpty()) item {
                Notice(if (tab == 2) "没有匹配的视频源。添加频道后可在这里查看更新和未读数。"
                    else if (category != null) "此分类下没有匹配的订阅。可在源详情里移动分类。"
                    else "没有匹配的订阅源")
                if (category != null || query.isNotBlank() || filter != 0 || videoFilter != 0 || plansOnly)
                    TextButton({ resetFilters() }) { Text("清除筛选") }
            }
            sections.forEach { (cat, entries) ->
                val folded = cat.id in closed
                item(key = "c" + cat.id) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).clip(CircleShape).clickable {
                            closed = ArrayList(if (folded) closed - cat.id else closed + cat.id)
                        }.heightIn(min = 46.dp).padding(end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Glyph(if (folded) Mark.NEXT else Mark.DOWN, Quiet, 15.dp)
                            Spacer(Modifier.width(5.dp))
                            Strong(cat.title, 16, modifier = Modifier.weight(1f))
                            Small(entries.size.toString() + " 个")
                        }
                        if (cat.id > 0 && tab == 0 && index.supports("group")) {
                            val action = FeedAction("category/" + cat.id, "抓取分类「" + cat.title + "」")
                            TextButton({ confirm = action }, enabled = writable && index.allows(action)) { Text("抓取整组") }
                        }
                    }
                }
                if (!folded) items(entries, key = { it.id }) { feed ->
                    val warning = feed.errors > 0 && !feed.disabled
                    Shortcut(if (feed.kind == "rss") Mark.RSS else Mark.PLAY, feed.readerTitle,
                        feed.status(scheduled[feed.id]), if (warning) Copper else if (feed.disabled) Quiet else Lime,
                        if (warning) SoftOrange else if (feed.disabled) Paper else SoftBlue,
                        feed.unread?.toString() ?: "—") { chosen = feed.id }
                }
            }
        }
    }
    if (readerEnabled && reading) RssReaderHost(profile, index) { reading = false }
    if (index == null || profile == null) return
    if (add && index.supports("youtube")) NewVideo(profile, groups, writable, index.supports("bili"), index.account, draft,
        { add = false }, ::send)
    if (managing) FeedCategories(index, categoryId, writable, { managing = false }, {
        resetFilters()
        categoryId = it
        managing = false
    }, ::send)
    if (retry) RetrySources(index, if (tab == 1) feeds else matching, writable, { retry = false }, ::send)
    confirm?.let { action ->
        val visible = matching.filter { it.categoryId !in closed }.mapTo(hashSetOf()) { it.id }
        ConfirmFetch(index, action, visible, writable, { confirm = null }, ::send)
    }
    if (selected != null) key(selected.id) {
        // Only one sheet owns Back. Keep the detail view state, never a dismissed plan draft.
        val details = rememberSaveableStateHolder()
        var panel by remember { mutableStateOf(SourcePanel.Details) }
        val canPreview = !readOnly && index.supports("preview")
        val canPlan = ServiceProfile.routes.ready
        fun showDetails() { panel = SourcePanel.Details }
        when {
            panel == SourcePanel.Plan && canPlan ->
                PlanEditor(RefreshPlan.RSS, selected, if (readOnly) index.copy(feedUnavailable = true) else index, ::showDetails)
            panel == SourcePanel.Preview && canPreview -> {
                val create = LocalRssPreview.current
                val source = remember(profile, index.account, selected.id, create) { create(ctx, profile, index, selected.id) }
                RssPreviewSheet(checkNotNull(index.account), selected, source, ::showDetails)
            }
            else -> {
                // Losing preview permission must not reopen it on the next successful sync.
                if (panel != SourcePanel.Details) SideEffect { showDetails() }
                details.SaveableStateProvider(selected.id) {
                    FeedSourceSheet(index, selected, scheduled[selected.id], writable, canPreview,
                        { chosen = null }, { panel = SourcePanel.Preview },
                        if (canPlan) ({ panel = SourcePanel.Plan }) else null, ::send)
                }
            }
        }
    }
}
