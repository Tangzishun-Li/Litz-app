package site.litzs.pulse.reader

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import java.io.*
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.R
import site.litzs.pulse.data.*

private const val ORIGIN = "https://paper.invalid"
private const val START = "$ORIGIN/reader/index.html"
private const val POLICY =
    "default-src 'none'; script-src 'self'; connect-src 'self' blob:; style-src 'self' blob: 'unsafe-inline'; font-src 'self' blob: data:; img-src 'self' blob: data:; media-src blob: data:; frame-src blob:; object-src 'none'; base-uri 'none'; form-action 'none'"

internal fun packet(type: String, vararg values: Pair<String, Any?>) =
    JSONObject().put("type", type).apply { values.forEach { put(it.first, it.second) } }

/**
 * A single document owns the transferred port. No JavaScript interface, filesystem or web access.
 */
internal class ReaderPort {
    private var port: WebMessagePort? = null
    private val deferred = ArrayDeque<String>()

    fun send(type: String, vararg values: Pair<String, Any?>) = post(packet(type, *values))

    fun post(json: JSONObject) {
        val msg = json.toString()
        if (port == null) {
            if (deferred.size > 30) deferred.removeFirst()
            deferred.addLast(msg)
        } else runCatching { port?.postMessage(WebMessage(msg)) }
    }

    fun attach(new: WebMessagePort, config: JSONObject) {
        port?.close()
        port = new
        post(config)
        while (deferred.isNotEmpty()) port?.postMessage(WebMessage(deferred.removeFirst()))
    }

    fun stop() {
        port?.close()
        port = null
        deferred.clear()
    }
}

private fun response(
    type: String,
    stream: InputStream,
    cache: Boolean = false,
): WebResourceResponse {
    val headers =
        mutableMapOf(
            "Cache-Control" to if (cache) "private, max-age=300" else "no-store",
            "Content-Security-Policy" to POLICY,
            "Referrer-Policy" to "no-referrer",
            "X-Content-Type-Options" to "nosniff",
            "Access-Control-Allow-Origin" to ORIGIN,
        )
    return WebResourceResponse(
        type,
        if (type.startsWith("text/") || type == "application/json") "UTF-8" else null,
        200,
        "OK",
        headers,
        stream,
    )
}

private fun failure() =
    WebResourceResponse(
        "text/plain",
        "UTF-8",
        404,
        "Not Found",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(byteArrayOf()),
    )

private fun body(obj: Any, type: String = "application/json") =
    response(type, ByteArrayInputStream(obj.toString().toByteArray()))

private class LocalPublication(private val c: Context, private val v: Volume) {
    private val archive by lazy {
        if (v.kind == "EPUB")
            ReaderStore.archive(ReaderStore.file(c, v.id)).use { zip ->
                require(zip.size() < 60000)
                zip.entries()
                    .asSequence()
                    .filter { !it.isDirectory }
                    .map { it.name to it.size }
                    .toList()
            }
        else emptyList()
    }
    private val index by lazy {
        val pages = JSONArray()
        val dir = ReaderStore.folder(c, v.id)
        v.pages.forEach { leaf ->
            val len =
                if (v.kind == "TXT" || v.online || v.kind in listOf("MD", "HTML"))
                    File(dir, leaf.src).length()
                else 0L
            pages.put(JSONArray().put(leaf.title).put(leaf.src).put(len.coerceAtLeast(1)))
        }
        val files = JSONArray()
        archive.forEach { files.put(JSONArray().put(it.first).put(it.second)) }
        JSONObject()
            .put("title", v.title)
            .put("author", v.author)
            .put("kind", v.kind)
            .put("pages", pages)
            .put("zip", files)
            .put("publication", if(v.kind=="EPUB") EpubLibrary.navigation(c,v) else null)
            .toString()
    }

    // Resources can stream binary font files directly. Restrict the ID to a bundled font.
    @android.annotation.SuppressLint("ResourceType")
    private fun font(@androidx.annotation.FontRes res: Int) =
        response("font/ttf", c.resources.openRawResource(res), true)

    fun get(r: WebResourceRequest): WebResourceResponse {
        val uri = r.url
        if (r.method != "GET" || uri.scheme != "https" || uri.authority != "paper.invalid")
            return failure()
        val path = uri.path.orEmpty()
        return when {
            path.matches(Regex("/reader/(?:foliate/(?:vendor/)?)?[a-z0-9-]+\\.(?:html|js|css)")) ->
                response(
                    when {
                        path.endsWith(".js") -> "text/javascript"
                        path.endsWith(".css") -> "text/css"
                        else -> "text/html"
                    },
                    c.assets.open(path.drop(1)),
                )
            path == "/type/regular" -> font(R.font.lxgw_wenkai_regular)
            path == "/type/medium" -> font(R.font.lxgw_wenkai_medium)
            path == "/type/custom" ->
                response("font/ttf", File(c.filesDir, "reader-font").inputStream())
            path == "/index" -> body(index)
            path == "/original" && v.kind in BookFiles.reflow ->
                response("application/octet-stream", ReaderStore.file(c, v.id).inputStream())
            path.startsWith("/part/") -> {
                val i = path.substringAfterLast('/').toInt()
                val html =
                    if (v.kind == "EPUB") {
                        val text =
                            ReaderStore.archive(ReaderStore.file(c, v.id)).use { z ->
                                with(ReaderStore) { z.data(v.pages[i].src) }
                            }
                        org.jsoup.Jsoup.clean(
                            text.toString(Charsets.UTF_8),
                            org.jsoup.safety.Safelist.basic(),
                        )
                    } else BookFiles.html(c, v, i,reading=true)
                body(html, "text/plain")
            }
            path.startsWith("/entry/") && v.kind == "EPUB" -> {
                val (name, size) = archive[path.substringAfterLast('/').toInt()]
                require(size in 0..(48L shl 20))
                val data =
                    ReaderStore.archive(ReaderStore.file(c, v.id)).use { z ->
                        with(ReaderStore) { z.data(name, 48 shl 20) }
                    }
                response("application/octet-stream", data.inputStream())
            }
            else -> failure()
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PaperView(
    v: Volume,
    config: JSONObject,
    port: ReaderPort,
    modifier: Modifier = Modifier,
    onEvent: (JSONObject) -> Unit,
) {
    val onMessage by rememberUpdatedState(onEvent)
    val options by rememberUpdatedState(config)
    val context = LocalContext.current
    val source = remember(v.id) { LocalPublication(context.applicationContext, v) }
    AndroidView(
        modifier = modifier,
        factory = { c ->
            WebView(c).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                    javaScriptEnabled = true
                    blockNetworkLoads = true
                    domStorageEnabled = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    mediaPlaybackRequiresUserGesture = true
                    textZoom = 100
                    setSupportZoom(false)
                }
                isHorizontalScrollBarEnabled = false
                isVerticalScrollBarEnabled = false
                overScrollMode = android.view.View.OVER_SCROLL_NEVER
                webViewClient =
                    object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
                            return request.isForMainFrame ||
                                !request.url.toString().startsWith("blob:$ORIGIN/")
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest,
                        ): WebResourceResponse =
                            runCatching { source.get(request) }.getOrElse { failure() }

                        override fun onPageFinished(view: WebView, url: String) {
                            if (url != START || view.url != START) return
                            val channel = view.createWebMessageChannel()
                            channel[0].setWebMessageCallback(
                                object : WebMessagePort.WebMessageCallback() {
                                    override fun onMessage(p: WebMessagePort, message: WebMessage) {
                                        val data = message.data ?: return
                                        if (data.length > 6_000_000) return
                                        val json =
                                            runCatching { JSONObject(data) }.getOrNull() ?: return
                                        onMessage(json)
                                    }
                                }
                            )
                            view.postWebMessage(
                                WebMessage("paper", arrayOf(channel[1])),
                                Uri.parse(ORIGIN),
                            )
                            port.attach(channel[0], options)
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            onMessage(packet("error", "message" to "排版引擎已暂停，请重新打开。"))
                            return true
                        }
                    }
                loadUrl(START)
            }
        },
        onRelease = { web ->
            port.stop()
            web.stopLoading()
            web.destroy()
        },
        update = {},
    )
}
