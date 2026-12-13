package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import site.litzs.pulse.data.*

@Composable
internal fun CloudLibrary(close: () -> Unit) {
    val c = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf("") }
    var outcome by remember { mutableStateOf("") }
    val sync = remember {
        val update: (String)->Unit = { msg -> stage = msg }
        LibrarySync(c,LibraryNet(notice=update),update)
    }
    var revisions by remember { mutableStateOf<LibraryState?>(null) }
    var all by remember { mutableStateOf(sync.options.all) }
    var rules by remember { mutableStateOf(sync.options.rules) }
    var auto by remember { mutableStateOf(sync.automatic) }
    var active by remember { mutableStateOf(sync.automatic) }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var restore by remember { mutableStateOf<Edition?>(null) }
    var running by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(true) }
    val opt = LibraryOptions(all,rules)
    val history = revisions
    val first = history?.head?.isEmpty()==true
    val mismatch = history!=null && sync.lastHead != history.head
    val verified = password.length in 10..256 && (!first || repeat == password)
    val useSaved = active && password.isEmpty() && !first
    val stamp = remember { DateTimeFormatter.ofPattern("MM 月 dd 日  HH:mm").withZone(ZoneId.systemDefault()) }
    fun time(s: Long) = stamp.format(Instant.ofEpochSecond(s))
    fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(c,bytes)
    fun perform(block: suspend () -> String) {
        if (running?.isActive==true) return
        busy = true
        outcome = ""
        stage = "读取服务器书库"
        running = scope.launch {
            try { outcome = block() }
            catch (e: CancellationException) { outcome = "同步已停止，可重新核对云端版本"; throw e }
            catch (e: Exception) { outcome = libraryError(e) }
            finally { stage = ""; busy = false }
        }
    }
    fun refresh() = perform {
        if (!SettingsRepository(c).current().servicesReady)
            throw LibraryIssue("请先到「设置 → 连接设置」绑定这台手机，再回来同步")
        revisions = sync.poll()
        sync.lastNotice
    }
    fun send(edition: Edition? = null) = perform {
        val pass = if (useSaved) sync.savedPassword() else password
        val report = if (edition==null) sync.upload(pass,opt) else sync.merge(pass,edition)
        revisions = report.state
        if (edition==null) {
            sync.auto(auto,pass,opt)
            active = auto
        }
        password = ""
        repeat = ""
        report.message
    }
    LaunchedEffect(sync) { refresh() }
    LibrarySheet("云端书库",close,"与已绑定的服务器同步") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=24.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            PanelBox(color=Navy,pad=16) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Badge(Mark.LIBRARY,Navy,Foam,40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Strong(when {
                            history==null -> "书库状态"
                            first -> "建立第一份存档"
                            else -> time(history.editions.first().at)
                        },18,Ink)
                        Small(when {
                            first -> "设置口令后即可同步"
                            history==null -> "需要已绑定的手机"
                            else -> history.editions.size.toString()+" 个版本  ·  "+size(history.editions.first().bytes)
                        },Cloud)
                    }
                    IconButton(onClick={refresh()},enabled=!busy) {
                        Glyph(Mark.REFRESH,Foam,21.dp,"检查书库状态")
                    }
                }
                if (history!=null && !first) {
                    Spacer(Modifier.height(10.dp))
                    Small(when {
                        history.mirrored -> "异地副本已同步  ·  "+time(history.copiedAt)
                        history.copiedAt>0 -> "等待新副本  ·  上次 "+time(history.copiedAt)
                        else -> "尚未收到异地副本回执"
                    },Foam,lines=2)
                }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Small(stage,modifier=Modifier.weight(1f))
                    TextButton({running?.cancel()}) { Text("取消") }
                }
            } else if (outcome.isNotBlank()) Notice(outcome)
            if (history != null) {
                if (mismatch) Notice("云端版本与本机不同。请先合并最新版本，再上传本机资料。")
                Strong("同步范围",17)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilterChip(!all,{all=false},{Text("只同步收藏")},enabled=!busy)
                    FilterChip(all,{all=true},{Text("全部藏书")},enabled=!busy)
                }
                Small("包含本地原书、文件夹、书签、批注、阅读位置和连载目录。连载正文按需重新加载。",lines=3)
                BookSwitch("书源与规则订阅",rules,"含订阅链接和规则内的私密字段，加密保存。脚本授权留在本机。") {
                    if (!busy) rules=it
                }
                HorizontalDivider(color=Line)
                Strong("书库口令",17)
                if (!useSaved) {
                    Small("手机在上传前加密。换机合并需要相同口令，请自行保管，服务器无法找回。",lines=3)
                    PasswordField(password,"至少 10 个字符",!busy) { password=it.take(256) }
                    if (first) PasswordField(repeat,"再次输入书库口令",!busy) { repeat=it.take(256) }
                    if (first && repeat.isNotEmpty() && password!=repeat) Small("两次口令不同",Copper)
                } else Small("已使用本机安全存储的口令")
                BookSwitch("自动同步",auto,"首次上传后生效。约每小时在非计费网络、电量充足时检查一次，口令由本机加密保管。") {
                    if (!busy) {
                        auto = it
                        if (!it && active) perform {
                            sync.auto(false)
                            active = false
                            "已关闭自动同步并清除本机保存的口令"
                        }
                    }
                }
                Button(onClick={send()},modifier=Modifier.fillMaxWidth(),
                    enabled=(verified || useSaved) && !mismatch && !busy) {
                    Text(if (first) "建立书库并同步" else "立即同步")
                }
                if (!first) {
                    Strong("合并到这台手机",17)
                    Small("最多保留五个版本。只新增缺失的书和订阅，已有书取较新进度。合并旧版不会回滚服务器。",lines=4)
                    history.editions.forEachIndexed { index,edition ->
                        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Strong(time(edition.at)+(if (index==0) "  ·  最新" else ""),15)
                                Small(edition.files.toString()+" 份原件  ·  "+size(edition.bytes))
                            }
                            FilledTonalButton({ restore=edition },enabled=(verified || useSaved) && !busy) {
                                Text("合并")
                            }
                        }
                    }
                }
            } else if (active) {
                OutlinedButton(onClick={perform {
                    sync.auto(false)
                    active=false;auto=false
                    "已关闭自动同步并清除本机口令"
                }},enabled=!busy) { Text("停止自动同步") }
            }
        }
    }
    restore?.let { edition ->
        AlertDialog(onDismissRequest={restore=null},title={Text("合并到本机？")},
            text={Text(time(edition.at)+" 的版本共 "+size(edition.bytes)+"，可能包含书源和订阅。保留本机较新进度与已有资料。")},
            confirmButton={Button({ restore=null;send(edition) }) { Text("确认合并") }},
            dismissButton={TextButton({ restore=null }) { Text("取消") }})
    }
}
