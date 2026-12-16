package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*



@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColumnScope.SourceManagement(
    index: SourceIndex,
    query: String,
    onQuery: (String)->Unit,
    selection: Set<String>?,
    select: (Set<String>?)->Unit,
    active: Boolean,
    screen:SourceView,
    subscriptions: ()->Unit,
    notify: (String)->Unit,
    edit: (ReadingSource?)->Unit,
    pick: ()->Unit,
    scan: (String)->Unit,
    listState: LazyListState,
    export: (Set<String>?)->Unit,
    account: (ReadingSource)->Unit,
    permission: (ReadingSource)->Unit,
    search: (ReadingSource)->Unit,
    test: (ReadingSource)->Unit,
    change: (SourceChanges, Set<String>)->Unit,
) {
    val c=LocalContext.current
    var watch by remember { mutableStateOf(Serials.monitoring(c)) }
    var groups by screen.groups
    var choosing by remember { mutableStateOf(false) }
    var automatic by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    var kind by screen.filter
    var sort by screen.sort
    var reverse by screen.reverse
    var arranging by remember {mutableStateOf(false)}
    var interval by remember {mutableStateOf(false)}
    var offline by remember {mutableStateOf<List<ReadingSource>?>(null)}
    var variables by remember {mutableStateOf<ReadingSource?>(null)}
    var help by remember {mutableStateOf(false)}
    var options by remember { mutableStateOf(false) }
    var grouping by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<Set<String>?>(null) }
    val term=query.trim()
    val filter=kind
    val order=sort
    val groupFilter=groups
    val input=SiteProjection(index,term,filter,groupFilter,order,reverse)
    val window by produceState(screen.last,input) {
        if(value?.input!=input){
            if(term.isNotEmpty() && index.sites.size>120)delay(100)
            val listed=withContext(Dispatchers.Default) {
                index.filter(term,filter,groupFilter,order).let {if(input.reverse)it.asReversed() else it}
            }
            if(screen.last?.input?.copy(index=index)!=input)listState.requestScrollToItem(0)
            value=SiteWindow(input,listed)
            screen.last=value
        }
    }
    val visible=window?.sites.orEmpty()
    val ready=active && input==window?.input
    val multi=selection!=null
    val picked=selection.orEmpty()
    val outside=remember(picked,visible) { if(picked.isEmpty())0 else picked.size-visible.count { it.id in picked } }
    val batch=ready && picked.isNotEmpty()
    fun toggle(id:String) {
        select(if (id in picked) picked-id else picked+id)
    }
    if(screen.searching.value)OutlinedTextField(query,{onQuery(it.take(128))},Modifier.fillMaxWidth(),singleLine=true,
        shape=RoundedCornerShape(16.dp),placeholder={Text("名称、域名或分组")},
        trailingIcon={
            if(query.isNotBlank()) IconButton({onQuery("")}) { Glyph(Mark.CLOSE,Quiet,16.dp,"清除筛选") }
        })
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        val groupLabel=when(groups.size) {
            0 -> "全部分组"
            1 -> groups.first().ifEmpty { "未分组" }
            else -> "已选 "+groups.size+" 组"
        }
        Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
            .background(if(groups.isEmpty())Paper else SoftSea)
            .selectable(groups.isNotEmpty(),enabled=active,role=Role.Button){choosing=true}
            .heightIn(min=44.dp).padding(horizontal=6.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text(groupLabel,Modifier.weight(1f),color=if(groups.isEmpty())Print else Tide,
                fontSize=14.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            Glyph(Mark.DOWN,Tide,15.dp,"筛选分组")
        }
        IconButton({options=true},enabled=active) {
            Glyph(Mark.SORT,if(filter!=SiteFilter.ALL || order!=SiteOrder.SAVED || reverse)Tide else Print,21.dp,"筛选与排序")
        }
        if(multi) {
            Column(Modifier.widthIn(max=108.dp)) {
                Strong("已选 "+picked.size,15,Tide)
                if(outside>0)Small("含筛选外 "+outside+" 个",Copper)
            }
            TextButton({select(null)},enabled=active){Text("完成")}
        } else {
            TextButton(subscriptions,enabled=active,contentPadding=PaddingValues(horizontal=3.dp)) { Text("书源订阅") }
            TextButton({select(emptySet())},enabled=active && index.sites.isNotEmpty(),modifier=Modifier.width(48.dp),
                contentPadding=PaddingValues(horizontal=3.dp)){Text("批量")}
            IconButton({more=true},enabled=active){Glyph(Mark.MORE,Print,22.dp,"导入与更多书源操作")}
        }
    }
    if (multi) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({select(picked+visible.map { it.id })},enabled=ready){Text("全选当前")}
            TextButton({
                val ids=visible.map { it.id }.toSet()
                select((picked-ids)+(ids-picked))
            },enabled=ready){Text("反选")}
            TextButton({grouping=true},enabled=batch){Text("分组")}
            TextButton({interval=true},enabled=ready && visible.isNotEmpty()){Text("选择区间")}
            TextButton({change(SourceChanges(enabled=true),picked)},enabled=batch){Text("启用")}
            TextButton({change(SourceChanges(enabled=false),picked)},enabled=batch){Text("停用")}
            TextButton({export(picked)},enabled=batch){Text("导出所选")}
            TextButton({offline=index.sites.filter {it.id in picked}},enabled=batch){Text("检查所选")}
            TextButton({change(SourceChanges(position=0),picked)},enabled=batch){Text("移到顶部")}
            TextButton({change(SourceChanges(position=Int.MAX_VALUE),picked)},enabled=batch){Text("移到底部")}
            val withDiscover=remember(picked,index){picked.filterTo(hashSetOf()){index.byId[it]?.discover?.isNotBlank()==true}}
            if(withDiscover.isNotEmpty()) {
                TextButton({change(SourceChanges(explore=true),withDiscover)},enabled=batch){Text("开启发现 "+withDiscover.size)}
                TextButton({change(SourceChanges(explore=false),withDiscover)},enabled=batch){Text("关闭发现 "+withDiscover.size)}
            }
            TextButton({removal=picked},enabled=batch){Text("移除",color=Copper)}
        }
    }
    if(more)LibrarySheet("书源操作",{more=false}) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Strong("添加书源")
            DropdownMenuItem(text={Text("新建 / 粘贴")},leadingIcon={Glyph(Mark.ADD,Tide)},onClick={more=false;edit(null)})
            DropdownMenuItem(text={Text("导入文件")},leadingIcon={Glyph(Mark.FOLDER,Tide)},onClick={more=false;pick()})
            Row(verticalAlignment=Alignment.CenterVertically) {
                Glyph(Mark.SCAN,Tide,modifier=Modifier.padding(start=12.dp))
                BookCodeButton(active,{more=false;scan(it)})
            }
            HorizontalDivider(color=Line)
            DropdownMenuItem(text={Text("自动分组")},onClick={more=false;automatic=true})
            DropdownMenuItem(text={Text("手动排列")},enabled=ready && visible.size>1,onClick={more=false;arranging=true})
            DropdownMenuItem(text={Text("导出全部")},enabled=index.sites.isNotEmpty(),onClick={more=false;export(null)})
            DropdownMenuItem(text={Text("使用说明")},onClick={more=false;help=true})
        }
    }
    if(choosing) {
        val counts=remember(index) {
            buildMap {
                if(index.ungrouped)put("",index.ungroupedCount)
                index.groupIds.forEach { (name,ids)-> put(name,ids.size) }
            }
        }
        SourceGroupPicker("筛选分组",counts,groups,{choosing=false}){groups=it;choosing=false}
    }
    if(automatic)AutomaticSourceGroups(index,{automatic=false}) { automatic=false;notify(it) }
    if(input!=window?.input)LinearProgressIndicator(Modifier.fillMaxWidth())
    LaunchedEffect(window?.input) {
        if(window!=null && listState.firstVisibleItemIndex>=visible.size) listState.scrollToItem(0)
    }
    LazyColumn(Modifier.weight(1f).testTag("litz-source-list"),state=listState,verticalArrangement=Arrangement.spacedBy(5.dp),
        contentPadding=PaddingValues(bottom=18.dp)) {
        if (!multi) item {
            val count=remember(index){index.sites.count { it.enabled }}
            val scope=if (groups.isNotEmpty() || filter!=SiteFilter.ALL || term.isNotEmpty())
                "当前 "+visible.size+"  ·  "+filter.title else "已启用 "+count+" / "+index.sites.size
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                val summary=if(input!=window?.input)"正在筛选…" else
                    scope+if(order==SiteOrder.SAVED && !reverse)"" else "  ·  "+order.title+if(reverse)"逆序" else ""
                Small(summary,
                    modifier=Modifier.weight(1f))
                TextButton({automatic=true},enabled=active){Text("自动分组")}
            }
        }
        if (index.sites.isEmpty()) item {
            Notice("从订阅、文件或网址导入阅读书源，也可接入自己的 OPDS 书库。私人书库可在保存后设置账号。导入不会自动授权脚本。")
        } else if (visible.isEmpty()) item {
            Notice("没有符合条件的书源")
            TextButton({groups=emptySet();kind=SiteFilter.ALL;onQuery("")}) { Text("清除筛选") }
        }
        itemsIndexed(visible,key={_,s->s.id}) { posInList,site ->
            val on=site.id in picked
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp))
                .background(if(on) SoftSea else Paper)
                .combinedClickable(enabled=ready,
                    onClick={if(multi) toggle(site.id) else edit(site)},onLongClick={toggle(site.id)})
                .padding(start=12.dp,end=4.dp,top=5.dp,bottom=5.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    if(multi) Column(horizontalAlignment=Alignment.CenterHorizontally){
                        Checkbox(on,{toggle(site.id)},enabled=ready)
                        Small((posInList+1).toString(),Quiet)
                    }
                    Column(Modifier.weight(1f)) {
                        Strong(site.name)
                        index.latency[site.id]?.takeIf {it>0}?.let {Small("上次响应  "+it+" ms",Tide)}
                        Small(listOf(site.kind,site.host,site.group).filter { it.isNotBlank() }.joinToString(" · "),lines=1)
                    }
                    if (multi) Small(if(site.enabled)"已启用" else "已停用",if(site.enabled)Tide else Quiet)
                    else {
                        Switch(site.enabled,{change(SourceChanges(enabled=it),setOf(site.id))},enabled=ready)
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton({menu=true},enabled=ready) { Glyph(Mark.MORE,Quiet,21.dp,site.name+" 操作") }
                            DropdownMenu(menu,{menu=false}) {
                                DropdownMenuItem(text={Text("只搜这条书源")},onClick={menu=false;search(site)})
                                DropdownMenuItem(text={Text("账号")},onClick={menu=false;account(site)})
                                DropdownMenuItem(text={Text(if (site.mode=="opds") "浏览" else "检查与调试")},
                                    enabled=site.mode!="opds" || site.enabled,onClick={menu=false;test(site)})
                                DropdownMenuItem(text={Text("访问权限")},onClick={menu=false;permission(site)})
                                DropdownMenuItem(text={Text("编辑")},onClick={menu=false;edit(site)})
                                if(site.mode=="legado") DropdownMenuItem(text={Text("来源变量")},onClick={menu=false;variables=site})
                                DropdownMenuItem(text={Text("导出与分享")},onClick={menu=false;export(setOf(site.id))})
                                if (site.discover.isNotEmpty()) {
                                    val onNow=site.raw.optBoolean("enabledExplore",true)
                                    DropdownMenuItem(text={Text(if(onNow)"关闭发现" else "启用发现")},onClick={
                                        menu=false;change(SourceChanges(explore=!onNow),setOf(site.id))
                                    })
                                }
                                if(order==SiteOrder.SAVED && !reverse) {
                                    val at=index.sites.indexOf(site)
                                    listOf("置顶" to 0,"上移" to at-1,"下移" to at+1,"置底" to index.sites.lastIndex).forEach { (label,pos) ->
                                        if(pos in index.sites.indices && pos!=at)
                                            DropdownMenuItem(text={Text(label)},onClick={menu=false;change(SourceChanges(position=pos),setOf(site.id))})
                                    }
                                }
                                DropdownMenuItem(text={Text("移除",color=Copper)},onClick={menu=false;removal=setOf(site.id)})
                            }
                        }
                    }
                }
                if (site.structuralProblem.isNotBlank()) Small(site.structuralProblem,Copper,lines=1)
                else if (!multi && site.needsScript) {
                    val allowed=RuleAccess.granted(c,site)
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (allowed) SoftSea else SoftOrange)
                        .clickable(enabled=ready) { permission(site) }
                        .padding(horizontal=10.dp,vertical=7.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Small(if (allowed) "已允许隔离脚本" else "此书源含脚本",
                            if (allowed) Tide else Copper,Modifier.weight(1f))
                        Strong(if (allowed) "管理权限" else "授权脚本",14,Tide)
                        Glyph(Mark.NEXT,Tide,16.dp)
                    }
                }
            }
        }
    }
    offline?.let {sites-> CheckSelectedSources(sites,{offline=null}){site->offline=null;test(site)} }
    if(help)SourceEditorHelp {help=false}
    variables?.let {site->SourceVariables(site){variables=null}}
    if (options) {
        AlertDialog(onDismissRequest={options=false},title={Text("筛选与排序")},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BookSwitch("检查连载更新",watch,"约每 8 小时检查未读完的书，只更新目录") {
                    watch=it
                    Serials.schedule(c,it)
                }
                Strong("书源状态")
                SiteFilter.entries.forEach { item ->
                    Row(Modifier.fillMaxWidth().clickable {kind=item},verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(kind==item,{kind=item})
                        Text(item.title)
                    }
                }
                HorizontalDivider(color=Line)
                Strong("排列方式")
                BookSwitch("反向排列",reverse,"手动保存后将切回保存顺序。"){reverse=it}
                SiteOrder.entries.forEach { item ->
                    Row(Modifier.fillMaxWidth().clickable {sort=item},verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(sort==item,{sort=item})
                        Text(item.title)
                    }
                }
            }
        },confirmButton={TextButton({options=false}){Text("完成")}},
            dismissButton={TextButton({kind=SiteFilter.ALL;groups=emptySet();sort=SiteOrder.SAVED;reverse=false;onQuery("");options=false}){ResetLabel()}})
    }
    if(ready && interval && visible.isNotEmpty()) SourceRange(visible,listState.firstVisibleItemIndex,{interval=false}){
        interval=false;select(picked+it)
    }
    if(ready && arranging && visible.isNotEmpty()) SourceArrange(visible,index,listState.firstVisibleItemIndex,{arranging=false}) {ids->
        arranging=false
        change(SourceChanges(orderKeys=ids),ids.toSet())
    }
    if (grouping) BatchSourceGroups(index,picked.size,outside,{grouping=false}) { changes->
        grouping=false
        if(batch)change(changes,picked)
    }
    removal?.let { ids ->
        AlertDialog(onDismissRequest={removal=null},title={Text("移除 "+ids.size+" 个书源？")},
            text={Text("书架、已缓存的章节、进度和笔记都会保留。新章节需要重新接入书源。")},
            confirmButton={TextButton({removal=null;change(SourceChanges(remove=true),ids)}){Text("移除",color=Copper)}},
            dismissButton={TextButton({removal=null}){Text("取消")}})
    }
}
