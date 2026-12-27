package site.litzs.pulse.data

import android.content.Context
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.interests.TopicSource
import site.litzs.pulse.interests.TopicSources

internal enum class TopicStage(val key: String, val label: String) {
    INTERESTED("interested", "感兴趣"), LATER("later", "以后再看"),
    TRIED("tried", "已试用"), WRITING("writing", "写作中"), ARCHIVED("archived", "归档"),
}

internal fun String.topicLength() = codePointCount(0, length)
private val topicTag = Regex("""[\p{L}\p{N}._+\-]{0,30}""")

private fun safeLink(value: String): Boolean {
    if (value.isEmpty()) return true
    if (value.topicLength() > 500 || value.any { it.isWhitespace() || it.isISOControl() }) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)
}

internal data class TopicFields(
    val stage: TopicStage = TopicStage.INTERESTED,
    val tried: Boolean = false,
    val selected: Boolean = false,
    val score: Int? = null,
    val tag: String = "",
    val summary: String = "",
    val note: String = "",
    val referenceUrl: String = "",
    val imageUrl: String = "",
) {
    override fun toString() = "TopicFields(private)"

    fun withStageRules() = copy(
        tried = tried || stage == TopicStage.TRIED,
        selected = selected && stage != TopicStage.ARCHIVED,
    )

    // Trim only the wire copy. Keep the exact text in encrypted local drafts until acknowledged.
    fun forStudio() = withStageRules().copy(
        tag = tag.trim(), summary = summary.trim(), note = note.trim(),
        referenceUrl = referenceUrl.trim(), imageUrl = imageUrl.trim(),
    )

    val error: String? get() = when {
        score != null && score !in 1..10 -> "评分应为 1 至 10 分，也可以不评分。"
        !topicTag.matches(tag) -> "标签最多 30 字，只含文字、数字或 . - _ +，不含 # 和空格。"
        summary.topicLength() > 600 -> "文章摘要最多 600 字。"
        note.topicLength() > 2000 -> "私人笔记最多 2000 字。"
        !safeLink(referenceUrl) -> "参考链接请用不含账号密码的 HTTPS 地址，最多 500 字。"
        !safeLink(imageUrl) -> "配图请用不含账号密码的 HTTPS 地址，最多 500 字。"
        else -> null
    }

    fun json(): JSONObject = JSONObject()
        .put("stage", stage.key).put("tried", tried)
        .put("selected", selected).put("score", score ?: JSONObject.NULL).put("tag", tag)
        .put("summary", summary).put("note", note)
        .put("referenceUrl", referenceUrl).put("imageUrl", imageUrl)

    companion object {
        fun parse(obj: JSONObject): TopicFields {
            val stage = TopicStage.entries.first { it.key == obj.get("stage") }
            // Parse booleans exactly. Applying stage rules to a response could mask server data loss.
            return TopicFields(stage, obj.get("tried") as Boolean, obj.get("selected") as Boolean,
                if (obj.get("score") === JSONObject.NULL) null else obj.get("score") as Int,
                obj.get("tag") as String, obj.get("summary") as String, obj.get("note") as String,
                obj.get("referenceUrl") as String, obj.get("imageUrl") as String)
        }
    }
}

/** Local drafts never contain the raw feed, other bookmarks, session credentials or publication metadata. */
internal data class TopicDraft(
    val repo: String,
    val source: TopicSource,
    val fields: TopicFields = TopicFields(),
    val site: String = "",
    val id: String = "",
    val version: Int = 0,
    val local: String = UUID.randomUUID().toString(),
) {
    init {
        require(TopicSources.repo(repo) == repo)
        require((id.isEmpty() && version == 0) ||
            (site.isNotEmpty() && topicId.matches(id) && version > 0))
        require(topicId.matches(local))
    }

    override fun toString() = "TopicDraft(private)"

    fun matches(other: TopicDraft): Boolean = repo.equals(other.repo, true) &&
        (id.isBlank() || id == other.id) && (site.isBlank() || site == other.site)

    fun request(origin: String): JSONObject {
        val sent = fields.forStudio()
        require(site == origin && sent.error == null)
        return if (id.isEmpty()) sent.json().put("repo", repo).put("source", source.key)
        else sent.json().put("version", version)
    }

    fun localCopy() = fields.json().put("repo", repo).put("source", source.key)
        .put("site", site).put("id", id).put("version", version).put("local", local)
}

private val topicId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

internal const val TOPIC_PATH = "/repo-topics"
internal fun topicRoute(method: String, path: String): Boolean = when (method) {
    "GET", "POST" -> path == TOPIC_PATH
    "PUT" -> path.startsWith("$TOPIC_PATH/") && topicId.matches(path.removePrefix("$TOPIC_PATH/"))
    else -> false
}

internal data class RepoTopic(
    val draft: TopicDraft,
    val publishedIn: List<String> = emptyList(),
    val drafts: List<String> = emptyList(),
    private val discoveredOn: LocalDate? = null,
    private val createdAt: Instant? = null,
) {
    override fun toString() = "RepoTopic(private)"

    // The discovery day is a calendar date. Only the fallback UTC instant follows the phone's zone.
    fun dateLabel(zone: ZoneId = ZoneId.systemDefault()): String? {
        discoveredOn?.let { return "发现 $it" }
        val instant = createdAt ?: return null
        return runCatching { instant.atZone(zone).toLocalDate() }.getOrNull()
            ?.takeIf { it.year in 1..9999 }?.let { "入库 $it" }
    }

    companion object {
        fun receipt(obj: JSONObject, submitted: TopicDraft): RepoTopic {
            val result = try { parse(obj, submitted.site) } catch (_: Exception) {
                throw StudioError("站点回执不完整，本机副本已保留。请重新读取站点。")
            }
            val saved = result.draft
            if (!submitted.matches(saved) || saved.repo != submitted.repo || saved.source != submitted.source ||
                saved.version != submitted.version + 1 || saved.fields != submitted.fields.forStudio()) {
                throw StudioError("站点回执与提交内容不一致，本机副本已保留。请重新读取站点后对照。")
            }
            return result
        }

        fun parse(obj: JSONObject, site: String): RepoTopic {
            fun titles(key: String): List<String> {
                val array = obj.getJSONArray(key)
                return List(array.length()) { array.getJSONObject(it).getString("title") }
            }
            val draft = TopicDraft(
                obj.get("repo") as String, TopicSource.entries.first { it.key == obj.get("source") },
                TopicFields.parse(obj), site, obj.get("id") as String, obj.get("version") as Int,
            )
            require(draft.id.isNotEmpty() && draft.fields.error == null)
            val discovered = (obj.opt("discoveredOn") as? String)?.takeIf { it.length == 10 }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year in 1..9999 }
            val created = (obj.opt("createdAt") as? String)?.takeIf { it.length in 16..40 }
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            return RepoTopic(draft, titles("publishedIn"), titles("drafts"), discovered, created)
        }

        fun list(obj: JSONObject, site: String): List<RepoTopic> {
            if (obj.opt("schema") != 1) throw StudioError("此站点尚不支持当前版本的选题工作台。可以继续存本机。")
            val items = obj.getJSONArray("items")
            val list = List(items.length()) { parse(items.getJSONObject(it), site) }
            require(list.distinctBy { it.draft.id }.size == list.size &&
                list.distinctBy { it.draft.repo.lowercase() }.size == list.size)
            return list
        }
    }
}

/** One small encrypted queue of unsynced edits only, outside archives and automatic backup. */
internal class TopicDrafts(context: Context) {
    private val app = context.applicationContext
    private val secret = LocalSecret(app, "studio-topic-drafts-v1")

    private companion object { val mutex = Mutex() }

    private fun read(): List<TopicDraft> {
        val box = secret.load()?.let(::JSONObject) ?: return emptyList()
        check(box.getInt("schema") == 1)
        val rows = box.getJSONArray("items")
        return List(rows.length()) { index ->
            val obj = rows.getJSONObject(index)
            TopicDraft(
                obj.getString("repo"), TopicSource.entries.first { it.key == obj.getString("source") },
                TopicFields.parse(obj), obj.getString("site"), obj.getString("id"), obj.getInt("version"),
                obj.getString("local"),
            )
        }
    }

    suspend fun list(site: String?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(Part.BLOG.enabled(app))
            read().filter { it.site.isEmpty() || it.site == site }
        }
    }

    // A second window or a late acknowledgement must never replace a more recent edit.
    suspend fun replace(previous: TopicDraft?, next: TopicDraft?) = change(previous, next, closing = false)

    // Only the last dirty editor may finish sealing user input during teardown. No network,
    // cache update, deletion, site reassignment or module reactivation is permitted here.
    suspend fun retainEdit(previous: TopicDraft?, next: TopicDraft, site: String?) {
        require(next.site.isEmpty() || next.site == site)
        require(previous == null || previous.site == next.site)
        change(previous, next, closing = true)
    }

    private suspend fun change(previous: TopicDraft?, next: TopicDraft?, closing: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val id = checkNotNull(previous ?: next).local
            require(next == null || next.local == id)
            val all = read()
            val old = all.firstOrNull { it.local == id }
            if (old == next) return@withLock
            if (old != previous) throw StudioError("另一窗口改过此副本。请先复制当前笔记，再重新打开选题。")
            val updated = listOfNotNull(next) + all.filterNot { it.local == id }
            val text = if (updated.isEmpty()) null else JSONObject().put("schema", 1)
                .put("items", JSONArray(updated.map { it.localCopy() })).toString()
            if (text != null && text.toByteArray().size > 65_536)
                throw StudioError("本机待同步选题空间已满。请先复制当前笔记，再同步或移除其他副本。")
            currentCoroutineContext().ensureActive()
            check(closing || Part.BLOG.enabled(app))
            secret.save(text)
        }
    }
}
