package site.litzs.pulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

internal fun sourceError(e: Exception) =
    when (e) {
        is java.net.SocketTimeoutException -> "连接超时，请稍后重试"
        is java.net.UnknownHostException -> "无法解析书源地址，请检查网络或网址"
        is javax.net.ssl.SSLException -> "无法建立受信任的加密连接"
        is org.json.JSONException -> "无法解析 JSON，请检查导入格式"
        is IllegalStateException,
        is IllegalArgumentException ->
            e.message?.take(130)?.takeUnless { it.contains("://") } ?: "书源规则无法解析"
        else -> "暂时无法读取，请检查网络、文件或书源规则"
    }

@Composable
internal fun SerialReader(r: ReadingSession) {
    val index = r.pendingSection
    if(r.changeAt in r.book.pages.indices)EditionPicker(r.book,r.changeAt,{r.changeAt=-1},r::applyEdition)
    var fail by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(index, retry) {
        if (index < 0) return@LaunchedEffect
        fail = ""
        try {
            val updated = Serials.page(r.context, r.book, index)
            r.book = updated
            r.chapters = updated.pages.mapIndexed { i, leaf -> Chapter(i, leaf.title) }
            r.count = updated.pages.size
            r.pendingSection = -1
            if (updated.fixed) {
                r.version++
                r.jumping = Pointer(index)
            } else if (r.error.isNotEmpty() || r.busy) {
                r.position = Pointer(index, title = updated.pages[index].title)
                r.reload()
            } else r.jump(Pointer(index))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail = sourceError(e)
            r.busy = false
        }
    }
    if (index >= 0 && fail.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { r.pendingSection = -1 },
            title = { Text("这一节尚未缓存") },
            text = { Column {
                Text(fail)
                TextButton({r.swap(index)}) {Text("只换这一章或整本换源")}
            } },
            confirmButton = { TextButton(onClick = { retry++ }) { Text("重试") } },
            dismissButton = {
                TextButton(
                    onClick = {
                        r.pendingSection = -1
                        r.page = ReaderSheet.CONTENTS
                    }
                ) {
                    Text("返回目录")
                }
            },
        )
    }
    if (index >= 0 && fail.isEmpty()) {
        Box(
            Modifier.fillMaxSize().systemBarsPadding().padding(bottom = 46.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Row(
                Modifier.background(Navy, RoundedCornerShape(18.dp)).padding(horizontal = 17.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Foam)
                Spacer(Modifier.width(10.dp))
                Small("正在缓存", Color.White)
                TextButton(onClick = { r.pendingSection = -1 }) { Text("停止", color = Foam) }
            }
        }
    }
}

@Composable
internal fun SerialActions(v: Volume) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val rev by ReaderStore.rev.collectAsState()
    var cachePanel by remember {mutableStateOf(false)}
    if(cachePanel)CacheCenter(listOf(v),listOf(v),{cachePanel=false},1)
    var swapping by remember {mutableStateOf(false)}
    if(swapping)EditionPicker(v,v.page,{swapping=false}){swapping=false}
    var label by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(v, rev) { label = runCatching { Serials.status(c, v) }.getOrDefault("书源信息不完整") }
    fun go(task: suspend () -> String) {
        if (running) return
        running = true
        message = "正在处理…"
        job =
            scope.launch {
                try {
                    message = task()
                } catch (e: CancellationException) {
                    message = "已停止，完成的章节已保留"
                    throw e
                } catch (e: Exception) {
                    message = sourceError(e)
                } finally {
                    running = false
                }
            }
    }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            if (uri != null)
                go {
                    Serials.export(c, v, uri)
                    "导出完成"
                }
        }
    PanelBox(color = SoftSea, pad = 15) {
        Strong("连载管理", 17, Tide)
        Small(label, Tide)
        if (running) TextButton(onClick = { job?.cancel() }) { Text("停止") }
        else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                TextButton({swapping=true}){Text("换源")}
                TextButton(onClick = { go { "新增 " + Serials.update(c, v.id) + " 章" } }) {
                    Text("查更新")
                }
                if(!v.secret)TextButton({cachePanel=true}){Text("缓存与清理")}
                else {
                    TextButton(onClick={ go { Serials.cache(c,v,10){message=it} } }){Text("缓存 10 章")}
                    TextButton(onClick={ go { Serials.cache(c,v,-1){message=it} } }){Text("缓存全本")}
                }
                TextButton(onClick = { export.launch(v.title + if (v.comic) ".cbz" else ".txt") }) {
                    Text("导出")
                }
            }
        }
        if (message.isNotBlank()) Small(message, Tide, lines = 4)
    }
}
