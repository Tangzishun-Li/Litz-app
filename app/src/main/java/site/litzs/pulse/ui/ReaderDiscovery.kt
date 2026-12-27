package site.litzs.pulse.ui

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.*
import site.litzs.pulse.data.rssMessage
import site.litzs.pulse.rss.*

private enum class Platform(val title: String, val hint: String) {
    Feed("RSS", "订阅地址或网页链接"), Video("YouTube", "频道链接、@账号或频道 ID"),
    Bili("哔哩哔哩", "UP 主 UID 或空间链接"), Git("GitHub", "仓库链接或 owner/repo"),
}

// Same public discovery examples as Read You · Litz. They are not contacted until requested.
private val suggestions = listOf(
    ReaderSource("NASA · 每日一图", "https://www.nasa.gov/feeds/iotd-feed/", "太空与摄影"),
    ReaderSource("Smithsonian Magazine", "https://www.smithsonianmag.com/rss/latest_articles/", "科学与历史"),
    ReaderSource("The Marginalian", "https://www.themarginalian.org/feed/", "阅读与人文"),
    ReaderSource("Hacker News", "https://news.ycombinator.com/rss", "科技社区"),
)

@Composable
internal fun ReaderDiscovery(
    shelf: ReaderShelf, actions: ReaderActions, transfer: () -> Unit,
    accounts: () -> Unit, brief: () -> Unit, subscribed: () -> Unit,
) {
    val session = actions.session
    var platform by remember { mutableStateOf<Platform?>(null) }
    var preset by remember { mutableStateOf<ReaderSource?>(null) }
    var segment by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = screenPadding, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Options(listOf("找订阅", "今日简报"), segment) { segment = it } }
        if (segment == 0) {
            if (session.editable) {
                item { Section("按平台添加", "导入 OPML", transfer) }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (pair in Platform.entries.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (type in pair) PanelBox(Modifier.weight(1f), pad = 15, click = { platform = type }) {
                                Badge(when (type) {
                                    Platform.Feed -> Mark.RSS
                                    Platform.Git -> Mark.GRID
                                    else -> Mark.PLAY
                                }, if (type == Platform.Feed) Copper else Lime,
                                    if (type == Platform.Feed) SoftOrange else SoftBlue, 38.dp)
                                Spacer(Modifier.height(8.dp))
                                Strong(type.title, 16)
                            }
                        }
                    }
                }
                item { Section("换个领域看看") }
                for (source in suggestions) item {
                    Shortcut(Mark.ADD, source.title, source.folder + " · 预览后添加", Tide, SoftSea) {
                        preset = source
                        platform = Platform.Feed
                    }
                }
            } else {
                item {
                    PanelBox {
                        Strong(if (session.gateway) "当前使用设备网关" else "当前服务不支持编辑订阅", 18)
                        Spacer(Modifier.height(8.dp))
                        Small(if (session.gateway) "可返回维护页添加视频。要添加网址或导入 OPML，请直连同一 FreshRSS 账号，或创建本地账号。"
                            else "Fever 订阅由来源服务管理。添加其他来源可使用本地账号或 FreshRSS。", lines = 5)
                        TextButton(accounts) { Text("切换或添加账号") }
                    }
                }
            }
            item { Shortcut(Mark.HEART, "我的简报", "根据本机喜好从最近七天挑选文章", Plum, SoftPlum, click = brief) }
        } else {
            item { Shortcut(Mark.HEART, "本机简报", "已记录 " + shelf.votes.size + " 条喜好 · 离线选文", Plum, SoftPlum, click = brief) }
            if (session.hasCompanion) item { RemoteBrief(shelf, session) }
            else item {
                PanelBox {
                    Strong("阅读助手", 18)
                    Small("原版的服务器简报和主题设置需要直连已启用阅读助手的 FreshRSS。本机简报可独立使用。", lines = 4)
                    TextButton(accounts) { Text("阅读账号") }
                }
            }
        }
    }
    platform?.let { selected ->
        FindSubscription(selected, preset, session, shelf, { platform = null; preset = null }, {
            platform = null
            preset = null
            actions.message = if (it > 0) "已添加来源，可同步文章" else "已经订阅这个来源"
            actions.failed = false
            subscribed()
        })
    }
}

private suspend fun resolveSubscription(
    session: ReaderSession, platform: Platform, input: String, name: String, releases: Boolean, assistant: Boolean,
): Pair<List<ReaderSource>, String> = when (platform) {
    Platform.Feed -> session.discover(input) to ""
    Platform.Video -> {
        val value = input.trim()
        val id = videoId(value, false)
        val nameOrId = id ?: youtubeHandle(value)?.let { "@" + it } ?: throw IllegalArgumentException("频道")
        if (assistant) {
            val result = session.assistant { resolve("youtube", nameOrId, "") }
            listOf(result.entry) to if (result.stale) "正在使用助手缓存" else ""
        } else {
            val verified = id ?: youtubeChannelId(session.publisher("https://www.youtube.com/" + nameOrId))
                ?: throw IllegalArgumentException("频道")
            session.discover(youtubeFeed(verified)) to ""
        }
    }
    Platform.Bili -> {
        val uid = videoId(input, true) ?: throw IllegalArgumentException("UID")
        val result = session.assistant { resolve("bili", uid, name) }
        listOf(result.entry) to when {
            result.waiting -> "尚未核实投稿。确认后由阅读助手等待新内容。"
            result.stale -> "正在使用助手缓存，请核对来源。"
            else -> ""
        }
    }
    Platform.Git -> {
        val url = githubFeed(input, releases)
        if (assistant) {
            val result = session.assistant { resolve(if (releases) "github" else "commits",
                url.removePrefix("https://github.com/").substringBeforeLast('/'), "") }
            listOf(result.entry) to if (result.stale) "正在使用助手缓存" else ""
        } else session.discover(url) to ""
    }
}

@Composable
private fun FindSubscription(
    initial: Platform, preset: ReaderSource?, session: ReaderSession, shelf: ReaderShelf,
    close: () -> Unit, saved: (Int) -> Unit,
) {
    var platform by remember { mutableStateOf(initial) }
    var input by remember { mutableStateOf(preset?.address.orEmpty()) }
    var label by remember { mutableStateOf("") }
    var releases by remember { mutableStateOf(true) }
    var assistant by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf(listOfNotNull(preset)) }
    var choice by remember { mutableStateOf(preset) }
    var title by remember { mutableStateOf(preset?.title.orEmpty()) }
    var folder by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var task by remember { mutableStateOf<Job?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun clear() { choice = null; results = emptyList(); title = ""; note = "" }
    fun run(block: suspend () -> Unit) {
        if (task != null) return
        note = ""
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: IllegalArgumentException) { note = "请检查地址、频道或仓库名称" }
            catch (e: Exception) { note = rssMessage(e) }
            finally { task = null }
        }
        task = job
        job.start()
    }
    LibrarySheet("添加订阅", close, if (session.localOnly) "保存在当前设备" else "添加到当前阅读服务") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val enabled = task == null
            Options(Platform.entries.map { it.title }, platform.ordinal) { i ->
                if (enabled) { platform = Platform.entries[i]; input = ""; label = ""; clear() }
            }
            if (platform == Platform.Git) Options(listOf("版本发布", "代码提交"), if (releases) 0 else 1) {
                if (enabled) { releases = it == 0; clear() }
            }
            if (platform == Platform.Bili && !session.hasCompanion) {
                Notice("哔哩哔哩解析需要直连启用阅读助手的 FreshRSS。也可选择 RSS 粘贴已有的视频订阅地址。")
                return@Column
            }
            OutlinedTextField(input, { input = it.take(2048); clear() }, Modifier.fillMaxWidth(),
                enabled = enabled, label = { Text(platform.hint) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (platform == Platform.Bili) OutlinedTextField(label, { label = it.take(128); clear() },
                Modifier.fillMaxWidth(), enabled = enabled, label = { Text("UP 主昵称（选填）") }, singleLine = true)
            val optional = platform in setOf(Platform.Video, Platform.Git) && session.hasCompanion
            if (optional) PreferenceFlag("使用当前阅读助手解析", assistant) {
                if (enabled) { assistant = it; clear() }
            }
            Small(when {
                platform == Platform.Bili -> "查找时将 UID 和昵称提交给当前阅读助手。"
                optional && assistant -> "查找时将频道或仓库名称提交给当前阅读助手。"
                else -> "查找会直接访问对应的 HTTPS 站点，不附带设备或阅读账号凭据。"
            })
            OutlinedButton({
                run {
                    val (matches, message) = resolveSubscription(session, platform, input, label, releases, optional && assistant)
                    results = matches
                    choice = matches.first()
                    title = matches.first().title
                    note = message
                }
            }, Modifier.fillMaxWidth(), enabled = enabled && input.isNotBlank()) { Text("查找订阅源") }
            if (!enabled) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({ task?.cancel() }) { Text("取消请求") }
            }
            if (note.isNotBlank()) Notice(note)
            if (results.size > 1) Options(results.map { it.title }, results.indexOfFirst { it == choice }) {
                if (enabled) { choice = results[it]; title = results[it].title }
            }
            choice?.let { row ->
                Strong("预览并选择分组", 17)
                Small(row.address.substringBefore('?'), Tide, lines = 3)
                OutlinedTextField(title, { title = it.take(256) }, Modifier.fillMaxWidth(), enabled = enabled,
                    label = { Text("订阅名称") }, singleLine = true)
                OutlinedTextField(folder, { folder = it.take(256) }, Modifier.fillMaxWidth(), enabled = enabled,
                    label = { Text("分组（可新建）") }, singleLine = true)
                val groups = shelf.directory.categories.map { it.title }.filterNot { it == "未分类" }
                Options(groups, groups.indexOf(folder)) { if (enabled) folder = groups[it] }
                Button({ confirm = true }, Modifier.fillMaxWidth(), enabled = enabled && title.isNotBlank()) {
                    Text("添加到当前账号")
                }
            }
        }
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("订阅「" + title + "」？") },
        text = { Text(if (session.localOnly) "本地同步时将访问此订阅地址。"
            else "会把完整订阅地址和分组交给当前阅读服务，服务可能立即抓取内容。") },
        confirmButton = {
            TextButton({
                confirm = false
                val row = checkNotNull(choice).copy(title = title.trim(), folder = folder.trim())
                run { saved(session.subscribe(listOf(row))) }
            }) { Text("确认订阅") }
        }, dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}

@Composable
private fun RemoteBrief(shelf: ReaderShelf, session: ReaderSession) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var profile by remember { mutableStateOf<ReaderTopics?>(null) }
    var brief by remember { mutableStateOf<ReaderBulletin?>(null) }
    var applyRules by remember { mutableStateOf(false) }
    var scores by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf("") }
    var less by remember { mutableStateOf("") }
    var days by remember { mutableIntStateOf(1) }
    var status by remember { mutableStateOf("") }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = rssMessage(e) }
            finally { busy = false }
        }
    }
    PanelBox {
        Strong("服务器简报", 19)
        Spacer(Modifier.height(7.dp))
        Small("仅适用于已配置的阅读助手。生成时，服务器可能调用付费 AI 处理指定的公开订阅摘录。默认关闭。", lines = 4)
        if (profile == null) OutlinedButton({
            work {
                val loaded = session.assistant { topics() }
                profile = loaded
                more = loaded.more
                less = loaded.less
            }
        }, enabled = !busy) { Text("连接阅读助手") }
        else {
            val prefs = checkNotNull(profile)
            val match = shelf.directory.feeds.count { it.id in prefs.rules }
            if (match > 0) TextButton({ applyRules = true }, enabled = !busy) {
                Text("从助手恢复 " + match + " 个来源的分区与频率")
            }
            Spacer(Modifier.height(12.dp))
            Strong("最近想读什么", 16)
            if (prefs.until > 0L) Small("主题截至 " + minuteTime(prefs.until))
            OutlinedTextField(more, { more = it.take(320) }, Modifier.fillMaxWidth(), label = { Text("多看一些") }, maxLines = 4)
            OutlinedTextField(less, { less = it.take(320) }, Modifier.fillMaxWidth(), label = { Text("少看一些") }, maxLines = 4)
            Options(InterestEngine.durations.map { it.toString() + " 天" }, days) { days = it }
            Small("只保存以上主题至阅读助手。请勿填写私人信息。", lines = 3)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton({
                    work {
                        profile = session.assistant { setTopics(more, less, InterestEngine.durations[days]) }
                        status = "主题已保存"
                    }
                }, enabled = !busy) { Text("保存主题") }
                TextButton({
                    work {
                        profile = session.assistant { setTopics("", "", 7) }
                        more = ""; less = ""; status = "已清空主题"
                    }
                }, enabled = !busy) { Text("清空主题") }
            }
            if (prefs.rankSources.isNotEmpty() && shelf.style.recommend) {
                PreferenceFlag("本次附带公开候选的编号和评分", scores) { scores = it }
            }
            Button({ confirm = true }, Modifier.fillMaxWidth(), enabled = !busy) { Text("生成今日简报") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Notice(status)
        brief?.let { result ->
            Small((if (result.stale) "缓存 · " else "更新于 ") + minuteTime(result.time))
            if (result.items.isEmpty()) Notice("助手暂时没有可展示的内容。")
            for (story in result.items) {
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Line)
                Small((if (story.outside) "订阅之外 · " else "") + BriefSource.displayTitle(story.source), Tide)
                Strong(BriefSource.articleLabel(story.source, story.title), 17, lines = 3)
                Small(story.summary, Print, lines = 8)
                TextButton({
                    try { c.startActivity(Intent(Intent.ACTION_VIEW, story.link.toUri())) }
                    catch (_: Exception) { status = "没有可打开原文的应用" }
                }) { Text("阅读原文") }
            }
        }
    }
    if (applyRules) AlertDialog({ applyRules = false }, title = { Text("恢复来源设置？") },
        text = { Text("会覆盖当前账号匹配来源的分区与频率。保留单篇选择，不自动开启手机通知。") },
        confirmButton = { TextButton({
            applyRules = false
            val settings = checkNotNull(profile)
            work { status = "已恢复 " + session.receiveRules(settings) + " 个来源的设置" }
        }) { Text("确认恢复") } },
        dismissButton = { TextButton({ applyRules = false }) { Text("取消") } })
    if (confirm) AlertDialog({ confirm = false }, title = { Text("确认本次生成？") },
        text = { Text("阅读助手可能把你设定的主题和公开订阅摘录交给 DeepSeek，可能产生费用。" +
            (if (scores) "本次还会发送获准来源的候选编号和分数。" else "本次不提交本机评分。") +
            "单篇说明和本机正文不会随请求上传。") },
        confirmButton = {
            TextButton({
                confirm = false
                val allow = scores && shelf.style.recommend
                scores = false
                work { brief = session.assistant { generate(shelf, allow) } }
            }) { Text("仅生成这一次") }
        }, dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}
