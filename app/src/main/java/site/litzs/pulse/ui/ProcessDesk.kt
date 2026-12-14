package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.platform.LocalConfiguration
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun ProcessCard(open: () -> Unit) {
    PanelBox(color=SoftSea, pad=15, click=open) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Badge(Mark.CHART,Tide,Panel,40.dp)
            Column(Modifier.weight(1f)) {
                Strong("进程占用",17)
                Small("点开采样  ·  内存与 CPU 排行",Tide)
            }
            TextButton(open) { Text("查看占用") }
        }
    }
}

@Composable
internal fun ProcessDesk(name: String, query: suspend () -> HostCosts, close: () -> Unit) {
    val scope=rememberCoroutineScope()
    var cpu by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf<HostCosts?>(null) }
    var issue by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    val c=LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun reload() {
        if (task?.isActive==true) return
        issue=""; busy=true
        task=scope.launch {
            try { state=query() }
            catch (e:CancellationException) { throw e }
            catch (e:Exception) { issue=connectionMessage(e) }
            finally { busy=false }
        }
    }
    LaunchedEffect(Unit) { reload() }
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { task?.cancel() }
    }
    LibrarySheet("进程占用",close,name) {
        val snapshot=state
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=26.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Strong(if (busy) "正在取一次快照" else if (snapshot!=null) "采样于 "+minuteTime(snapshot.at) else "按需采样",17)
                    Small(when {
                        busy -> "异地主机需等下一次上报，可随时返回"
                        snapshot==null -> "没有自动轮询"
                        else -> (if(snapshot.cached)"复用近期快照  ·  " else "")+snapshot.total+" 组程序  ·  "+snapshot.ms+" ms"
                    },Tide)
                }
                FilledTonalButton({reload()},enabled=!busy) { Text("再取一次") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (issue.isNotBlank()) Notice(issue,true)
            if (snapshot!=null) {
                val rows=remember(snapshot,cpu) { snapshot.ordered(cpu) }
                Options(listOf("内存","CPU"),if(cpu)1 else 0) { cpu=it==1 }
                if (rows.isEmpty()) Notice("当前采集器没有可读取的进程")
                for ((i,row) in rows.withIndex()) {
                    val bytes=android.text.format.Formatter.formatShortFileSize(c,row.bytes)
                    val rate=String.format(locale,"%.1f%%",row.cpu)
                    val weight=if (cpu) row.cpu/100 else row.bytes.toDouble()/maxOf(1L,rows.first().bytes)
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Small((i+1).toString().padStart(2,'0'),Quiet,Modifier.width(29.dp))
                            Column(Modifier.weight(1f)) {
                                Strong(row.name,15,lines=2)
                                Small(row.count.toString()+" 个进程  ·  "+(if(cpu) bytes else "CPU "+rate))
                            }
                            Strong(if(cpu) rate else bytes,16,if(cpu) Plum else Tide)
                        }
                        Box(Modifier.padding(start=29.dp,top=5.dp).height(5.dp).fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp)).background(Line)) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(weight.toFloat().coerceIn(0f,1f))
                                .background(if(cpu) Plum else Tide))
                        }
                    }
                }
                Small("仅显示占用靠前的同名程序组。CPU 按整机核数折算，内存为常驻集，共享内存可能重复计算。"+
                    (if(snapshot.skipped>0) "跳过 "+snapshot.skipped+" 个受限或已退出的进程。" else "")+
                    "采集器在容器内运行时只看到容器内进程。",lines=7)
            }
            Small("相同设备 45 秒内复用结果。只读查看，不提供结束进程或执行命令。",lines=3)
        }
    }
}
