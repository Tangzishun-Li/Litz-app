package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.data.*
import site.litzs.pulse.interests.TopicSource

internal enum class TopicPage(val label: String) {
    LIST("选题库"), STARS("星标"), RADAR("GitHub 仓库发现"), MANUAL("手填"),
}

internal class TopicEdit(val initial: TopicDraft, local: Boolean, val radarScore: Int? = null) {
    var value by mutableStateOf(initial)
    var stored by mutableStateOf(initial.takeIf { local })
    var discarded = false
    val dirty get() = value != (stored ?: initial)
    val lock = Mutex()
}

// Only finishes a pending local edit on activity teardown. Never used for a network operation.
private val topicDraftScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

@Stable
internal class TopicDeskState(
    context: Context,
    private val scope: CoroutineScope,
    val studio: BlogStudio?,
) {
    private val app = context.applicationContext
    private val drafts = TopicDrafts(app)
    private var request: Job? = null
    var local by mutableStateOf<List<TopicDraft>?>(null)
        private set
    var remote by mutableStateOf<List<RepoTopic>?>(null)
        private set
    var editor by mutableStateOf<TopicEdit?>(null)
        private set
    var refreshRequired by mutableStateOf(false)
        private set
    var page by mutableStateOf(TopicPage.LIST)
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
    var warning by mutableStateOf("")
    var paste by mutableStateOf("")
    var pastedRepos by mutableStateOf(emptyList<String>())
    var radar by mutableStateOf<RadarMode?>(null)
    var manual by mutableStateOf("")
    var filter by mutableIntStateOf(0)
    var query by mutableStateOf("")

    private fun current() = BlogStudio.active === studio && Part.BLOG.enabled(app)
    private fun visible(rows: List<TopicDraft>) =
        if (studio?.topicPermission?.value?.denied == true) rows.filter { it.id.isEmpty() } else rows

    private fun work(network: Boolean = false, block: suspend () -> Unit) {
        if (busy || !current()) return
        busy = true
        warning = ""
        notice = ""
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if ((e as? StudioError)?.status == 403) denyTopics()
                if ((e as? StudioError)?.status == 409) refreshRequired = true
                warning = (e as? StudioError)?.message ?: if (network)
                    "无法确认站点结果，请检查网络和站点版本，重新读取后再试。"
                else "无法存取加密副本，请解锁手机并检查剩余空间。"
            } finally {
                busy = false
                request = null
            }
        }
        if (network) request = job
        job.start()
    }

    fun stop() {
        request?.let {
            it.cancel()
            refreshRequired = true
            warning = "已停止等待。操作可能已送达，请重新读取站点确认。"
        }
        val edit = editor ?: return
        if (edit.dirty) topicDraftScope.launch { autoSave(edit, closing = true) }
    }

    fun denyTopics() {
        refreshRequired = true
        remote = null
        local = local?.filter { it.id.isEmpty() }
        val edit = editor
        if (edit != null && edit.value.id.isNotEmpty()) {
            editor = null
            page = TopicPage.LIST
            if (edit.dirty) topicDraftScope.launch { autoSave(edit, closing = true) }
        }
        notice = ""
        warning = "当前会话没有选题权限，请检查站点授权后重新读取。"
    }

    fun load(seed: TopicDraft?) = work {
        val list = drafts.list(studio?.site)
        if (!current()) return@work
        local = visible(list)
        if (studio?.topicPermission?.value?.denied == true) denyTopics()
        if (seed != null) pick(seed.repo, seed.source, seed.fields.score)
    }

    fun refresh() = work(network = true) {
        val session = studio ?: return@work
        refreshRequired = true
        val list = session.topics(app)
        val pending = drafts.list(session.site)
        currentCoroutineContext().ensureActive()
        if (!current()) return@work
        if (session.topicPermission.value.denied) {
            denyTopics()
            return@work
        }
        local = pending
        remote = list
        refreshRequired = false
        editor?.let { open ->
            if (open.value.id.isBlank() && open.stored == null && !open.dirty) {
                list.firstOrNull { it.draft.repo.equals(open.value.repo, true) }?.let { edit(it.draft) }
            }
        }
        notice = "已读取 ${list.size} 条站点选题"
    }

    fun edit(value: TopicDraft, radarScore: Int? = null) {
        notice = ""
        warning = ""
        editor = TopicEdit(value, local.orEmpty().any { it.local == value.local }, radarScore)
    }

    fun pick(repo: String, source: TopicSource, score: Int? = null) {
        val pending = local.orEmpty().firstOrNull { it.repo.equals(repo, true) }
        val existing = remote.orEmpty().firstOrNull { it.draft.repo.equals(repo, true) }
        val known = pending ?: existing?.draft
        if (known != null) edit(known, score?.takeIf { it != known.fields.score })
        else edit(TopicDraft(repo, source, TopicFields(score = score), site = studio?.site.orEmpty()))
    }

    private suspend fun store(edit: TopicEdit, remove: Boolean = false, acknowledged: TopicDraft? = null,
                              closing: Boolean = false) = edit.lock.withLock {
        if (edit.discarded) return@withLock
        if (acknowledged != null) check(current() && editor === edit &&
            edit.value == acknowledged && edit.stored == acknowledged)
        // A user can discard before the first debounce fires. Even with no disk entry, close
        // this editor under its lock so a queued lifecycle flush cannot resurrect the draft.
        if (remove && edit.stored == null) {
            edit.discarded = true
            return@withLock
        }
        val next = if (remove) null else edit.value
        // Never cancel between committing the atomic file and advancing our optimistic token.
        withContext(NonCancellable) {
            if (closing && next != null) drafts.retainEdit(edit.stored, next, studio?.site)
            else drafts.replace(edit.stored, next)
            edit.stored = next
            edit.discarded = remove
            if (current()) local = visible(listOfNotNull(next) + local.orEmpty().filterNot { it.local == edit.value.local })
        }
    }

    suspend fun autoSave(edit: TopicEdit, closing: Boolean = false) {
        try {
            if (edit.dirty) store(edit, closing = closing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (editor === edit) warning = (e as? StudioError)?.message ?: "自动保存失败，请检查手机剩余空间。"
        }
    }

    fun finish(save: Boolean = false) {
        val edit = editor ?: return
        work {
            if (save || edit.dirty) {
                store(edit)
                notice = "已保存到本机，未发送给站点"
            }
            editor = null
        }
    }

    fun discard() = work {
        val edit = editor ?: return@work
        store(edit, remove = true)
        notice = "已移除本机副本，站点与原收藏未更改"
        editor = null
    }

    fun sync(edit: TopicEdit, approved: TopicDraft) = work(network = true) {
        val session = studio ?: return@work
        check(editor === edit && edit.value == approved && !refreshRequired)
        val snapshot = checkNotNull(remote)
        val latest = snapshot.firstOrNull { it.draft.repo.equals(approved.repo, true) }?.draft
        check(if (latest == null) approved.id.isEmpty() else approved.matches(latest) && latest.version == approved.version)
        val upload = approved.copy(site = session.site)
        require(approved.site.isEmpty() || approved.site == session.site)
        // Explicit confirmation binds an offline idea to this site, even if the reply is lost.
        edit.value = upload
        try {
            store(edit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: StudioError) {
            throw e
        } catch (_: Exception) {
            throw StudioError("无法保存本机副本，本次未同步。请先检查手机剩余空间。")
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return@work
        refreshRequired = true
        val result = session.saveTopic(app, upload)
        currentCoroutineContext().ensureActive()
        if (!current()) return@work
        remote = listOf(result) + snapshot.filterNot { it.draft.id == result.draft.id }
        refreshRequired = false
        try {
            store(edit, remove = true, acknowledged = upload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw StudioError("站点已同步，但本机副本有变化或未能移除。请重新打开后对照。")
        }
        editor = null
        page = TopicPage.LIST
        notice = "已同步 ${result.draft.repo} · 第 ${result.draft.version} 版"
    }
}
