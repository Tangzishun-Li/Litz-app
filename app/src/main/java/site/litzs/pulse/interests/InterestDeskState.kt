package site.litzs.pulse.interests

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import site.litzs.pulse.data.Part
import site.litzs.pulse.rss.BriefDocument
import site.litzs.pulse.rss.BriefSource

/** Only foreground, explicitly requested work. Stopping this Part never touches another module's client. */
internal object InterestSessions {
    private val jobs = CopyOnWriteArraySet<Job>()
    fun register(job: Job) {
        jobs.add(job)
        job.invokeOnCompletion { jobs.remove(job) }
    }
    fun stop() = jobs.forEach { it.cancel() }
}

internal enum class Shelf(val label: String) {
    SAVED("收藏"), EXPLORE("发现"), NEWS("动态"), TIME("时光")
}
internal enum class Overlay { ADD, SEARCH, PREVIEW, FILTER, DETAILS, REPORT, SUBJECT, PROFILE }

internal data class Gallery(
    val atlas: Atlas,
    val index: EntryIndex,
    val dates: History,
    val topics: List<String>,
    val years: List<Int>,
    val imports: List<Int>,
) {
    companion object {
        fun of(atlas: Atlas): Gallery {
            val cabinet = atlas.active
            val rows = cabinet.entries
            val groups = rows.flatMap { listOf(it.theme) + it.topics + it.folders }.groupingBy { it }.eachCount()
            return Gallery(atlas, EntryIndex(rows), cabinet.history(LocalDate.now()), groups.entries.sortedByDescending { it.value }.map { it.key },
                rows.mapNotNull { it.saved?.year }.distinct().sortedDescending(),
                rows.map { it.dayImported.year }.distinct().sortedDescending())
        }
    }
}

internal data class Review(val batch: Batch, val existing: Set<String>, val noLongerListed: Int)

@Stable
internal class InterestDeskState(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val vault = InterestVault(app)
    private val public = PublicCatalog()
    private var task: Job? = null
    var gallery by mutableStateOf<Gallery?>(null)
        private set
    val cabinet get() = gallery?.atlas?.active ?: Cabinet()
    var busy by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
    var failed by mutableStateOf(false)
        private set
    var overlay by mutableStateOf<Overlay?>(null)
    var shelf by mutableStateOf(Shelf.SAVED)
    var filter by mutableStateOf(Browse())
    var inputPage by mutableIntStateOf(0)
    var pasted by mutableStateOf("")
    var user by mutableStateOf("")
    var folder by mutableStateOf("")
    var review by mutableStateOf<Review?>(null)
    var row by mutableStateOf<Keepsake?>(null)
    var portrait by mutableStateOf<Portrait?>(null)
    var search by mutableStateOf("")
    var latest by mutableStateOf(false)
    var found by mutableStateOf<List<Keepsake>?>(null)
    var foundLabel by mutableStateOf("")
    var briefDocument by mutableStateOf<BriefDocument?>(null)
    var briefPosition by mutableStateOf<Int?>(null)
        private set

    init {
        scope.launch {
            InterestVault.incomingRevision.collect { revision ->
                if (revision == 0L || gallery == null) return@collect
                // Wait for the editor to close. Its original revision still
                // protects the newer disk contents if the user tries to save.
                snapshotFlow { busy.isEmpty() && overlay == null }.first { it }
                if ((gallery?.atlas?.revision ?: Long.MAX_VALUE) < revision) load()
            }
        }
    }

    fun hint(text: String, error: Boolean = false) {
        failed = error
        notice = text
    }

    fun cancel() {
        task?.cancel()
        task = null
        busy = ""
    }

    fun dismiss() {
        cancel()
        overlay = null
        review = null
        row = null
        portrait = null
        hint("")
    }

    fun openAdd(mode: Int = 0) {
        hint("")
        inputPage = mode
        user = cabinet.github
        overlay = Overlay.ADD
    }

    fun details(item: Keepsake) {
        hint("")
        row = item
        overlay = Overlay.DETAILS
    }

    fun browse(next: Browse) {
        dismiss()
        shelf = Shelf.SAVED
        filter = next
    }

    private fun start(text: String, action: suspend CoroutineScope.() -> Unit) {
        if (busy.isNotEmpty() || !Part.INTERESTS.enabled(app)) return
        hint("")
        busy = text
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StaleInterestSnapshot) {
                resetSpace()
                gallery = null
                hint("另一个窗口已更新收藏。本次未写入，请重新读取后再操作。", true)
            } catch (e: Exception) {
                hint(if (gallery == null) "无法打开本机加密收藏。请保留应用数据，解锁设备后重试。"
                    else e.explanation(), true)
            } finally {
                if (task === coroutineContext.job) {
                    task = null
                    busy = ""
                }
            }
        }
        InterestSessions.register(job)
        task = job
        job.start()
    }

    fun load() = start("整理本机收藏") {
        gallery = withContext(Dispatchers.IO) { Gallery.of(vault.load()) }
    }

    fun openBrief(fallback: () -> Unit, preview: BriefDocument? = null, position: Int? = null) {
        if (!Part.INTERESTS.enabled(app)) return
        start("读取原刊") {
            val document = try {
                withContext(Dispatchers.IO) {
                    if (preview == null) BriefSource.latestForCurrent(app)
                    else if (Part.READ_YOU.enabled(app) && BriefSource.isCurrentAccount(app, preview.account))
                        BriefSource.loadCached(app, preview.account, preview.entryId, preview.feedId)
                    else null
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (!Part.INTERESTS.enabled(app)) return@start
            if (document != null && Part.READ_YOU.enabled(app) && BriefSource.isCurrentAccount(app, document.account)) {
                // An edited issue must never open a different repository at the old position.
                briefPosition = position?.takeIf { index ->
                    val selected = preview?.digest?.items?.getOrNull(index)
                    selected != null && selected == document.digest.items.getOrNull(index)
                }
                briefDocument = document
            } else {
                closeBrief()
                hint("")
                fallback()
            }
        }
    }

    fun closeBrief() {
        briefDocument = null
        briefPosition = null
    }

    fun adoptBrief(atlas: Atlas) {
        gallery = gallery?.let { it.copy(atlas = atlas) } ?: Gallery.of(atlas)
    }

    private suspend fun persist(next: Atlas) {
        val snapshot = withContext(Dispatchers.IO) {
            val prepared = Gallery.of(next)
            prepared.copy(atlas = vault.save(next))
        }
        gallery = snapshot
    }

    private fun resetSpace() {
        filter = Browse()
        search = ""
        found = null
        foundLabel = ""
        pasted = ""
        user = ""
        folder = ""
        review = null
        portrait = null
        row = null
        shelf = Shelf.SAVED
        overlay = null
    }

    fun selectSpace(index: Int) = start("切换空间") {
        val atlas = checkNotNull(gallery).atlas
        persist(atlas.copy(current = index))
        resetSpace()
    }

    private suspend fun preview(batch: Batch) {
        val before = checkNotNull(gallery).atlas
        val target = if (batch.user.isNotBlank()) before.githubSpace(batch.user) else before
        val preview = withContext(Dispatchers.Default) {
            val existing = EntryIndex(target.active.entries)
            val known = batch.rows.filter { existing.find(it) != null }.mapTo(hashSetOf()) { it.key }
            val missing = if (batch.user.isNotBlank() && !batch.capture.partial) {
                val current = EntryIndex(batch.rows)
                target.active.entries.count {
                    it.origin == Origin.GITHUB && "GitHub Stars" in it.folders && !it.unavailable && current.find(it) == null
                }
            } else 0
            Review(batch, known, missing)
        }
        if (batch.rows.isEmpty() && preview.noLongerListed == 0) {
            if (target.active.github == before.active.github)
                persist(before.change(before.active.report(batch.capture)))
            hint(batch.capture.gap.ifBlank { "没有找到公开收藏，原有记录已保留。" }, true)
            return
        }
        review = preview
        overlay = Overlay.PREVIEW
    }

    fun fromText() = start("正在本机预览") {
        val text = pasted
        preview(withContext(Dispatchers.IO) { InterestImport.file(text, now()) })
    }

    fun fromFile(uri: Uri) = start("读取所选文件") {
        val batch = withContext(Dispatchers.IO) {
            require(uri.scheme == "content" && uri.authority?.substringAfterLast('@')?.startsWith(app.packageName) == false)
            val content = checkNotNull(app.contentResolver.openInputStream(uri)).use { it.readLimited() }
            InterestImport.file(content.decodeToString(throwOnInvalidSequence = true), now())
        }
        preview(batch)
    }

    fun sync(github: Boolean) = start("读取公开收藏") {
        val value = if (github) user else folder
        val parent = this
        val batch = withContext(Dispatchers.IO) {
            public.collect(value, github, now()) { page, count ->
                parent.launch {
                    if (task === parent.coroutineContext.job) busy = "第 $page 页 · 已读取 $count 条"
                }
            }
        }
        preview(batch)
    }

    fun commit(excluded: Set<String>) = start("保存到本机") {
        val value = checkNotNull(review)
        val atlas = checkNotNull(gallery).atlas
        val selection = value.batch.rows.filterNot { it.key in excluded }
        if (selection.isEmpty() && (value.batch.rows.isNotEmpty() || value.noLongerListed == 0))
            throw InterestProblem("请至少选择一项。")
        val next = withContext(Dispatchers.Default) { value.batch.applyTo(atlas, selection) }
        persist(next)
        resetSpace()
        val matched = selection.count { it.key in value.existing }
        val missing = if (excluded.isEmpty() && value.noLongerListed > 0)
            "${value.noLongerListed} 条不再可见。" else ""
        hint("新增 ${selection.size - matched} 条，合并 $matched 条。${missing}已保留原有备注和专题。")
    }

    fun discover() = start("正在查找公开项目") {
        val keyword = search
        val order = latest
        val list = withContext(Dispatchers.IO) { public.discover(keyword, order, now()) }
        found = list
        foundLabel = keyword.trim() + if (order) " · 最近推送" else " · 星标最多"
    }

    fun refresh() = start("检查正式版本") {
        val atlas = checkNotNull(gallery).atlas
        val parent = this
        val latest = withContext(Dispatchers.IO) {
            public.releases(atlas.active, now()) { n, count ->
                parent.launch {
                    if (task === parent.coroutineContext.job) busy = "正在核对 $n / $count"
                }
            }
        }
        persist(atlas.change(latest))
    }

    private fun edit(message: String, change: (Cabinet) -> Cabinet) = start("正在保存") {
        val atlas = checkNotNull(gallery).atlas
        val updated = withContext(Dispatchers.Default) { change(atlas.active) }
        persist(atlas.change(updated))
        overlay = null
        row = null
        portrait = null
        hint(message)
    }

    fun save(item: Keepsake) = edit("已保存在本机") { before ->
        val old = before.entries.firstOrNull { it.key == item.key && !it.conflictsWith(item) }
        if (item.tracking && old?.tracking != true && before.entries.count { it.tracking } >= 12)
            throw InterestProblem("最多同时追踪 12 个项目。可在动态里取消不再关注的项目。")
        if (old != null) before.copy(entries = before.entries.map { if (it.key == item.key) item else it })
        else {
            if (before.entries.size >= MAX_ROWS) throw InterestProblem("本空间最多一万条，未添加本次收藏。")
            val added = item.copy(saved = LocalDate.now(), imported = now())
            before.copy(entries = unify(before.entries, listOf(added)).entries)
        }
    }

    fun remove(item: Keepsake) = edit("已从本机移除，原平台收藏不变。") { before ->
        before.removeKey(item.key, System.currentTimeMillis())
    }

    fun analysis(enabled: Boolean) = edit(if (enabled) "已开启本机分析。" else "分析已关闭，收藏仍保留。") {
        it.copy(analyze = enabled)
    }

    fun hide(topic: String?) = edit(if (topic == null) "已恢复所有主题。" else "已从时光中隐藏，原收藏保留。") {
        it.copy(hidden = if (topic == null) emptySet() else it.hidden + topic)
    }

    fun markRead() = edit("已标记为已读") { cabinet ->
        cabinet.copy(entries = cabinet.entries.map { it.copy(edition = it.edition?.copy(unseen = false)) })
    }

    private fun now() = System.currentTimeMillis() / 1000L
}
