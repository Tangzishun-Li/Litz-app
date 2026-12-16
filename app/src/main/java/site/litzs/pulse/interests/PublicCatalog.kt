package site.litzs.pulse.interests

import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal data class PublicPage(val body: String, val next: Boolean? = null)
internal typealias FetchPage = suspend (String, Boolean) -> PublicPage

/** Only fixed public endpoints. No shared app credentials, cookie jar, redirect or arbitrary next URL. */
internal object InterestNetwork {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
    }

    suspend fun read(url: String, stars: Boolean): PublicPage = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("User-Agent", "Litz-Interests")
            .header("Accept", if (stars) "application/vnd.github.star+json" else "application/json").build()
        require(request.url.isHttps && request.url.host in setOf("api.github.com", "api.bilibili.com") &&
            request.url.port == 443 && request.url.username.isEmpty() && request.url.password.isEmpty())
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(InterestProblem("未能连接公开接口，请检查网络后重试。"))
            }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val page = response.use {
                        if (!it.isSuccessful) {
                            val hint = when (it.code) {
                                403, 412, 429 -> "公开访问受限，请稍后再试或导入自己的清单。"
                                404 -> "公开内容不存在、不可见或尚无正式版本。"
                                else -> "公开接口暂不可用（HTTP ${it.code}）。"
                            }
                            throw InterestProblem(hint)
                        }
                        val bytes = it.body.byteStream().readLimited(4 * 1024 * 1024)
                        PublicPage(bytes.decodeToString(), it.header("Link")?.contains("rel=\"next\""))
                    }
                    continuation.resume(page)
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        })
    }
}

internal fun Exception.explanation(): String =
    (this as? InterestProblem)?.display ?: "内容格式不符或读取中断，原有收藏仍保留。"

internal class PublicCatalog(private val fetch: FetchPage = InterestNetwork::read) {
    private val api = "https://api.github.com"
    private fun repository(json: JSONObject, now: Long): Keepsake? {
        val name = json.field("full_name")
        val id = json.optLong("id", 0L)
        if (!ShareLinks.repo(name) || id <= 0L || json.optBoolean("private")) return null
        val row = ShareLinks.parse("https://github.com/$name", now) ?: return null
        return row.copy(
            remoteId = id,
            stars = json.optLong("stargazers_count", 0).coerceAtLeast(0),
            language = json.field("language").take(60),
            caption = json.field("description").take(420),
            words = json.optJSONArray("topics").texts(16),
            license = json.optJSONObject("license")?.field("spdx_id","name").orEmpty().take(60),
            updated = sourceDay(json.field("pushed_at", "updated_at")),
            published = sourceDay(json.field("created_at")),
            unavailable = json.optBoolean("disabled"),
        )
    }

    /** Repeated pages, partial payloads and network failures cannot erase a prior snapshot. */
    suspend fun collect(raw: String, github: Boolean, now: Long, progress: (Int,Int) -> Unit): Batch {
        val key = if (github) raw.trim().lowercase(Locale.ROOT).also {
            if (!validUser(it)) throw InterestProblem("请填 GitHub 公开用户名，无需粘贴个人令牌。")
        } else ShareLinks.folder(raw) ?: throw InterestProblem("请填公开收藏夹编号，或含 fid 的收藏夹链接。")
        val label = if (github) "GitHub · $key" else "B 站 · $key"
        val rows = ArrayList<Keepsake>()
        val seen = hashSetOf<String>()
        var pages = 0
        var total = 0
        var missing = 0
        var gap = ""
        val maxPages = if (github) 50 else 150
        while (true) {
            currentCoroutineContext().ensureActive()
            if (pages == maxPages) {
                gap = "已到单次读取上限，可用自己的导出清单补充。"
                break
            }
            val n = pages + 1
            progress(n, rows.size)
            try {
                val page = if (github) fetch("$api/users/$key/starred?per_page=100&page=$n", true)
                    else fetch("https://api.bilibili.com/x/v3/fav/resource/list?media_id=$key&ps=20&pn=$n", false)
                val more: Boolean
                val values: JSONArray
                val folder: String
                if (github) {
                    values = limitedJson(page.body) as JSONArray
                    more = page.next ?: (values.length() == 100)
                    folder = "GitHub Stars"
                } else {
                    val result = limitedJson(page.body) as JSONObject
                    if (result.optInt("code", -1) != 0) throw InterestProblem("该收藏夹未向访客开放，或暂时限流。可改用自己的清单。")
                    val data = result.getJSONObject("data")
                    val info = data.optJSONObject("info")
                    val expected = info?.optInt("media_count", -1) ?: -1
                    more = data.getBoolean("has_more")
                    values = data.optJSONArray("medias") ?: if (expected == 0 && !more) JSONArray()
                        else throw InterestProblem("公开接口没有返回收藏列表。")
                    folder = info?.field("title").orEmpty().ifBlank { label }.take(64)
                    if (!more && expected > total + values.length()) gap = "清单共 $expected 条，部分内容不可见。"
                }
                require(values.length() <= if (github) 100 else 20)
                val before = seen.size
                total += values.length()
                for (i in 0 until values.length()) {
                    val json = values.optJSONObject(i)
                    val item = when {
                        json == null -> null
                        github -> repository(json.optJSONObject("repo") ?: json, now)?.copy(
                            saved = sourceDay(json.field("starred_at")), folders = setOf(folder))
                        json.optInt("type", 2) == 2 -> InterestImport.record(json, now, folder, true)
                        else -> null
                    }
                    if (item == null) missing++ else {
                        if (!seen.add(item.identified ?: item.key) && github) {
                            gap = "翻页时出现重复项目，可能遗漏了部分收藏，请稍后重新同步。"
                        }
                        rows.add(item)
                    }
                }
                pages++
                if (before == seen.size && (more || values.length() > 0)) {
                    gap = "页面没有新增可识别条目，已停止翻页。"
                    break
                }
                if (!more) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                gap = "第 $n 页 · " + e.explanation()
                break
            }
        }
        return Batch(unify(emptyList(), rows).entries, Capture(label, now, pages, total, missing, gap),
            if (github) key else "")
    }

    suspend fun discover(term: String, latest: Boolean, now: Long): List<Keepsake> {
        val keyword = term.trim()
        if (keyword.length !in 1..100) throw InterestProblem("请输入 1 到 100 个字符的项目关键词。")
        val query = URLEncoder.encode("$keyword archived:false", "UTF-8")
        val by = if (latest) "updated" else "stars"
        val page = fetch("$api/search/repositories?q=$query&sort=$by&order=desc&per_page=30", false)
        val data = limitedJson(page.body) as JSONObject
        if (data.optBoolean("incomplete_results")) throw InterestProblem("搜索未能完整返回，请缩小范围再试。")
        val items = data.getJSONArray("items")
        return (0 until items.length()).mapNotNull { repository(items.getJSONObject(it), now) }
    }

    suspend fun releases(cabinet: Cabinet, now: Long, progress: (Int,Int) -> Unit): Cabinet {
        val watched = cabinet.entries.filter { it.tracking && it.origin == Origin.GITHUB && !it.unavailable }
        val found = mutableMapOf<String,Edition>()
        var failed = 0
        var reason = ""
        for ((index, item) in watched.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(index + 1, watched.size)
            try {
                require(ShareLinks.repo(item.title))
                val page = fetch("$api/repos/${item.title}/releases/latest", false)
                val info = limitedJson(page.body) as JSONObject
                require(!info.optBoolean("prerelease") && !info.optBoolean("draft"))
                val tag = info.getString("tag_name").take(120)
                require(tag.isNotBlank())
                val prior = item.edition
                found[item.key] = Edition(tag, info.field("name").take(180), sourceDay(info.field("published_at")),
                    unseen = prior != null && (prior.tag != tag || prior.unseen))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                reason = e.explanation()
                if (reason.startsWith("公开访问受限") || reason.startsWith("未能连接")) break
            }
        }
        val pending = watched.size - found.size
        val summary = "已核对 ${found.size} / ${watched.size} 个项目" +
            if (failed == 0) "" else "，$pending 个保留旧结果。$reason"
        return cabinet.copy(
            entries = cabinet.entries.map { row -> found[row.key]?.let { row.copy(edition = it) } ?: row },
            lastChecked = now,
            updateInfo = summary,
        )
    }
}
