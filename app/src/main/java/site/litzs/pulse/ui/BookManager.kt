package site.litzs.pulse.ui

import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

@Composable
internal fun ScanList(data:List<Pair<String,Uri>>,metadata:Map<Uri,ScanInfo>,close:()->Unit,
                      add:(List<Pair<String,Uri>>,Boolean)->Unit) {
    val c=LocalContext.current
    var chosen by remember {mutableStateOf(data.map {it.second}.toSet())}
    var sort by remember {mutableIntStateOf(0)}
    var filter by remember {mutableStateOf("")}
    var byName by remember {mutableStateOf(false)}
    val rows by produceState(data,sort,filter) {
        value=withContext(Dispatchers.Default) {
            val options=data.filter { (name,uri)->
                name.contains(filter.trim(),true) || metadata[uri]?.folder?.contains(filter.trim(),true)==true
            }
            when(sort) {
                1->options.sortedByDescending {metadata[it.second]?.bytes?:0L}
                2->options.sortedByDescending {metadata[it.second]?.modified?:0L}
                else->options
            }
        }
    }
    LibrarySheet("选择图书",close,"扫描 "+data.size+" 本  ·  当前 "+rows.size+" 本") {
        Options(listOf("文件名","文件大小","最近修改"),sort){sort=it}
        OutlinedTextField(filter,{filter=it.take(100)},Modifier.fillMaxWidth(),singleLine=true,shape=Corners,
            placeholder={Text("查找文件名、格式或子目录")})
        BookSwitch("按文件名导入",byName,"用文件名作为书名，保留原件与作者信息。"){byName=it}
        val visible=remember(rows){rows.map {it.second}.toSet()}
        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({chosen=if(chosen.containsAll(visible))chosen-visible else chosen+visible}){
                Text(if(chosen.containsAll(visible))"取消当前" else "全选当前")
            }
            TextButton({chosen=emptySet()}){Text("全不选")}
            Button({add(data.filter {it.second in chosen},byName)},enabled=chosen.isNotEmpty()) {Text("导入 "+chosen.size+" 本")}
        }
        val results=rows
        LazyColumn(Modifier.weight(1f)) {
            items(results,key={it.second.toString()}) {(name,uri)->
                fun toggle(){chosen=if(uri in chosen)chosen-uri else chosen+uri}
                Row(Modifier.fillMaxWidth().clickable {toggle()}.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(uri in chosen,{toggle()})
                    Column(Modifier.weight(1f)){
                        Strong(name,15,lines=2)
                        metadata[uri]?.let {info->
                            val detail=buildList {
                                if(info.folder.isNotBlank())add(info.folder)
                                if(info.bytes>0)add(android.text.format.Formatter.formatShortFileSize(c,info.bytes))
                                if(info.modified>0)add(Instant.ofEpochMilli(info.modified).atZone(ZoneId.systemDefault()).toLocalDate().toString())
                            }
                            if(detail.isNotEmpty())Small(detail.joinToString(" · "),lines=2)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GroupChooser(
    groups: List<String>,
    current: String,
    close: () -> Unit,
    confirm: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("移入分组") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    text,
                    { text = it.take(40) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(15.dp),
                    label = { Text("新分组名，留空移出分组") },
                )
                groups.forEach { g -> TextButton(onClick = { text = g }) { Text(g) } }
            }
        },
        confirmButton = { TextButton(onClick = { confirm(text.trim()) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

@Composable
internal fun ManageBook(
    v: Volume,
    close: () -> Unit,
    onRead: () -> Unit,
    group: () -> Unit,
    report: () -> Unit,
    cover: () -> Unit,
    delete: () -> Unit,
    export: () -> Unit,
    search:(String)->Unit,
    diagnostic:(ReadingSource)->Unit,
    series:()->Unit,
    archive:()->Unit,
    edit: (String, String) -> Unit,
) {
    val c = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf(v.title) }
    var author by rememberSaveable { mutableStateOf(v.author) }
    var tags by remember(v.id) {mutableStateOf(v.tags)}
    var memo by remember(v.id) {mutableStateOf(v.memo)}
    var summary by remember(v.id) {mutableStateOf(v.summary)}
    var advanced by remember {mutableStateOf(false)}
    var comparison by remember {mutableStateOf(false)}
    var jacket by remember {mutableStateOf(false)}
    if(jacket)JacketPicker(v,cover){jacket=false}
    var division by remember { mutableStateOf(false) }
    var clean by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val bytes by
        produceState(0L, v.id) {
            value =
                withContext(Dispatchers.IO) {
                    ReaderStore.folder(c, v.id).walk().filter { it.isFile }.sumOf { it.length() }
                }
        }
    LibrarySheet("书籍详情", close) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(bottom = 25.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(15.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverBook(v, Modifier.size(94.dp, 132.dp).clickable(onClickLabel="设计书封"){jacket=true})
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Strong(v.title, 19, lines = 3)
                    Small(v.author.ifBlank { "未填写作者" })
                    Small(v.kind + "  ·  " + v.pages.size + if (v.fixed) " 页" else " 节")
                    Small(
                        if (bytes > 1048576) "%.1f MB".format(bytes / 1048576f)
                        else (bytes / 1024).toString() + " KB",
                        Tide,
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRead, modifier = Modifier.weight(1f)) { Text("阅读") }
                TextButton(onClick = {jacket=true}) { Text("换封面") }
                TextButton(onClick = { editing = !editing }) { Text("编辑资料") }
            }
            if (editing) {
                OutlinedTextField(
                    name,
                    { name = it.take(150) },
                    Modifier.fillMaxWidth(),
                    label = { Text("书名") },
                    singleLine = true,
                )
                OutlinedTextField(
                    author,
                    { author = it.take(120) },
                    Modifier.fillMaxWidth(),
                    label = { Text("作者") },
                    singleLine = true,
                )
                OutlinedTextField(tags,{tags=it.take(512)},Modifier.fillMaxWidth(),label={Text("标签")})
                OutlinedTextField(summary,{summary=it.take(8192)},Modifier.fillMaxWidth(),label={Text("简介")},maxLines=6)
                OutlinedTextField(memo,{memo=it.take(8192)},Modifier.fillMaxWidth(),label={Text("我的备注")},maxLines=6)
                Button(
                    onClick = {
                        val pref=ReaderStore.prefs(c)
                        pref.edit().putString(v.id+"tags",tags).putString(v.id+"memo",memo)
                            .putString(v.id+"summary",summary)
                            .putString(v.id+"searchName",pref.getString(v.id+"searchName",v.title))
                            .putString(v.id+"searchAuthor",pref.getString(v.id+"searchAuthor",v.author)).apply()
                        edit(name.trim(), author.trim())
                    },
                    enabled = name.isNotBlank(),
                ) {
                    Text("保存修改")
                }
            }
            if(!editing) {
                if(v.tags.isNotBlank())Small(v.tags,Tide)
                if(v.summary.isNotBlank())Small(v.summary,Print,lines=8)
                if(v.memo.isNotBlank())Small("备注  "+v.memo,Plum,lines=6)
            }
            if(v.online) {
                Small("读到第 "+(v.page+1)+" 节   ·   未读 "+v.unread+"   ·   新增 "+v.newChapters,Tide)
                Small("最新  "+v.pages.last().title)
                if(v.failed) Small("上次查更失败，原目录与缓存已保留",Copper)
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                if(v.author.isNotBlank())TextButton({search(v.author)}){Text("找同作者")}
                TextButton(series){Text(v.series.ifBlank {"加入系列"}.take(12))}
                if(v.customCover) TextButton({scope.launch { runCatching {BookFiles.restoreCover(c,v)} }}){Text("恢复原封面")}
            }
            HorizontalDivider(color = Line)
            BookDetailsTools(v,diagnostic) { hit ->
                name=hit.title.take(150)
                if(hit.author.isNotBlank())author=hit.author.take(120)
                if(hit.info.isNotBlank())summary=hit.info.take(8192)
                editing=true
            }
            BookSwitch("将书置顶",v.pinned,"系列和手动排序保留原有顺序"){ ShelfFolders.flags(c,listOf(v),"pinned",it) }
            BookSwitch("加入收藏", v.favorite) { Notebook.update(c, v, fav = it) }
            BookSwitch("标为读完", v.finished) { Notebook.update(c, v, done = it) }
            if (v.online) {
                SerialActions(v)
                BookSwitch("允许自动查更",v.watch,"仍遵守全局与分组开关"){ShelfFolders.flags(c,listOf(v),"noWatch",!it)}
            }
            if(ProgressReview.enabled(v))
                Shortcut(Mark.CLOUD,"本书进度","对照手机与服务器，选择保留的位置或上传本书",Tide,SoftSea){comparison=true}
            TextButton({advanced=!advanced}) {Text(if(advanced)"收起记录与同步设置" else "记录与同步设置")}
            if(advanced && !v.secret) {
                BookSwitch("累计阅读时长",v.recordTime){ShelfFolders.flags(c,listOf(v),"noRecord",!it)}
                BookSwitch("在工作台和足迹显示",!v.quiet){ShelfFolders.flags(c,listOf(v),"quiet",!it)}
                BookSwitch("参与书库同步",v.syncBook,"关闭后不再传送，不删除已有云端版本"){ShelfFolders.flags(c,listOf(v),"noSync",!it)}
            }
            if(v.secret) Small("私密书仅保留本机阅读进度，不同步，不新增时长记录。",Tide,lines=3)
            if (v.kind == "TXT")
                Shortcut(Mark.SORT, "编码与分章", "修正乱码、选择标题规则和预览新目录") { division = true }
            Shortcut(Mark.LIBRARY, "管理分组", v.groups.joinToString("、").ifBlank { "未分组" }, Iris, SoftSea, click = group)
            Shortcut(
                Mark.CHART,
                "阅读记录",
                Notebook.duration(v.seconds) + "  ·  " + Notebook.all(c, v).size + " 条标记",
                Plum,
                SoftPlum,
                click = report,
            )
            if (!v.online)
                Shortcut(
                    Mark.SEND,
                    "导出书籍",
                    if (v.kind == "TXT" && !ReaderStore.file(c, v.id).exists()) "旧版 TXT 将按章节还原"
                    else "保存原件、选章导出或发送到 WebDAV",
                    click = export,
                )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { clean = true }) { Text("重置进度") }
                TextButton(onClick = archive) {Text("临时下架")}
                TextButton(onClick = delete) { Text("删除副本", color = Copper) }
            }
        }
    }
    if(comparison && ProgressReview.enabled(v))BookProgressDesk(v){comparison=false}
    if (division) TextOptions(v) { division = false }
    if (clean)
        AlertDialog(
            onDismissRequest = { clean = false },
            title = { Text("回到书的开头？") },
            text = { Text("阅读时长、书签和笔记会保留。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        clean = false
                        val p = ReaderStore.prefs(c)
                        p.edit()
                            .remove(v.id + "opened")
                            .putInt(v.id + "percent", -1)
                            .remove(v.id + "offset")
                            .remove(v.id + "location")
                            .remove(v.id + "page")
                            .remove(v.id + "finished")
                            .apply()
                        scope.launch { ReaderStore.updated(c) }
                    }
                ) {
                    Text("重置")
                }
            },
            dismissButton = { TextButton(onClick = { clean = false }) { Text("取消") } },
        )
}

@Composable
internal fun ReadingHistory(all: List<Volume>, close: () -> Unit, read: (Volume) -> Unit) {
    val c = LocalContext.current
    val list = remember(all){all.filter { it.opened > 0 && !it.quiet && !it.secret && !it.archived }.sortedByDescending { it.opened }}
    var byName by rememberSaveable {mutableStateOf(false)}
    var tab by remember { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    val history by produceState(list,list,tab,search,byName) {
        value=withContext(Dispatchers.Default){
            val matching=list.filter {it.title.contains(search.trim(),true) || it.author.contains(search.trim(),true)}
            when {
                byName->ShelfLogic.order(matching,"全部",1,false,FolderStyle())
                tab==0->matching
                else->matching.sortedByDescending {it.seconds}
            }
        }
    }
    val notes by
        produceState<List<Pair<Volume, Jot>>>(emptyList(), all, tab) {
            if (tab == 1)
                value =
                    withContext(Dispatchers.IO) {
                        all.flatMap { v -> Notebook.all(c, v).map { v to it } }
                            .sortedByDescending { it.second.created }
                    }
        }
    val matching =
        remember(notes, search) {
            notes.filter { (v, n) ->
                listOf(v.title, v.author, n.text, n.note, n.point.title).any {
                    it.contains(search.trim(), true)
                }
            }
        }
    LibrarySheet("阅读足迹", close) {
        ChoiceRow(listOf("最近", "笔记散页", "阅读排行", "日历"), tab) { tab = it }
        if(tab==0 || tab==2)Row(
            Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(10.dp)
        ){
            OutlinedTextField(search,{search=it.take(120)},Modifier.weight(1f),
                placeholder={Text("按书名或作者查找")},singleLine=true,shape=RoundedCornerShape(17.dp))
            TextButton({byName=!byName}){Text(if(byName)"按书名" else if(tab==0)"按最近阅读" else "按累计时长")}
        }
        if (tab == 1)
            OutlinedTextField(
                search,
                { search = it.take(120) },
                Modifier.fillMaxWidth(),
                placeholder = { Text("搜所有摘录、笔记和书签") },
                singleLine = true,
                shape = RoundedCornerShape(17.dp),
            )
        LazyColumn(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 10.dp),
        ) {
            if (tab == 0 && search.isBlank()) item { WeekChart() }
            if (tab == 3) item { Column { ReadingCalendar(all, read) } }
            else if (tab != 1) {
                if (list.isEmpty()) item { Small("第一次阅读后，这里会记录你读过的书。") }
                if(list.isNotEmpty() && history.isEmpty())item {Small("没有匹配的阅读记录。")}
                items(history,key={it.id}) { v ->
                    val date =
                        Instant.ofEpochSecond(v.opened)
                            .atZone(ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("MM-dd  HH:mm"))
                    Shortcut(
                        Mark.READ,
                        v.title,
                        "$date  ·  " + Notebook.duration(v.seconds),
                        Tide,
                        SoftSea,
                        v.progress.toString() + "%",
                    ) {
                        read(v)
                    }
                }
            } else {
                if (notes.isEmpty()) item { Small("各本书的书签与笔记会按时间排列。") }
                if (notes.isNotEmpty() && matching.isEmpty()) item { Small("没有匹配的标记。") }
                items(matching) { (v, n) ->
                    PanelBox(
                        color = Paper,
                        click = {
                            ReaderStore.rememberAt(
                                c,
                                v,
                                n.point.section,
                                n.point.offset,
                                location = n.point.cfi,
                                percent = n.point.percent,
                            )
                            read(v)
                        },
                    ) {
                        Small(v.title + " · " + n.point.title, Tide)
                        Spacer(Modifier.height(6.dp))
                        if (n.text.isNotBlank()) Strong(n.text, 16, lines = 6)
                        if (n.note.isNotBlank()) Small(n.note, lines = 5)
                        if (n.text.isEmpty() && n.note.isEmpty())
                            Small("书签 · " + n.point.percent + "%")
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibrarySearch(
    books: List<Volume>,
    initial: String,
    close: () -> Unit,
    read: (Volume, Int, String) -> Unit,
) {
    val c = LocalContext.current
    var term by rememberSaveable { mutableStateOf(initial) }
    var query by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val hits = remember { mutableStateListOf<Triple<Volume, Int, String>>() }
    val valid =
        books.filter {
            !it.comic &&
                it.kind !in BookFiles.reflow &&
                (it.kind != "PDF" || android.os.Build.VERSION.SDK_INT >= 35)
        }
    LaunchedEffect(query) {
        if (query.isEmpty()) return@LaunchedEffect
        hits.clear()
        var skipped = 0
        outer@ for (v in valid) {
            status = "正在搜索《" + v.title + "》"
            for (i in v.pages.indices) {
                ensureActive()
                if (v.pages[i].picture && v.kind != "PDF") continue
                val text =
                    try {
                        ReaderStore.content(c, v, i)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        skipped++
                        continue
                    }
                val n = text.indexOf(query, ignoreCase = true)
                if (n >= 0) {
                    hits.add(
                        Triple(
                            v,
                            i,
                            text.substring(
                                (n - 28).coerceAtLeast(0),
                                minOf(text.length, n + query.length + 45),
                            ),
                        )
                    )
                    if (hits.size >= 300) break@outer
                }
            }
        }
        status =
            "命中 " +
                hits.size +
                " 节" +
                (if (hits.size >= 300) "，仅显示前 300 节" else "") +
                if (skipped > 0) "，跳过未缓存或不可读 " + skipped + " 节" else ""
    }
    LibrarySheet("跨书搜索", close, "查找本地文字、EPUB、已缓存连载和支持的 PDF") {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            OutlinedTextField(
                term,
                { term = it.take(100) },
                Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("输入原文片段") },
                keyboardActions = KeyboardActions(onSearch = { query = term.trim() }),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            )
            Button(onClick = { query = term.trim() }, enabled = term.isNotBlank()) { Text("查找") }
        }
        Small(
            status.ifBlank { "可检索 " + valid.size + " 本。Kindle 与 FB2 请打开书后搜索。" },
            modifier = Modifier.padding(vertical = 9.dp),
        )
        LazyColumn(Modifier.weight(1f)) {
            items(hits) { (v, i, txt) ->
                Column(
                    Modifier.fillMaxWidth()
                        .clickable { read(v, i, query) }
                        .padding(vertical = 12.dp)
                ) {
                    Small(v.title + " · " + v.pages[i].title, Tide)
                    Text(txt, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 16.sp)
                }
                HorizontalDivider(color = Line)
            }
        }
    }
}
