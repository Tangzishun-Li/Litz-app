package site.litzs.pulse.ui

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

@Composable
internal fun TextOptions(v: Volume, applied:(Volume)->Unit={}, close: () -> Unit) {
    val c = LocalContext.current
    val current = remember(v.id) { TextIndex.setting(c, v) }
    var charset by remember { mutableStateOf(current.charset) }
    var expression by remember { mutableStateOf(current.expression) }
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(emptyList<Leaf>()) }
    val splits=listOf(4000,8000,12000,24000,48000)
    var size by remember {mutableStateOf(current.limit)}
    var volume by remember {mutableStateOf(current.volumeExpression)}
    var manage by remember {mutableStateOf(false)}
    var previewed by remember {mutableStateOf<Division?>(null)}
    val rule = Division(charset,expression,size,volume)
    LaunchedEffect(rule) {
        preview = emptyList()
        status = ""
    }
    if(manage){
        TxtRuleDesk(v,rule,{manage=false}){item->
            expression=item.chapterRule
            volume=item.volumeRule
            manage=false
        }
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("编码与分章") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Small("文字编码")
                ChoiceRow(TextIndex.encodings, TextIndex.encodings.indexOf(charset)) {
                    if (!busy) charset = TextIndex.encodings[it]
                }
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Small("标题识别",modifier=Modifier.weight(1f))
                    TextButton({manage=true},enabled=!busy){Text("分章规则库")}
                }
                ChoiceRow(
                    TextIndex.presets.map { it.first },
                    TextIndex.presets.indexOfFirst { it.second == expression },
                ) {
                    if (!busy) {expression=TextIndex.presets[it].second;volume=""}
                }
                OutlinedTextField(
                    expression,
                    { expression = it.take(800) },
                    label = { Text("自定义正则 · 留空自动识别") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(17.dp),
                    enabled = !busy,
                )
                OutlinedTextField(volume,{volume=it.take(800)},label={Text("卷名正则 · 可选")},
                    modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(17.dp),maxLines=3,enabled=!busy)
                Small("拆分过长章节 · 每节约 "+size+" 字")
                ChoiceRow(splits.map {(it/1000).toString()+" 千"},splits.indexOf(size)) { if(!busy)size=splits[it] }
                Small("先检查章节预览。保存后书签和摘记仍在，位置按新目录匹配，可能需要微调。", lines = 4)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (status.isNotBlank()) Small(status, Tide, lines = 4)
                preview.take(18).forEachIndexed { i, row ->
                    Small((i + 1).toString() + "   " + row.title, Print, lines = 1)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            if (preview.isEmpty() || rule!=previewed) {
                                preview = TextIndex.preview(c, v, rule)
                                previewed=rule
                                status =
                                    "共 " +
                                        preview.size +
                                        " 节" +
                                        if (preview.size > 18) " · 预览前 18 节" else ""
                            } else {
                                applied(TextIndex.apply(c, v, rule))
                                close()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            status = sourceError(e)
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(if (preview.isEmpty() || previewed!=rule) "预览目录" else "应用分章")
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("取消") } },
    )
}
