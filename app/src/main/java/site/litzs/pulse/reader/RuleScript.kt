package site.litzs.pulse.reader

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import site.litzs.pulse.LitzApplication
import site.litzs.pulse.data.Part

/** One process connection, one new JS isolate per parsed page. Do not install message
 * ports, a WebView, Java objects, a console callback, a cookie jar or a fetch API.
 * Only the code, its page fragment, search text, page number and base URL enter V8. */
internal class ScriptEngine(private val app: LitzApplication) {
    private var process: JavaScriptSandbox? = null
    private val leases = mutableSetOf<JavaScriptIsolate>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idle: Job? = null

    @Synchronized
    fun open(): JavaScriptIsolate {
        check(Part.READER.enabled(app)) { "阅读模块已关闭" }
        check(Looper.myLooper() != Looper.getMainLooper())
        require(JavaScriptSandbox.isSupported()) { "系统暂不支持隔离脚本，请更新 Android System WebView" }
        idle?.cancel()
        try {
            val sandbox = process ?: JavaScriptSandbox.createConnectedInstanceAsync(app)
                .let { pending ->
                    try { pending.get(6, TimeUnit.SECONDS) }
                    catch (e: Exception) { pending.cancel(true); throw e }
                }.also { process = it }
            val params = IsolateStartupParameters()
            if (sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE) &&
                sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION) &&
                sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
                params.setMaxHeapSizeBytes(16L shl 20)
                params.setMaxEvaluationReturnSizeBytes(768 shl 10)
            } else error("当前 WebView 不支持资源限制，请更新后再试")
            check(Part.READER.enabled(app)) { "阅读模块已关闭" }
            return sandbox.createIsolate(params).also { leases.add(it) }
        } catch (e: Exception) {
            if (leases.isEmpty()) disconnect()
            if (e is IllegalStateException && e.message?.startsWith("当前 WebView") == true) throw e
            error("隔离进程连接失败，请更新 Android System WebView 后重试")
        }
    }

    @Synchronized fun connected() = process != null

    /** Called off the main thread. Late finally blocks cannot release a new page's lease. */
    @Synchronized fun stop() {
        idle?.cancel()
        idle = null
        leases.forEach { runCatching { it.close() } }
        leases.clear()
        disconnect()
    }

    private fun disconnect() {
        runCatching { process?.close() }
        process = null
    }

    @Synchronized
    fun release(isolate: JavaScriptIsolate, failed: Boolean) {
        if (!leases.remove(isolate)) return
        runCatching { isolate.close() }
        if (leases.isEmpty()) {
            if (failed) disconnect()
            else idle = scope.launch {
                delay(30_000L)
                synchronized(this@ScriptEngine) { if (leases.isEmpty() && isActive) disconnect() }
            }
        }
    }
}

internal class RuleScript private constructor(
    private val c: Context, private val site: ReadingSource, private val base: String,
    private val key: String, private val page: Int, private val job: Job?, private val bookId:String,
) {
    private val engine = (c.applicationContext as LitzApplication).ruleEngine
    private var isolate: JavaScriptIsolate? = null
    private var expires = 0L
    private var calls = 0
    private var failed = false
    private var bytesLeft = 12 shl 20

    private fun execute(source: String): String {
        job?.ensureActive()
        check(Part.READER.enabled(c)) { "阅读模块已关闭" }
        require(source.length <= 1_200_000) { "单次脚本输入过大" }
        bytesLeft -= source.toByteArray().size
        require(bytesLeft >= 0 && ++calls <= 2048) { "脚本处理的内容过多" }
        val js = requireNotNull(isolate)
        val remaining = minOf(800L, expires - SystemClock.elapsedRealtime())
        try {
            if (remaining <= 0) throw TimeoutException()
            return js.evaluateJavaScriptAsync(source).get(remaining, TimeUnit.MILLISECONDS)
                .also { job?.ensureActive() }
        } catch (ce: CancellationException) {
            failed = true
            throw ce
        } catch (_: TimeoutException) {
            failed = true
            error("脚本超时，已停止这次解析")
        } catch (_: Exception) {
            failed = true
            error("脚本无法在隔离环境运行。请检查规则、资源限制或是否需要网页和 Java 接口。")
        }
    }

    fun run(code: String, input: Any): Any? {
        require(code.isNotBlank() && code.length <= 48_000) { "脚本为空或过长" }
        RuleAccess.requireScript(c,site)
        if (isolate == null) {
            val bindings=RuleVariables.prelude(RuleVariables.load(c,site,bookId))
            isolate = engine.open()
            expires = SystemClock.elapsedRealtime() + 5_000L
            execute(bindings)
            val lib = site.raw.field("jsLib")
            if (lib.isNotBlank()) {
                require(lib.length <= 128_000 && !lib.trimStart().startsWith("http",true)) { "不加载额外的远程脚本" }
                execute(lib + "\n;void 0")
            }
        }
        val data = when(input) {
            is JSONObject, is JSONArray -> input.toString()
            else -> JSONObject.quote(input.toString())
        }
        // The compatibility object is plain JavaScript. In particular there is no
        // Java/Android bridge, no persistence and no ajax(), connect() or openUrl().
        val expression = if (code.trimStart().startsWith("return "))
            "(function(){\n" + code + "\n}).call(null)" else code
        val source = """(function(){
            let result=JSON.parse(""" + JSONObject.quote(data) + """);
            const key=""" + JSONObject.quote(key) + """,page=""" + page + """,baseUrl=""" +
            JSONObject.quote(base) + """;
                        const value=eval(""" + JSONObject.quote(expression) + """);
            return JSON.stringify(value===undefined ? result : value);
        })()"""
        val output = execute(source)
        bytesLeft -= output.toByteArray().size
        require(bytesLeft >= 0) { "脚本结果过大" }
        return runCatching { JSONTokener(output).nextValue() }.getOrNull()?.takeUnless { it == JSONObject.NULL }
    }

    private fun close() {
        isolate?.let { engine.release(it, failed) }
        isolate = null
    }

    companion object {
        suspend fun <T> use(c: Context, site: ReadingSource, base: String,
            key: String = "", page: Int = 1, step: ReadingStep? = null, bookId:String="", parse: (RuleScript?) -> T): T = withContext(Dispatchers.IO) {
            if (!site.needsScript || (step!=null && !step.scripted(site))) return@withContext parse(null)
            RuleAccess.requireScript(c,site)
            val session = RuleScript(c.applicationContext, site, base, key, page, coroutineContext[Job],bookId)
            try { parse(session) } finally { session.close() }
        }
    }
}
