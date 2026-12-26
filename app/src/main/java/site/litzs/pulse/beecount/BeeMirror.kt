package site.litzs.pulse.beecount

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.Part
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Session-scoped, deliberately separate from BeeCount PATs, ordinary sync, and device backups.
internal val LocalBeeMirror = staticCompositionLocalOf<BeeMirror> { error("请选择本机账本") }
private const val LIMIT = BEE_FILE_MAX + 128
private data class MirrorConnection(val read: String, val write: String, val user: String, val token: String, val secret: String) {
    fun request(upload: Boolean): Request.Builder {
        val input = read.trim().toHttpUrl()
        val target = if (!upload || write.isBlank()) input else write.trim().toHttpUrl()
        require(input.isHttps && target.isHttps && input.host == target.host && input.port == target.port &&
            input.encodedPath == target.encodedPath && target.encodedPath != "/" &&
            target.username.isEmpty() && target.password.isEmpty() && target.fragment == null)
        require(':' !in user && user.none(Char::isISOControl) && token.none(Char::isISOControl))
        val b = Request.Builder().url(target).header("Cache-Control", "no-store")
        if (token.isNotEmpty()) {
            require(input.query == null && target.query == null)
            b.header("Authorization", if (user.isEmpty()) "Bearer $token" else Credentials.basic(user, token, Charsets.UTF_8))
        }
        return b
    }
}

private data class MirrorFile(val id: String, val rows: Map<String, BeeRow>, val etag: String?)
private data class Merge(
    val file: MirrorFile, val version: Long, val local: Map<String, BeeRow>,
    val aliases: Map<String, String>, val conflicts: List<String>, val missing: Int, val uploads: Int, val downloads: Int,
)
private fun BeeBookData.portable(): Map<String, BeeRow> {
    return entries.associate { row ->
        row.id to row.copy(date = row.date.withNano(0), receipt = null,
            noBudget = row.transfer || row.noBudget, noStats = row.transfer || row.noStats)
    }
}

private class PeriodConflict(val day: java.time.LocalDate) : Exception()

// Never conflate two ordinary charges. Require both generated id formats,
// the exact same plan id and the same civil day in both stored entries.
private fun checkPeriodicIds(local: Map<String, BeeRow>, remote: Map<String, BeeRow>) {
    for (old in local.values.asSequence() + remote.values.asSequence()) {
        if (!old.id.startsWith("plan-")) continue
        val separator = old.id.lastIndexOf('-')
        if (separator <= 5) continue
        val plan = old.id.substring(5, separator)
        val serial = old.id.substring(separator + 1)
        if (plan.trim() != plan || plan.toByteArray().size > 100 || serial.toUIntOrNull()?.toString() != serial) continue
        val id = "auto-" + plan + "-" + old.day
        if (local[id]?.day == old.day || remote[id]?.day == old.day) throw PeriodConflict(old.day)
    }
}

// A CSV copy has a local batch identifier. Adopt the remote identifier only after
// explicit review. A many-to-one match is never a safe automatic merge.
private fun matchImports(local: Map<String, BeeRow>, remote: Map<String, BeeRow>): Map<String, String> {
    checkPeriodicIds(local, remote)
    if (local.isEmpty() || remote.isEmpty()) return emptyMap()
    val sources = HashMap<String, String>()
    val used = HashSet<String>()
    val aliases = LinkedHashMap<String, String>()
    fun keys(id: String) = listOfNotNull(beeImportKey(id), beeDigest("litz|$id").take(32))
    local.keys.filterNot(remote::containsKey).forEach { id ->
        keys(id).forEach { key ->
            val other = sources.put(key, id)
            if (other != null && other != id) sources[key] = ""
        }
    }
    if (sources.isEmpty()) return emptyMap()
    remote.keys.filterNot(local::containsKey).forEach { id ->
        val matches = keys(id).mapNotNull(sources::get).distinct()
        if (matches.isNotEmpty()) {
            val match = matches.singleOrNull()
            if (match.isNullOrEmpty() || !used.add(match)) throw AmbiguousImports()
            aliases[id] = match
        }
    }
    return aliases
}

private class AmbiguousImports : Exception()

private fun wire(book: BeeBookData, file: MirrorFile): ByteArray {
    val wallets = book.accounts.associate { it.name to it.currency }
    val rows = JSONArray()
    file.rows.values.forEach { row ->
        val target = if (row.transfer) wallets.getValue(row.toAccount) else ""
        rows.put(BeeLocalJson.encodeRow(row).put("toCurrency", target))
    }
    return JSONObject().put("schema", 1).put("id", file.id).put("currency", book.currency)
        .put("entries", rows).toString().toByteArray().also { require(it.size <= BEE_FILE_MAX) }
}

private fun decode(bytes: ByteArray, tag: String, book: BeeBookData): MirrorFile {
    val objectData = JSONObject(String(bytes, Charsets.UTF_8))
    require(objectData.get("schema") == 1 && objectData.get("currency") == book.currency)
    val id = objectData.get("id") as String
    require(id.length in 1..128)
    val rows = objectData.getJSONArray("entries")
    require(rows.length() <= BEE_ROWS_LIMIT)
    val values = LinkedHashMap<String, BeeRow>()
    val wallets = book.accounts.associate { it.name to it.currency }
    for (i in 0 until rows.length()) {
        val data = rows.getJSONObject(i)
        val row = BeeLocalJson.decodeRow(data)
        require(row.receipt == null && row.date.nano == 0 && values.put(row.id, row) == null)
        if (row.transfer) {
            val target = if (data.has("toCurrency")) data.get("toCurrency") as String else row.currency
            require(row.noStats && row.noBudget && (wallets[row.toAccount] ?: row.currency) == target)
            require(target != row.currency || row.amount == row.toAmount)
        } else require(data.optString("toCurrency").isEmpty())
    }
    book.copy(entries = emptyList()).accept(values.values.toList())
    return MirrorFile(id, values, tag)
}

private suspend fun Call.transfer(): Pair<String?, ByteArray>? = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use {
                    if (call.request().method == "GET" && it.code == 404) return@use null
                    require(it.code in setOf(200,201,204))
                    val bytes = if (call.request().method == "GET") it.body.byteStream().beeRead(LIMIT) else byteArrayOf()
                    it.header("ETag") to bytes
                }
            }
            continuation.resumeWith(result)
        }
    })
}

internal class BeeMirror(
    private val app: Context,
    private val allowed: () -> Boolean = { true },
) {
    private var session = 0L
    var address by mutableStateOf("")
    var upload by mutableStateOf("")
    var user by mutableStateOf("")
    var token by mutableStateOf("")
    var secret by mutableStateOf("")
    var busy by mutableStateOf(false)
    var message by mutableStateOf("")
    var auto by mutableStateOf(false)
    var open by mutableStateOf(false)
    private var connected: String? = null
    private var baseline = emptySet<String>()
    private var preview by mutableStateOf<Merge?>(null)
    val attention get() = preview != null || message.startsWith("未确认") || message.startsWith("已停止同步")
    private val choices = mutableStateMapOf<String, Boolean>()
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).cookieJar(CookieJar.NO_COOKIES).build()

    fun clear() {
        session++
        client.dispatcher.cancelAll()
        auto = false
        connected = null
        baseline = emptySet()
        address = ""
        upload = ""
        token = ""
        secret = ""
        user = ""
        message = ""
        preview = null
        choices.clear()
    }

    suspend fun sync(library: BeeLibrary, apply: Boolean, automatic: Boolean, save: (BeeLibrary) -> Unit) {
        if (busy || library.hidden || !allowed() || !Part.BEECOUNT.enabled(app)) return
        val started = session
        fun available() = started == session && allowed() && Part.BEECOUNT.enabled(app)
        fun checkEnabled() {
            // Clearing a connection invalidates old work even after a quick re-unlock.
            if (!available()) throw CancellationException("记账同步会话已结束")
        }
        val book = library.active
        val config = MirrorConnection(address, upload, user, token, secret)
        busy = true
        try {
            require(secret.length in 12..256)
            config.request(true)
            val previous = connected
            val merge = if (apply) requireNotNull(preview).also { require(it.version == library.revision) } else {
                val response = client.newCall(config.request(false).get().build()).transfer()
                checkEnabled()
                val fetched = withContext(Dispatchers.Default) {
                    val file = if (response == null) {
                        require(previous == null)
                        MirrorFile(beeId(), emptyMap(), null)
                    } else {
                        val etag = requireNotNull(response.first)
                        require(etag.startsWith('"') && etag.endsWith('"') && etag.length <= 512)
                        val raw = beeSeal(BEE_SYNC, response.second, config.secret, true)
                        try { decode(raw, etag, book) } finally { raw.fill(0) }
                    }
                    require(previous == null || file.id == previous)
                    val local = book.portable().toMutableMap()
                    val aliases = matchImports(local, file.rows)
                    aliases.forEach { (remoteId, localId) ->
                        local[remoteId] = requireNotNull(local.remove(localId)).copy(id = remoteId)
                    }
                    val overlap = file.rows.keys.intersect(local.keys)
                    val different = overlap.filter { file.rows[it] != local[it] }
                    val missing = baseline.count { (it in local) != (it in file.rows) }
                    Merge(file, library.revision, local, aliases, different, missing, local.size - overlap.size, file.rows.size - overlap.size)
                }
                checkEnabled()
                choices.clear()
                if (!automatic || fetched.aliases.isNotEmpty() || fetched.conflicts.isNotEmpty() || fetched.missing > 0) {
                    preview = fetched
                    message = if (automatic) "有改动或删除需要核对，请打开「数据」。" else "请确认目标和合并范围。"
                    return
                }
                fetched
            }
            checkEnabled()
            require(merge.conflicts.all { choices.containsKey(it) })
            val next = LinkedHashMap(merge.local)
            merge.file.rows.forEach { (id, row) ->
                if (id !in next || choices[id] == true) next[id] = row
            }
            val merged = merge.file.copy(rows = next)
            val changes = merge.aliases.isNotEmpty() || next != merge.local
            val candidate = withContext(Dispatchers.Default) {
                val original = book.entries.associateBy { it.id }
                val entries = next.values.map { row ->
                    val old = original[merge.aliases[row.id] ?: row.id]
                    if (merge.local[row.id] == row) requireNotNull(old).copy(id = row.id) else row.copy(receipt = old?.receipt)
                }
                library.replacing(book.copy(entries = emptyList()).accept(entries)).also { it.validate() }
            }
            checkEnabled()
            if (next != merge.file.rows || merge.file.etag == null) {
                val content = withContext(Dispatchers.Default) {
                    val raw = wire(candidate.active, merged)
                    try { beeSeal(BEE_SYNC, raw, config.secret, false) } finally { raw.fill(0) }
                }
                checkEnabled()
                val request = config.request(true).put(content.toRequestBody())
                if (merge.file.etag == null) request.header("If-None-Match", "*") else request.header("If-Match", merge.file.etag)
                client.newCall(request.build()).transfer()
            }
            checkEnabled()
            connected = merged.id
            baseline = next.keys.toSet()
            preview = null
            choices.clear()
            message = if (changes) "远端已核对，本机保存结果请看账本提示。"
                else "已核对 ${next.size} 笔 · " + java.time.LocalTime.now().withNano(0)
            if (changes) save(candidate)
        } catch (e: CancellationException) { throw e }
        catch (e: PeriodConflict) {
            if (!available()) return
            preview = null
            choices.clear()
            auto = false
            message = "已停止同步，未写入两端。${e.day} 同一计划有 plan- 和 auto- 两种单号。" +
                "请先备份，按日期核对流水和小票。整理好一份完整账本后，断开连接并改用新的同步文件。"
        } catch (_: AmbiguousImports) {
            if (!available()) return
            preview = null
            auto = false
            message = "未确认同步结果。同一导入单号对应多笔流水，请先核对两端的导入批次。"
        } catch (_: Exception) {
            if (!available()) return
            preview = null
            message = "未确认同步结果。请核对网络、密码、账户币种及服务的 ETag 支持。跨币种转账需先在两端设置转入账户。"
            auto = false
        } finally { busy = false }
    }

    @Composable
    fun options(library: BeeLibrary, save: (BeeLibrary) -> Unit) {
        val scope = rememberCoroutineScope()
        TextButton(onClick = { open = !open }) { Text("跨端加密流水同步") }
        if (!open) return
        Text("仅本次打开账本期间连接。两端用同一文件、密码和本位币。仅合并流水，不传附件、余额、周期计划或云端凭证。")
        Text("跨币种转账请先在两端建立同名、同币种的转入账户。")
        Text("使用支持强 ETag 与条件写入的 HTTPS WebDAV 文件，或同一对象的 S3 / Supabase S3 兼容预签名读取、写入地址。")
        if (connected == null && preview == null && !busy) {
            fun changeAddress(s: String) { address = s; user = ""; token = ""; upload = ""; secret = "" }
            BeePassword(address, ::changeAddress, "HTTPS 文件或签名 GET 地址", 8192)
            BeePassword(upload, { upload = it }, "签名 PUT 地址 · WebDAV 留空", 8192)
            OutlinedTextField(user, { user = it }, label = { Text("WebDAV 用户名 · 留空使用 Bearer") }, singleLine = true)
            BeePassword(token, { token = it }, "访问密码或令牌 · 签名地址留空", 4096)
            BeePassword(secret, { secret = it }, "文件独立密码 · 至少 12 位")
        }
        if (message.isNotEmpty()) Text(message)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!busy) {
            TextButton(onClick = { scope.launch { sync(library, false, false, save) } }) { Text("读取远端并核对") }
            preview?.let { p ->
                Text("本机独有 ${p.uploads} · 远端独有 ${p.downloads} · 同一笔有差异 ${p.conflicts.size}")
                if (p.aliases.isNotEmpty()) {
                    Text("识别到 ${p.aliases.size} 笔同源导入。确认后每笔只保留一份，沿用远端编号，本机小票会保留。")
                }
                Text("其余独有的流水将全部保留，包括曾在另一端删除的记录。不同单号的相同内容仍会保留。")
                if (p.file.etag == null) Text("将创建新的加密文件。")
                var page by remember(p) { mutableIntStateOf(0) }
                val start = page * 8
                p.conflicts.subList(start, minOf(p.conflicts.size, start + 8)).forEach { id ->
                    val a = p.local.getValue(id)
                    val b = p.file.rows.getValue(id)
                    if (!library.hidden) {
                        fun describe(r: BeeRow) = listOfNotNull(
                            "${r.date} · ${r.title} · ${beePlain(r.amount)} ${r.currency}",
                            if (r.currency != library.active.currency) "折合 ${beePlain(r.baseAmount)} ${library.active.currency}" else null,
                            r.account.takeIf(String::isNotEmpty),
                            if (r.transfer) "→ ${r.toAccount} 到账 ${beePlain(r.toAmount)}" else null,
                            r.tags.joinToString(" ") { "#$it" }.ifBlank { null },
                            r.note.ifBlank { null },
                            if (r.noBudget && !r.transfer) "不计预算" else null,
                            if (r.noStats && !r.transfer) "不计统计" else null,
                        ).joinToString("  ")
                        Text("本机 ${describe(a)}\n远端 ${describe(b)}")
                    }
                    Row {
                        TextButton(onClick = { choices[id] = false }) { Text(if (choices[id] == false) "✓ 保留本机" else "保留本机") }
                        TextButton(onClick = { choices[id] = true }) { Text(if (choices[id] == true) "✓ 采用远端" else "采用远端") }
                    }
                }
                if (p.conflicts.size > 8) Row {
                    TextButton(enabled = page > 0, onClick = { page-- }) { Text("上页") }
                    TextButton(enabled = start + 8 < p.conflicts.size, onClick = { page++ }) { Text("下页") }
                    Text("已核对 ${choices.size} / ${p.conflicts.size}")
                }
                Button(enabled = p.version == library.revision && p.conflicts.all { it in choices },
                    onClick = { scope.launch { sync(library, true, false, save) } }) { Text("确认合并并同步两端") }
            }
            if (connected != null) {
                Row {
                    Checkbox(auto, { auto = it })
                    Text("本次停留期间每两分钟自动合并新增，遇到修改或删除暂停")
                }
            }
            TextButton(onClick = { clear() }) { Text("断开并清空连接") }
        }
    }

    @Composable
    fun follow(ui: BeeLocalState, library: BeeLibrary) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val eligible = !ui.busy && ui.pane == null && !ui.stale && ui.area != BeeArea.DATA && ui.selection.isEmpty()
        LaunchedEffect(lifecycle, eligible, auto, library.revision, preview != null) {
            if (auto && eligible && preview == null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(5000)
                while (isActive) {
                    sync(library, false, true) { next ->
                        if (!ui.busy && ui.pane == null && ui.library?.revision == next.revision) ui.save(next, "已同步新增流水")
                    }
                    delay(120000)
                }
            }
        }
    }
}

@Composable
internal fun BeeMirrorPanel(library: BeeLibrary, save: (BeeLibrary) -> Unit) {
    LocalBeeMirror.current.options(library, save)
}
