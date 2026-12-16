// SPDX-License-Identifier: GPL-3.0-only
// RuleSubScreen.kt, HapeLee/legado-with-MD3 @ c42f954830ab2c36ca411dc75d88ccf590ab8ce1.
// 2026-12-14: Litz sheet, local previews and optional guarded updates. Keep the upstream intents.
// 2026-12-16: Add local group filters and explicit search scopes for imports and linked subscriptions.
package site.litzs.pulse.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.RuleSubType
import io.legado.app.data.repository.RuleSubscriptionRepository
import io.legado.app.ui.rss.subscription.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.*
import site.litzs.pulse.data.Part
import site.litzs.pulse.reader.*

private enum class RulePage(val title: String) {
    LIST("书源订阅"), PREVIEW("选择导入内容"), EXTRAS("已导入的规则"), ARTICLES("内容预览")
}

@Composable
internal fun RuleSubscriptions(
    seed: String? = null,
    addImmediately: Boolean = false,
    openBook: (site.litzs.pulse.data.Volume) -> Unit,
    close: () -> Unit,
) {
    val c=LocalContext.current
    val store=remember(c) { RuleStore(c) }
    val model=androidx.lifecycle.viewmodel.compose.viewModel<RuleSubViewModel> {
        RuleSubViewModel(RuleSubscriptionRepository(store))
    }
    val state by model.uiState.collectAsState()
    val failure by model.readFailure.collectAsState()
    val revision by RuleStore.revision.collectAsState()
    val sourcesRevision by Sources.revision.collectAsState()
    val scope=rememberCoroutineScope()
    var page by remember { mutableStateOf(RulePage.LIST) }
    var plan by remember { mutableStateOf<RulePlan?>(null) }
    var history by remember { mutableStateOf<Map<Long,RuleLog>>(emptyMap()) }
    var articles by remember { mutableStateOf<List<ShelfHit>>(emptyList()) }
    var extras by remember { mutableStateOf<List<RuleItem>>(emptyList()) }
    var busy by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var note by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var failureNo by remember { mutableIntStateOf(0) }
    var delete by remember { mutableStateOf<RuleSubIntent?>(null) }
    var saveAndOpen by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf<SearchScope?>(null) }
    var undo by remember { mutableStateOf<RuleSub?>(null) }
    var last by remember { mutableStateOf<RuleSub?>(null) }
    var imported by remember {mutableStateOf(emptySet<String>())}
    val listScroll=rememberLazyListState()
    fun dispatch(intent: RuleSubIntent) = model.onIntent(intent)
    fun task(label: String, block: suspend () -> Unit) {
        if (job?.isActive==true) return
        note=""
        last=null
        busy=label
        job=scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { note=sourceError(e) }
            finally { busy="" }
        }
    }
    fun open(sub: RuleSub) = task("正在读取 " + sub.name) {
        val result = withContext(Dispatchers.IO) {
            try {
                val doc=RuleLinks.read(c,sub.url,sub.type)
                RuleImport.preview(c,sub,doc)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                runCatching { RuleImport.failure(c,sub) }
                throw e
            }
        }
        if (Part.READER.enabled(c)) {
            plan=result
            page=RulePage.PREVIEW
        }
    }
    fun back() {
        when {
            job?.isActive==true -> job?.cancel()
            page==RulePage.ARTICLES -> { articles=emptyList(); page=RulePage.EXTRAS }
            page!=RulePage.LIST -> { plan=null; note=""; page=RulePage.LIST }
            state.selectedIds.isNotEmpty() -> dispatch(RuleSubIntent.ClearSelection)
            state.isSearch -> dispatch(RuleSubIntent.ToggleSearch(false))
            else -> close()
        }
    }
    // Filtering subscription titles must not repeatedly decrypt the store or inspect all sources.
    LaunchedEffect(revision,sourcesRevision,batch==null) {
        if(batch!=null)return@LaunchedEffect
        runCatching {
            withContext(Dispatchers.IO) {
                val root=store.snapshot()
                val local=RuleImport.local(root,"rss")+RuleImport.local(root,"replace")
                local.forEach { it.problem }
                RuleImport.history(c,snapshot=root) to local
            }
        }.onSuccess { (log,items) -> history=log; extras=items }
            .onFailure {if(it is CancellationException)throw it else {history=emptyMap();extras=emptyList()}}
    }
    LaunchedEffect(seed,addImmediately) {
        if (addImmediately && seed == null) dispatch(RuleSubIntent.Add)
        if (seed!=null) {
            val link=runCatching { RuleLinks.parse(seed) }.getOrNull()
            if (link!=null) {
                val old=withContext(Dispatchers.IO) { runCatching { store.findByUrl(link.url) }.getOrNull() }
                dispatch(RuleSubIntent.Edit(old ?: RuleSub(name=link.host,url=link.url,
                    type=link.hintedType ?: RuleSubType.BOOK_SOURCE, customOrder=Int.MAX_VALUE)))
            }
        }
    }
    LaunchedEffect(model) {
        model.effects.collect { event ->
            when (event) {
                is RuleSubEffect.OpenRule -> open(event.rule)
                is RuleSubEffect.ShowMessage -> if (state.editingRule!=null) {
                    problem=event.message
                    failureNo++
                } else note=event.message
                is RuleSubEffect.Saved -> {
                    dispatch(RuleSubIntent.ToggleSearch(false))
                    if (saveAndOpen) open(event.rule)
                    else note="订阅已保存，点按名称即可查看更新"
                    saveAndOpen=false
                }
            }
        }
    }
    DisposableEffect(model) {
        onDispose {
            dispatch(RuleSubIntent.ClearSelection)
            dispatch(RuleSubIntent.ToggleSearch(false))
            dispatch(RuleSubIntent.DismissEditor)
        }
    }
    val preview = plan
    val title=when {
        page==RulePage.PREVIEW && preview!=null -> "导入" + ruleTypes[preview.document.type]
        page==RulePage.LIST && state.selectedIds.isNotEmpty() -> "已选 " + state.selectedIds.size + " 项"
        else -> page.title
    }
    batch?.let { range ->
        OnlineLibrary(false,{batch=null},openBook,initial=range)
        return
    }
    undo?.let { sub ->
        AlertDialog(onDismissRequest={undo=null},title={Text("撤销最近一批导入？")},
            text={Text("将恢复「"+sub.name+"」导入前的书源。书籍、缓存和笔记会保留。不会恢复脚本授权。若之后还有改动，本次撤销会停止。")},
            confirmButton={TextButton({undo=null;task("正在撤销") {
                val size=withContext(Dispatchers.IO) { RuleImport.rollback(c,sub) }
                last=null
                note="已撤销 "+size+" 条书源变动"
            }}){Text("撤销")}},dismissButton={TextButton({undo=null}){Text("取消")}})
    }
    LibrarySheet(title,::back,when(page){
        RulePage.LIST -> "阅读  /  规则订阅"
        RulePage.PREVIEW -> plan?.owner?.name.orEmpty()
        RulePage.EXTRAS -> "仅保存在书房，不改动服务器的 RSS"
        RulePage.ARTICLES -> "点按标题在浏览器打开"
    }) {
        if (failure) Notice("暂时无法解密订阅。原文件已保留，请在解锁手机后重试。",true)
        if (busy.isNotBlank()) Row(verticalAlignment=Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
            Small(busy,modifier=Modifier.weight(1f).padding(horizontal=12.dp))
            TextButton({job?.cancel()}) { Text("停止") }
        }
        if (note.isNotBlank()) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
            .background(SoftSea).padding(start=12.dp,end=4.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Small(note,Print,Modifier.weight(1f),lines=4)
                IconButton({note="";last=null}) { Glyph(Mark.CLOSE,Quiet,17.dp,"关闭提示") }
            }
            last?.let { sub ->
                val linked=history[sub.id]?.linked ?: 0
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(linked>imported.size)TextButton({batch=SearchScope(sites=imported)}) {
                        Text("只搜本次 "+imported.size+" 个")
                    }
                    TextButton({batch=SearchScope.from(sub)}) { Text("搜这批书源") }
                    if(linked>imported.size)Small("含历次导入共 "+linked+" 个",Tide,Modifier.align(Alignment.CenterVertically))
                }
            }
        }
        when (page) {
            RulePage.LIST -> SubscriptionList(state,history,extras.size,busy.isEmpty() && !failure,
                scroll=listScroll,onSearch={batch=it},onUndo={undo=it},
                onExtras={ page=RulePage.EXTRAS }, onIntent={
                    when (it) {
                        RuleSubIntent.DeleteSelected,is RuleSubIntent.Delete -> delete=it
                        else -> { problem=""; dispatch(it) }
                    }
                })
            RulePage.PREVIEW -> if (preview!=null) RulePreview(preview,busy.isEmpty(),::back) { selected,opts ->
                val pending=preview
                task("正在保存") {
                    val count=withContext(Dispatchers.IO) { RuleImport.apply(c,pending,selected,opts) }
                    page=RulePage.LIST
                    plan=null
                    last=pending.owner?.takeIf { pending.document.type==RuleSubType.BOOK_SOURCE }
                    imported=if(last==null)emptySet() else pending.importedIds(selected)
                    listScroll.requestScrollToItem(0)
                    note="已导入 " + count + " 条" + ruleTypes[pending.document.type] +
                        if (pending.document.type==RuleSubType.BOOK_SOURCE) "，搜索范围仅限这次订阅" else ""
                }
            }
            RulePage.EXTRAS -> LocalRuleList(extras,::back,{ item,remove ->
                task("正在保存") { withContext(Dispatchers.IO) { RuleImport.manage(c,item,remove) } }
            }) { item ->
                task("读取订阅源") {
                    articles=withContext(Dispatchers.IO) { ReadingFeeds.fetch(c,item) }
                    if (articles.isNotEmpty()) page=RulePage.ARTICLES else note="没有找到可预览的文章"
                }
            }
            RulePage.ARTICLES -> {
                TextButton({ back() }) { Text("返回规则") }
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                    items(articles) { article ->
                        PanelBox(color=Paper,pad=14,click={
                            runCatching { c.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(article.url))) }
                                .onFailure { note="没有可用的浏览器" }
                        }) {
                            Strong(article.title,16,lines=2)
                            if (article.author.isNotBlank()) Small(article.author,Tide)
                            if (article.info.isNotBlank()) Small(article.info,lines=3)
                        }
                    }
                }
            }
        }
    }
    state.editingRule?.let { edited ->
        key(edited.id) {
            RuleEditor(edited,problem,failureNo,{ dispatch(RuleSubIntent.DismissEditor); problem="" }) { rule,preview ->
                saveAndOpen=preview
                dispatch(RuleSubIntent.Save(rule))
            }
        }
    }
    delete?.let { event ->
        AlertDialog(onDismissRequest={delete=null},title={Text("移除订阅？")},
            text={Text("只移除订阅地址并停止后续更新。已导入的书源、书籍、阅读进度与笔记全部保留。")},
            confirmButton={TextButton({dispatch(event);delete=null}){Text("移除",color=Copper)}},
            dismissButton={TextButton({delete=null}){Text("取消")}})
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColumnScope.SubscriptionList(
    state: RuleSubUiState, history: Map<Long,RuleLog>, extras: Int, active: Boolean,
    scroll: LazyListState, onSearch: (SearchScope)->Unit, onUndo: (RuleSub)->Unit,
    onExtras: () -> Unit, onIntent: (RuleSubIntent) -> Unit,
) {
    val multi=state.selectedIds.isNotEmpty()
    val formatter=remember { SimpleDateFormat("MM-dd HH:mm",Locale.getDefault()) }
    if (state.isSearch) {
        // Keep the IME's latest input local while the repository filters on its IO dispatcher.
        var typed by remember {mutableStateOf(state.searchKey)}
        val focus=remember {FocusRequester()}
        OutlinedTextField(typed,{typed=it;onIntent(RuleSubIntent.Search(it))},
            Modifier.fillMaxWidth().testTag("subscription-filter").focusRequester(focus),
            singleLine=true,shape=RoundedCornerShape(16.dp),placeholder={Text("搜索订阅名或网址")})
        LaunchedEffect(focus){focus.requestFocus()}
    }
    if (multi) {
        val range=remember(state.selectedIds,history){ SearchScope.linked(state.selectedIds,history) }
        val omitted=state.selectedIds.size-range.batches.size
        Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
            Button({onSearch(range)},enabled=active && !range.empty) {Text("合并搜书")}
            TextButton({onIntent(RuleSubIntent.SelectAll)}) { Text("全选") }
            TextButton({onIntent(RuleSubIntent.InvertSelection)}) { Text("反选") }
            TextButton({onIntent(RuleSubIntent.DeleteSelected)},enabled=active) { Text("移除",color=Copper) }
            TextButton({onIntent(RuleSubIntent.ClearSelection)}) { Text("取消") }
        }
        Small(when {
            range.empty -> "选中的订阅还没有关联书源，请先预览并导入。"
            omitted>0 -> "将合并 "+range.batches.size+" 份订阅，跳过 "+omitted+" 份未关联书源的订阅。"
            else -> "只搜已导入的关联书源，重合来源只查一次。"
        },Tide,lines=2)
    } else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Button({onIntent(RuleSubIntent.Add)},enabled=active) { Text("添加订阅") }
        Spacer(Modifier.weight(1f))
        IconButton({onIntent(RuleSubIntent.ToggleSearch(!state.isSearch))}) {
            Glyph(if (state.isSearch) Mark.CLOSE else Mark.SEARCH,desc=if(state.isSearch)"清除搜索" else "搜索订阅")
        }
        var order by remember { mutableStateOf(false) }
        Box {
            IconButton({order=true},enabled=active) { Glyph(Mark.MORE,desc="订阅操作") }
            DropdownMenu(order,{order=false}) {
                DropdownMenuItem(text={Text("全选")},onClick={order=false;onIntent(RuleSubIntent.SelectAll)})
                DropdownMenuItem(text={Text("重新编号")},onClick={order=false;onIntent(RuleSubIntent.ResetOrder)})
                DropdownMenuItem(text={Text("管理替换规则与订阅源")},onClick={order=false;onExtras()})
            }
        }
    }
    Spacer(Modifier.height(9.dp))
    LazyColumn(Modifier.weight(1f),state=scroll,contentPadding=PaddingValues(bottom=24.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (state.items.isEmpty()) item {
            if (state.isSearch) Notice("没有匹配的订阅")
            else PanelBox(color=SoftSea,pad=18) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Strong("把常用书源留在这里",18,lines=2)
                        Small("贴入「阅读」的订阅链接。每次点开就能对照新版，决定哪些书源要导入。",Print,lines=5)
                    }
                    Canvas(Modifier.size(88.dp,94.dp)) {
                        val width=size.width/7f
                        val y=size.height*.86f
                        listOf(Tide,Lime,Copper).forEachIndexed { i,tint ->
                            val h=size.height*listOf(.64f,.78f,.59f)[i]
                            val x=width*(1.05f+1.26f*i)
                            rotate(if (i==2) 17f else 0f,Offset(x,y)) {
                                drawRoundRect(tint,Offset(x,y-h),Size(width,h),CornerRadius(width*.18f))
                                for (p in listOf(.15f,.8f)) drawRect(Panel,Offset(x+.16f*width,y-h+p*h),Size(width*.68f,2.dp.toPx()))
                            }
                        }
                        drawRoundRect(Print,Offset(width*.38f,y),Size(width*6.3f,4.dp.toPx()),CornerRadius(3f))
                    }
                }
            }
        }
        itemsIndexed(state.items,key={_,it->it.id}) { index,row ->
            val selected=row.id in state.selectedIds
            val log=history[row.id]
            var menu by remember { mutableStateOf(false) }
            val select={ onIntent(RuleSubIntent.ToggleSelection(row)) }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(if (selected) SoftSea else Paper)
                .testTag("rule-sub-"+row.id).combinedClickable(enabled=active,onClick={
                    if (multi) select() else onIntent(RuleSubIntent.Open(row))
                },onLongClick=select).padding(start=14.dp,end=6.dp,top=12.dp,bottom=12.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
                if (multi) Checkbox(selected,{select()})
                else Box(Modifier.width(5.dp).height(48.dp).background(listOf(Tide,Plum,Copper,Lime)[row.type],RoundedCornerShape(6.dp)))
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                    Strong(row.name,17)
                    Small(ruleTypes[row.type]+"  ·  "+Uri.parse(row.url).host.orEmpty()+"  ·  "+if(row.autoUpdate)"每天" else "手动",lines=2)
                    if (log?.failed==true) Small("上次读取失败，点按重试",Copper)
                    else if (log!=null && log.at>0) Small(formatter.format(Date(log.at))+"  ·  已处理 "+log.changed+
                        if(log.needsReview>0)"  ·  待确认 "+log.needsReview else "",Tide)
                    else if(row.type==RuleSubType.BOOK_SOURCE && log?.linked==0) Small("点按预览，选好书源后可搜书",Tide,lines=2)
                    else if(log?.linked==0) Small("点按检查更新",Tide)
                    if(log!=null && log.linked>0) Small("可搜 "+log.searchable+" / "+log.linked+
                        if(log.searchable<log.linked)"  ·  "+(log.linked-log.searchable)+" 项待处理" else "",Tide,lines=2)
                }
                if (!multi && log!=null && log.linked>0) {
                    Column(Modifier.clip(RoundedCornerShape(16.dp)).background(SoftSea)
                        .clickable(enabled=active){onSearch(SearchScope.from(row))}
                        .sizeIn(minWidth=50.dp,minHeight=54.dp).padding(horizontal=5.dp,vertical=6.dp),
                        verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                        Glyph(Mark.SEARCH,Tide,18.dp,"搜索订阅 "+row.name)
                        Small("搜书",Tide)
                    }
                }
                if (!multi) Box {
                    IconButton({menu=true},enabled=active){Glyph(Mark.MORE,desc="管理 "+row.name)}
                    DropdownMenu(menu,{menu=false}) {
                        fun send(intent: RuleSubIntent) { menu=false;onIntent(intent) }
                        if(log!=null && log.linked>0) DropdownMenuItem(text={Text("搜这批书源")},onClick={menu=false;onSearch(SearchScope.from(row))})
                    if(log?.undo==true) DropdownMenuItem(text={Text("撤销最近一批")},onClick={menu=false;onUndo(row)})
                    DropdownMenuItem(text={Text("更新预览")},onClick={send(RuleSubIntent.Open(row))})
                        DropdownMenuItem(text={Text("编辑")},onClick={send(RuleSubIntent.Edit(row))})
                        if (!state.isSearch && index>0) DropdownMenuItem(text={Text("上移")},onClick={send(RuleSubIntent.Move(row,-1))})
                        if (!state.isSearch && index<state.items.lastIndex) DropdownMenuItem(text={Text("下移")},onClick={send(RuleSubIntent.Move(row,1))})
                        DropdownMenuItem(text={Text("移除订阅",color=Copper)},onClick={send(RuleSubIntent.Delete(row))})
                    }
                }
            }
        }
        if (extras>0) item { Shortcut(Mark.LIBRARY,"已导入的规则","管理替换规则与订阅源  ·  $extras 条",click=onExtras) }
        item { Small("订阅地址在这台设备上加密保存。删除订阅会保留已导入的书源。",lines=3) }
    }
}

@Composable
private fun RuleEditor(sub: RuleSub, external: String, failureNo: Int, close: () -> Unit, save: (RuleSub, Boolean) -> Unit) {
    var name by remember { mutableStateOf(sub.name) }
    var url by remember { mutableStateOf(sub.url) }
    var type by remember { mutableIntStateOf(sub.type) }
    var auto by remember { mutableStateOf(sub.autoUpdate) }
    var reveal by remember { mutableStateOf(sub.url.isBlank()) }
    var error by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    LaunchedEffect(external,failureNo) { if (external.isNotBlank()) { error=external; sending=false } }
    fun submit(open: Boolean) {
        val link = runCatching { RuleLinks.parse(url) }.getOrNull()
        if (link==null) {
            error="请检查订阅网址，支持 HTTP、HTTPS 或阅读导入链接"
            return
        }
        val kind=link.hintedType ?: type
        if (kind==0 && auto && !link.url.startsWith("https://")) {
            error="自动更新需要 HTTPS 订阅地址"
            return
        }
        sending=true
        save(sub.copy(name=name.trim().ifBlank { link.host },url=link.url,type=kind,autoUpdate=auto && kind==0),open)
    }
    AlertDialog(onDismissRequest=close,title={ Text(if(sub.customOrder==Int.MAX_VALUE)"添加订阅" else "编辑订阅") },
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name,{name=it.take(96)},Modifier.fillMaxWidth(),label={Text("名称")},singleLine=true,
                    placeholder={Text("留空使用网站域名")})
                OutlinedTextField(url,{value->
                    url=value.trim().take(8192)
                    error=""
                    if(url.startsWith("legado:",true))runCatching { RuleLinks.parse(url) }.getOrNull()?.hintedType?.let { type=it }
                },Modifier.fillMaxWidth(),label={Text("订阅链接")},placeholder={Text("https://…")},maxLines=3,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri),
                    visualTransformation=if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon={IconButton({reveal=!reveal}){ Glyph(Mark.EYE,desc=if(reveal)"隐藏链接" else "显示链接") }})
                if (url.startsWith("http://",true)) Small("此地址未加密，请仅在可信网络手动使用。",Copper)
                Strong("订阅类型",15)
                ruleTypes.indices.chunked(2).forEach { pair ->
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        pair.forEach { i ->
                            FilterChip(selected=type==i,onClick={type=i},label={ Text(ruleTypes[i]) },modifier=Modifier.weight(1f))
                        }
                    }
                }
                when(type) {
                    0 -> BookSwitch("每天检查",auto,"只更新已从这里导入且本机未修改的兼容书源。新条目由你选择。"){auto=it}
                    1 -> Small("导入阅读的订阅源规则，在书房内预览。不会修改服务器 RSS。",lines=4)
                    2 -> Small("作用于原生分页的文字书和连载。只调整显示和搜索，保留原文。",lines=4)
                    3 -> Small("按文件的实际内容识别书源、订阅源或替换规则。",lines=3)
                }
                if (error.isNotBlank()) Small(error,Copper,lines=4)
            }
        },
        confirmButton={ Button({submit(true)},enabled=!sending && url.isNotBlank()) { Text("保存并预览") } },
        dismissButton={
            Row { TextButton(close) { Text("取消") }; TextButton({submit(false)},enabled=!sending && url.isNotBlank()){Text("仅保存")} }
        })
}

@Composable
internal fun ColumnScope.RulePreview(
    plan: RulePlan, active: Boolean, back: () -> Unit, apply: (Set<String>,KeepOptions) -> Unit,
) {
    val c=LocalContext.current
    val prefs=remember { c.getSharedPreferences("reader_rule_options",0) }
    val books=plan.document.type==RuleSubType.BOOK_SOURCE
    val standalone=books && plan.owner==null
    var options by remember(plan) { mutableStateOf(if(standalone)KeepOptions() else KeepOptions(
        prefs.getBoolean("keepName",true),prefs.getBoolean("keepGroup",true),prefs.getBoolean("keepEnabled",true))) }
    var picked by remember(plan){mutableStateOf(plan.selected)}
    var term by remember(plan){mutableStateOf("")}
    var status by remember(plan){mutableStateOf<RuleStatus?>(null)}
    var groups by remember(plan){mutableStateOf(emptySet<String>())}
    var choosing by remember(plan){mutableStateOf(false)}
    var onlyPicked by remember(plan){mutableStateOf(false)}
    var settings by remember { mutableStateOf(false) }
    var takeover by remember(plan){mutableStateOf(false)}
    val counts=plan.counts
    val filter=term.trim()
    val byStatus=status
    val byGroup=groups
    val subset=if(onlyPicked)picked else null
    val unfiltered=filter.isBlank() && byStatus==null && byGroup.isEmpty()
    // Do not let Select All apply a previous filter's rows during a long-list debounce.
    val results by key(plan,filter,byStatus,byGroup) {
        produceState<RuleRows?>(if(unfiltered)plan.visible else null) {
            if(unfiltered)return@produceState
            if (filter.isNotEmpty() && plan.choices.size>120) delay(115)
            value=withContext(Dispatchers.Default) {plan.filter(filter,byStatus,byGroup,null)}
        }
    }
    // Removing one checked row must not empty the list and lose the review scroll position.
    val rows=remember(results,subset) {
        if(subset==null)results else results?.let {found-> RuleRows(found.rows.filter {it.item.id in subset})}
    }
    val visible=rows?.rows.orEmpty()
    val indices=rows?.ids.orEmpty()
    val outside=remember(picked,indices,unfiltered){if(unfiltered)0 else picked.count {it !in indices}}
    val canPick=active && indices.isNotEmpty()
    val scrolling=rememberLazyListState()
    LaunchedEffect(filter,byStatus,byGroup,onlyPicked) {scrolling.requestScrollToItem(0)}
    Row(verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(term,{term=it.take(120)},Modifier.weight(1f).testTag("rule-preview-filter"),
            placeholder={Text("名称、分组或域名",maxLines=1)},singleLine=true,shape=RoundedCornerShape(16.dp),
            trailingIcon={if(term.isNotEmpty())IconButton({term=""}){Glyph(Mark.CLOSE,Quiet,17.dp,"清除预览关键词")}})
        TextButton({settings=true},enabled=active) {
            Column(Modifier.widthIn(max=108.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                Text("导入选项")
                if(books)Small(if(options.group.isBlank())"指定分组" else
                    (if(options.append)"追加 " else "替换为 ")+options.group,Tide,lines=1)
            }
        }
    }
    if(choosing)SourceGroupPicker("筛选分组",remember(plan){
        if(plan.ungrouped==0)plan.groups else mapOf("" to plan.ungrouped)+plan.groups
    },groups,{choosing=false}){groups=it;choosing=false}
    val filters:@Composable ()->Unit = {
        ImportMeter(plan.document, visible.size, picked.size)
        LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            item {FilterChip(onlyPicked,{onlyPicked=!onlyPicked},label={Text("只看已选")})}
            item {FilterChip(status==null,{status=null},label={Text("全部 "+plan.choices.size)})}
            RuleStatus.entries.forEach { filter ->
                if (counts.containsKey(filter)) item {
                    FilterChip(status==filter,{ status=if(status==filter)null else filter },
                        label={Text(filter.label+" "+counts[filter])})
                }
            }
        }
        val groupNames=remember(plan){plan.groups.keys.toList()}
        if(groupNames.isNotEmpty())LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
            item {FilterChip(groups.isEmpty(),{groups=emptySet()},label={Text("全部分组")})}
            if(groupNames.size>4)item { IconButton({choosing=true}){Glyph(Mark.FOLDER,Tide,20.dp,"筛选分组")} }
            if(plan.ungrouped>0)item {
                FilterChip("" in groups,{groups=if("" in groups)groups-"" else groups+""},label={Text("未分组 "+plan.ungrouped)})
            }
            items(groupNames,key={it}) { name->
                FilterChip(name in groups,{groups=if(name in groups)groups-name else groups+name},label={Text(name+" "+plan.groups[name],maxLines=1)})
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({picked=picked+indices},enabled=canPick) { Text("全选") }
            TextButton({picked=(picked-indices)+(indices-picked)},enabled=canPick) { Text("反选") }
            TextButton({picked=rows?.compatible.orEmpty()},enabled=canPick){Text("仅兼容项")}
            TextButton({picked=emptySet();onlyPicked=false},enabled=active) { Text("清空") }
            if(!unfiltered)TextButton({picked=indices},enabled=canPick){Text("只选当前")}
        }
    }
    // On short screens let the filters scroll away. Keep the query and import action reachable.
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val compact=maxHeight<350.dp
        Column(Modifier.fillMaxSize()) {
            if(!compact)filters()
            if(rows==null)LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(Modifier.weight(1f).testTag("rule-preview-rows"),state=scrolling) {
                if(compact)item { Column { filters() } }
                if (plan.conflicts.isNotEmpty()) item {
                    BookSwitch("改由本订阅更新",takeover,"与其他订阅重合 "+plan.conflicts.size+" 条。默认只关联，不覆盖原规则和更新来源。") {
                        takeover=it
                        plan.takeOver=it
                    }
                }
                if (plan.missing>0) item { Small("原订阅减少了 "+plan.missing+" 条，本机保留已有内容。",Copper,lines=3) }
                if (rows!=null && visible.isEmpty()) item { Notice("没有匹配的规则") }
                items(visible,key={it.item.id}) { row ->
                    val item=row.item
                    val selected=item.id in picked
                    val toggle={picked=if(selected)picked-item.id else picked+item.id}
                    Row(Modifier.fillMaxWidth().clickable(enabled=active,onClick=toggle).padding(vertical=8.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                        Checkbox(selected,{toggle()},enabled=active)
                        Column(Modifier.weight(1f)) {
                            Strong(item.name)
                            val detail=listOfNotNull(item.site?.kind,item.site?.host,item.group,if(!item.enabled)"停用" else null)
                                .filter { it.isNotBlank() }.joinToString(" · ")
                            if(detail.isNotBlank())Small(detail)
                            if(row.old!=null && row.old.name!=item.name)Small("原名  "+row.old.name,Plum)
                            if(row.old!=null && row.old.id in plan.conflicts) Small(if(takeover)"改由本订阅更新" else "仅关联，沿用原规则",Plum)
                            if(item.problem.isNotBlank())Small(item.problem,Copper,lines=3)
                        }
                        Small(row.status.label,when(row.status){
                            RuleStatus.NEW -> Tide
                            RuleStatus.UPDATE -> Plum
                            RuleStatus.EDITED -> Copper
                            else -> Quiet
                        })
                    }
                    HorizontalDivider(color=Line)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
        TextButton(back) { Text("返回") }
        if(rows!=null && outside>0) Small("含筛选外 "+outside+" 条",Copper,Modifier.weight(1f),lines=2)
        else Spacer(Modifier.weight(1f))
        Button({apply(picked,options)},enabled=active && rows!=null && picked.isNotEmpty()) { Text("导入所选  "+picked.size) }
    }
    if (settings) {
        var opt by remember { mutableStateOf(options) }
        AlertDialog(onDismissRequest={settings=false},title={ Text("导入选项") },text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BookSwitch("保留原名称",opt.keepName){opt=opt.copy(keepName=it)}
                BookSwitch("保留原分组",opt.keepGroup){opt=opt.copy(keepGroup=it)}
                BookSwitch("保留启用状态",opt.keepEnabled,"同时保留发现页开关"){opt=opt.copy(keepEnabled=it)}
                if(books) {
                    SourceGroupEntry(opt.group,plan.knownGroups) { opt=opt.copy(group=it) }
                    if(plan.conflicts.isNotEmpty() && !takeover)Small("仅关联的书源会保留原有分组。",Copper)
                    Small("导入只保存规则，脚本需要另行授权。",lines=2)
                } else OutlinedTextField(opt.group,{ opt=opt.copy(group=it.take(90)) },label={Text("指定分组（可选）")},
                    placeholder={Text("多个分组用逗号分隔")},singleLine=true)
                if (opt.group.isNotBlank()) BookSwitch("追加分组",opt.append,"关闭后使用指定分组替换原分组"){opt=opt.copy(append=it)}
                if(books && plan.automaticRules.isNotEmpty())ImportGroupReport(plan,picked,opt,takeover)
            }
        },confirmButton={TextButton({
            options=opt
            if(!standalone)prefs.edit().putBoolean("keepName",opt.keepName).putBoolean("keepGroup",opt.keepGroup)
                .putBoolean("keepEnabled",opt.keepEnabled).apply()
            settings=false
        },enabled=!books || opt.group.length<=512 && (opt.group.isBlank() || sourceGroupNames(opt.group).isNotEmpty())){Text("确定")}},
            dismissButton={TextButton({settings=false}){Text("取消")}})
    }
}

@Composable
private fun ColumnScope.LocalRuleList(items: List<RuleItem>,back:()->Unit,
                                      manage:(RuleItem,Boolean)->Unit,open:(RuleItem)->Unit) {
    var remove by remember { mutableStateOf<RuleItem?>(null) }
    TextButton(back) { Text("返回订阅列表") }
    LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (items.isEmpty()) item { Notice("在添加订阅时选择「订阅源」或「替换规则」，导入后可在这里启用和管理。") }
        items(items,key={it.id}) { rule ->
            PanelBox(color=Paper,pad=14) {
                BookSwitch(rule.name,rule.enabled,(if(rule.kind=="rss")"订阅源" else "替换规则")+"  ·  "+rule.group.ifBlank { "未分组" }) {
                    manage(rule,false)
                }
                if (rule.kind=="replace") Small(rule.raw.field("pattern")+" → "+rule.raw.field("replacement").ifEmpty { "删除匹配内容" })
                if (rule.problem.isNotBlank())Small(rule.problem,Copper,lines=3)
                Row {
                    if (rule.kind=="rss") TextButton({open(rule)},enabled=rule.enabled) { Text("预览内容") }
                    TextButton({remove=rule}) { Text("移除",color=Copper) }
                }
            }
        }
    }
    remove?.let { row ->
        AlertDialog(onDismissRequest={remove=null},title={Text("移除这条规则？")},text={Text(row.name)},
            confirmButton={TextButton({manage(row,true);remove=null}){ Text("确认移除") }},
            dismissButton={TextButton({remove=null}){Text("取消")}})
    }
}
