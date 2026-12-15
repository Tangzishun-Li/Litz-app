package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*

@Composable
internal fun matchingSources(list: List<ReadingSource>, query: String): List<ReadingSource> {
    val term=query.trim()
    val matches by produceState(list,list,term) {
        if (term.isBlank()) value=list
        else {
            if (list.size>120) delay(100)
            value=withContext(Dispatchers.Default) { list.filter { it.matchesQuery(term) } }
        }
    }
    return matches
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColumnScope.SourceManagement(
    index: SourceIndex,
    query: String,
    onQuery: (String)->Unit,
    selection: Set<String>?,
    select: (Set<String>?)->Unit,
    active: Boolean,
    subscriptions: ()->Unit,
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
    var group by remember { mutableStateOf<String?>(null) }
    var kind by remember { mutableStateOf(SiteFilter.ALL) }
    var sort by remember { mutableStateOf(SiteOrder.SAVED) }
    var options by remember { mutableStateOf(false) }
    var grouping by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<Set<String>?>(null) }
    val term=query.trim()
    val filter=kind
    val order=sort
    val groupFilter=group
    val visible by produceState(index.sites,index,term,filter,groupFilter,order) {
        if (term.isNotEmpty() && index.sites.size>120) delay(100)
        value=withContext(Dispatchers.Default) { index.filter(term,filter,groupFilter,order) }
    }
    val multi=selection!=null
    val picked=selection.orEmpty()
    val batch=active && picked.isNotEmpty()
    fun toggle(id:String) {
        select(if (id in picked) picked-id else picked+id)
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(query,{onQuery(it.take(128))},Modifier.weight(1f),singleLine=true,
            shape=RoundedCornerShape(16.dp),placeholder={Text("名称、域名或分组")},
            trailingIcon={
                if(query.isNotBlank()) IconButton({onQuery("")}) { Glyph(Mark.CLOSE,Quiet,16.dp,"清除筛选") }
            })
        IconButton({options=true}) {
            Glyph(Mark.SORT,if(group!=null || filter!=SiteFilter.ALL || order!=SiteOrder.SAVED)Tide else Print,21.dp,"筛选与排序")
        }
    }
    if (index.groups.isNotEmpty()) LazyRow(horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        item { FilterChip(group==null,{group=null},label={Text("全部分组")}) }
        if (index.ungrouped) item { FilterChip(group=="",{group=""},label={Text("未分组")}) }
        items(index.groups) { name ->
            FilterChip(group==name,{group=if(group==name)null else name},label={Text(name,maxLines=1)})
        }
    }
    if (multi) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Strong("已选 "+picked.size,16,Tide,Modifier.weight(1f))
            TextButton({select(picked+visible.map { it.id })},enabled=active){Text("全选当前")}
            TextButton({
                val ids=visible.map { it.id }.toSet()
                select((picked-ids)+(ids-picked))
            },enabled=active){Text("反选")}
            TextButton({select(null)},enabled=active){Text("完成")}
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({change(SourceChanges(enabled=true),picked)},enabled=batch){Text("启用")}
            TextButton({change(SourceChanges(enabled=false),picked)},enabled=batch){Text("停用")}
            TextButton({grouping=true},enabled=batch){Text("分组")}
            TextButton({export(picked)},enabled=batch){Text("导出所选")}
            TextButton({removal=picked},enabled=batch){Text("移除",color=Copper)}
        }
    } else Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        TextButton(subscriptions,enabled=active) { Text("书源订阅") }
        TextButton({edit(null)},enabled=active){Text("新建 / 粘贴")}
        TextButton(pick,enabled=active){Text("导入文件")}
        TextButton({select(emptySet())},enabled=active && index.sites.isNotEmpty()){Text("批量")}
        BookCodeButton(active,scan)
        TextButton({export(null)},enabled=active && index.sites.isNotEmpty()){Text("导出全部")}
    }
    LaunchedEffect(term,filter,groupFilter,order) { if (listState.firstVisibleItemIndex>=visible.size) listState.scrollToItem(0) }
    LazyColumn(Modifier.weight(1f),state=listState,verticalArrangement=Arrangement.spacedBy(5.dp),
        contentPadding=PaddingValues(bottom=18.dp)) {
        if (!multi) item {
            val scope=if (group!=null || filter!=SiteFilter.ALL || term.isNotEmpty())
                "当前 "+visible.size+"  ·  "+filter.title else "已启用 "+index.sites.count { it.enabled }+" / "+index.sites.size
            Section(scope,if (order==SiteOrder.SAVED) "筛选与排序" else order.title){options=true}
        }
        if (index.sites.isEmpty()) item {
            Notice("从订阅、文件或网址导入阅读书源，也可接入自己的 OPDS 书库。私人书库可在保存后设置账号。导入不会自动授权脚本。")
        } else if (visible.isEmpty()) item {
            Notice("没有符合条件的书源")
            TextButton({group=null;kind=SiteFilter.ALL;onQuery("")}) { Text("清除筛选") }
        }
        items(visible,key={it.id}) { site ->
            val on=site.id in picked
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp))
                .background(if(on) SoftSea else Paper)
                .combinedClickable(enabled=active,
                    onClick={if(multi) toggle(site.id) else edit(site)},onLongClick={toggle(site.id)})
                .padding(start=12.dp,end=4.dp,top=5.dp,bottom=5.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    if(multi) Checkbox(on,{toggle(site.id)},enabled=active)
                    Column(Modifier.weight(1f)) {
                        Strong(site.name)
                    index.latency[site.id]?.takeIf {it>0}?.let {Small("上次响应  "+it+" ms",Tide)}
                        Small(listOf(site.kind,site.host,site.group).filter { it.isNotBlank() }.joinToString(" · "),lines=1)
                    }
                    if (multi) Small(if(site.enabled)"已启用" else "已停用",if(site.enabled)Tide else Quiet)
                    else {
                        Switch(site.enabled,{change(SourceChanges(enabled=it),setOf(site.id))},enabled=active)
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton({menu=true},enabled=active) { Glyph(Mark.MORE,Quiet,21.dp,site.name+" 操作") }
                            DropdownMenu(menu,{menu=false}) {
                                DropdownMenuItem(text={Text("只搜这条书源")},onClick={menu=false;search(site)})
                            DropdownMenuItem(text={Text("账号")},onClick={menu=false;account(site)})
                                DropdownMenuItem(text={Text(if (site.mode=="opds") "浏览" else "检查与调试")},
                                    enabled=site.mode!="opds" || site.enabled,onClick={menu=false;test(site)})
                                DropdownMenuItem(text={Text("访问权限")},onClick={menu=false;permission(site)})
                                DropdownMenuItem(text={Text("编辑")},onClick={menu=false;edit(site)})
                                if (site.discover.isNotEmpty()) {
                                val onNow=site.raw.optBoolean("enabledExplore",true)
                                DropdownMenuItem(text={Text(if(onNow)"关闭发现" else "启用发现")},onClick={
                                    menu=false;change(SourceChanges(explore=!onNow),setOf(site.id))
                                })
                            }
                            if(order==SiteOrder.SAVED) {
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
                        .clickable(enabled=active) { permission(site) }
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
                SiteOrder.entries.forEach { item ->
                    Row(Modifier.fillMaxWidth().clickable {sort=item},verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(sort==item,{sort=item})
                        Text(item.title)
                    }
                }
            }
        },confirmButton={TextButton({options=false}){Text("完成")}},
            dismissButton={TextButton({kind=SiteFilter.ALL;group=null;sort=SiteOrder.SAVED;onQuery("");options=false}){Text("重置")}})
    }
    if (grouping) {
        var names by remember { mutableStateOf("") }
        var append by remember { mutableStateOf(true) }
        AlertDialog(onDismissRequest={grouping=false},title={Text("调整 "+picked.size+" 个书源的分组")},
            text={
                Column {
                    OutlinedTextField(names,{names=it.take(180)},label={Text("分组名称")},placeholder={Text("多个分组以逗号分隔")})
                    BookSwitch("追加分组",append,"关闭后替换已有分组。留空可清除分组。"){append=it}
                }
            },confirmButton={TextButton({
                grouping=false
                group=null
                change(SourceChanges(group=names,append=append),picked)
            },enabled=batch && (!append || names.isNotBlank())){Text(if(!append && names.isBlank())"清除分组" else "保存")}},
            dismissButton={TextButton({grouping=false}){Text("取消")}})
    }
    removal?.let { ids ->
        AlertDialog(onDismissRequest={removal=null},title={Text("移除 "+ids.size+" 个书源？")},
            text={Text("书架、已缓存的章节、进度和笔记都会保留。新章节需要重新接入书源。")},
            confirmButton={TextButton({removal=null;group=null;change(SourceChanges(remove=true),ids)}){Text("移除",color=Copper)}},
            dismissButton={TextButton({removal=null}){Text("取消")}})
    }
}
