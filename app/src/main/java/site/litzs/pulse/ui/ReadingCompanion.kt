package site.litzs.pulse.ui

import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.reader.cast.*

internal fun ReadingSession.offerCast() {
    auto = false
    page = null
    visible = false
    cast.open()
}

@Composable
internal fun ReadingCompanion(r: ReadingSession, links: Flow<ReadingAddress?>? = null) {
    val desk = r.cast
    val owner = LocalLifecycleOwner.current
    val c = r.context.applicationContext
    DisposableEffect(owner, r) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) desk.stop()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); desk.stop() }
    }
    if (!desk.showing && desk.server == null) return
    val network by remember(c,links) { links ?: readingLinks(c) }.collectAsState(null)
    val channel = remember(r) { Channel<Pair<PageLink,Boolean>>(1) }
    DisposableEffect(channel) { onDispose { channel.close() } }
    val link = desk.server
    val ip = network
    LaunchedEffect(desk.start,ip) {
        if (!desk.start) return@LaunchedEffect
        if (ip == null || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            desk.start = false
            desk.issue = "请先连接可信的 Wi-Fi 或有线局域网"
            return@LaunchedEffect
        }
        var made: PageLink? = null
        try {
            withContext(Dispatchers.IO) {
                val html = c.assets.open("reading-companion.html").bufferedReader().use { it.readText() }
                lateinit var page: PageLink
                page = PageLink(ip,html) { direction -> channel.trySend(page to direction).isSuccess }
                made = page
            }
            ensureActive()
            if (desk.showing && desk.start && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                desk.server = made
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { desk.issue = "无法开启网页，请检查局域网权限或重新连接 Wi-Fi" }
        finally {
            if (desk.server !== made) made?.close()
            desk.start = false
        }
    }
    if (link != null) {
        LaunchedEffect(link, ip) {
            if (ip != link.address) {
                desk.stop()
                r.message("网络已变更，网页投屏已结束")
                return@LaunchedEffect
            }
            while (desk.server === link) {
                when (link.state()) {
                    PageLink.State.CLOSED -> {
                        desk.stop()
                        r.message("网页已断开或连接已到期")
                        return@LaunchedEffect
                    }
                    PageLink.State.VIEWING -> if (!desk.active) {
                        desk.active = true
                        desk.showing = false
                        r.message("投屏已连接 · 在阅读工具里可以结束")
                    }
                    PageLink.State.WAITING -> Unit
                }
                delay(if (desk.active) 850 else 350)
            }
        }
        LaunchedEffect(link) {
            for ((origin, next) in channel) {
                if (origin === link && desk.server === link && desk.controls && r.canCastTurn() &&
                    link.state() == PageLink.State.VIEWING && Part.READER.enabled(c)) {
                    r.auto = false
                    r.turn(next)
                }
            }
        }
        if (desk.active) ShareCurrentPage(r, link)
    }
    if (desk.showing) CastDialog(r, link, ip != null)
}

private fun ReadingSession.canCastTurn() =
    !cast.showing && !busy && error.isEmpty() && !visible && page == null && draft == null &&
        !viewingPicture && selection == null && pendingSection < 0

@Composable
private fun ShareCurrentPage(r: ReadingSession, server: PageLink) {
    val desk = r.cast
    val book = r.book
    val fixed = book.fixed
    val point = r.position
    val facing = fixed && r.style.pair && !r.style.strip
    val native = !fixed && r.native
    val web = !fixed && !native
    val loading = r.busy || r.pendingSection >= 0
    val failed = r.error.isNotBlank()
    val nativePage = desk.nativePage
    val interactive = r.canCastTurn() && desk.controls
    val folio = desk.web
    val port = r.port
    LaunchedEffect(server,web,port,point,r.version,loading,failed) {
        desk.web = null
        desk.request++
        if (web && !loading && !failed) port.send("cast-page", "sequence" to desk.request)
    }
    LaunchedEffect(server,book,point,r.version,loading,failed,interactive,web,folio,nativePage,facing) {
        if (desk.server !== server) return@LaunchedEffect
        if (loading) {
            server.publish("""{"loading":true}""", false)
            return@LaunchedEffect
        }
        // Avoid serving old content during layout or showing the next section early.
        val pictures = mutableListOf<String>()
        var body = ""
        var note = ""
        try {
            when {
                failed -> note = "排版暂时中断，请在手机上处理"
                fixed -> {
                    val first = if (facing) point.section / 2 * 2 else point.section
                    val sources = book.pages.drop(first).take(if (facing) 2 else 1)
                    for (leaf in sources) {
                        val image = r.image(leaf.src, if (facing) 980 else 1350) ?: continue
                        withContext(Dispatchers.Default) {
                            val bytes = ByteArrayOutputStream()
                            if (image.compress(Bitmap.CompressFormat.JPEG, 86, bytes) && bytes.size() <= 1_350_000)
                                pictures.add(Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP))
                        }
                    }
                }
                native && nativePage != null && nativePage.text.index == point.section -> {
                    val text = nativePage.text.body
                    body = text.substring(nativePage.first.coerceIn(0,text.length),
                        nativePage.end.coerceIn(0,text.length)).trim()
                }
                web && folio != null && folio.section == point.section && folio.cfi == point.cfi -> {
                    body = folio.body
                    pictures.addAll(folio.pictures)
                }
                else -> {
                    server.publish("""{"loading":true}""", false)
                    return@LaunchedEffect
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { note = "暂时无法显示此页，请在手机上查看" }
        if (pictures.isEmpty() && body.isBlank() && note.isEmpty()) note = "本页没有可显示的正文"
        val session = "${point.section}-${point.cfi.hashCode()}-${point.counter.hashCode()}"
        val packet = withContext(Dispatchers.Default) {
            JSONObject().put("book",book.title.take(180)).put("chapter",point.title.take(240))
                .put("id",session).put("percent",point.percent).put("counter",point.counter.take(80))
                .put("text",body.take(48_000)).put("images",JSONArray(pictures))
                .put("note",note).put("controls",interactive && !failed).toString()
        }
        ensureActive()
        if (desk.server === server && packet.length <= 3_900_000) {
            withContext(Dispatchers.Default) { server.publish(packet, interactive && !failed) }
        }
    }
}

@Composable
private fun CastDialog(r:ReadingSession, server: PageLink?, online:Boolean) {
    val desk = r.cast
    var browse by remember { mutableStateOf(WebLibrary.status.value.running) }
    if (browse && server == null) {
        WebLibrarySheet { if (WebLibrary.status.value.running) desk.stop() else browse = false }
        return
    }
    val code = if (desk.active) null else server?.pairingCode()
    val leave = { if (desk.active) desk.showing = false else desk.stop() }
    LibrarySheet("网页投屏", leave, if (desk.active) "正在分享当前页" else "仅限同一局域网") {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(bottom=24.dp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
            if (server == null) {
                OutlinedButton({ browse = true }, Modifier.fillMaxWidth().heightIn(min=50.dp)) {
                    Glyph(Mark.LIBRARY, Tide, 20.dp)
                    Spacer(Modifier.width(9.dp))
                    Text("在浏览器里打开整座书架")
                }
                Column(Modifier.fillMaxWidth().background(SoftSea,RoundedCornerShape(23.dp)).padding(20.dp),
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Glyph(Mark.PC,Tide,32.dp)
                    Strong("在大屏上接着读",21,Tide)
                    Text("电脑打开手机提供的网址，输入一次性连接码。用左右方向键翻页，网页和手机可以分别调整排版。",color=Print)
                }
                Text("网页只显示这本书的当前页。局域网内使用明文 HTTP，请只在可信网络开启。退出阅读、锁屏或切换网络后自动断开。",color=Quiet,fontSize=15.sp)
                if (!online) Notice("请连接同一 Wi-Fi 或有线局域网，确认手机和浏览器可以直接通信。")
                if (desk.issue.isNotBlank()) Notice(desk.issue,true)
            } else if (code != null) {
                SelectionContainer {
                    Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                        Text("在电脑浏览器输入",color=Quiet)
                        WebAddress(server.url)
                        Text(code.chunked(4).joinToString(" "),Modifier.testTag("reading-code")
                            .padding(vertical=6.dp),fontSize=31.sp,letterSpacing=2.sp,color=Navy)
                    }
                }
                val bitmap by produceState<Bitmap?>(null,server,code) {
                    value = withContext(Dispatchers.Default) { BookCode.encode(server.url + "#" + code) }
                }
                bitmap?.let { Image(it.asImageBitmap(),"扫码连接投屏",Modifier.size(178.dp).align(Alignment.CenterHorizontally)) }
                Text("也可用另一台设备扫码。连接码 3 分钟内可用一次，请勿转发。",color=Quiet)
            } else {
                PanelBox(color=SoftSea) {
                    Glyph(Mark.PC,Tide,32.dp)
                    Spacer(Modifier.height(8.dp))
                    Strong(r.book.title,19,Tide,lines=2)
                    Text("网页已连接。回到正文后继续翻页。",color=Tide)
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically) {
                Strong("允许网页翻页",16,modifier=Modifier.weight(1f))
                Switch(checked=desk.controls,onCheckedChange={desk.controls=it})
            }
            if (server == null) {
                Button(onClick={ desk.issue=""; desk.start=true },enabled=online && !desk.start,
                    modifier=Modifier.fillMaxWidth().heightIn(min=50.dp)) {
                    Text(if (desk.start) "正在连接…" else "开启网页投屏")
                }
            } else {
                if (desk.active) Button({ desk.showing=false },Modifier.fillMaxWidth().heightIn(min=50.dp)) {
                    Text("回到正文")
                }
                OutlinedButton({ desk.stop() },Modifier.fillMaxWidth().heightIn(min=50.dp)) { Text("结束投屏",color=Copper) }
            }
        }
    }
}
