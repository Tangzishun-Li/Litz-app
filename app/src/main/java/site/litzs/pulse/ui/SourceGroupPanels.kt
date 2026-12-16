package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.reader.*

/** Empty set means all sources. An empty string is the explicit ungrouped choice. */
@Composable
internal fun SourceGroupPicker(
    title:String, counts:Map<String,Int>, initial:Set<String>, close:()->Unit, confirm:(Set<String>)->Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(initial) }
    val choices=remember(counts,initial) { (counts.keys+initial).toList() }
    val visible=remember(query,choices) { choices.filter { it.ifEmpty { "未分组" }.contains(query.trim(),true) } }
    val scroll=rememberLazyListState()
    LaunchedEffect(query) { scroll.requestScrollToItem(0) }
    LibrarySheet(title,close,initiallyFull=true,headerActions={
        TextButton({selected=emptySet()},enabled=selected.isNotEmpty()){Text("清空")}
    }) {
        OutlinedTextField(query,{query=it.take(128)},Modifier.fillMaxWidth(),singleLine=true,
            shape=RoundedCornerShape(16.dp),placeholder={Text("查找分组")},
            trailingIcon={if(query.isNotEmpty())IconButton({query=""}){Glyph(Mark.CLOSE,Quiet,17.dp,"清除分组关键词")}})
        LazyColumn(Modifier.weight(1f),state=scroll) {
            if(visible.isEmpty())item { Notice("没有匹配的分组") }
            items(visible,key={it}) { name->
                val on=name in selected
                Row(Modifier.fillMaxWidth().toggleable(on,role=Role.Checkbox) {
                    selected=if(it)selected+name else selected-name
                }.heightIn(min=50.dp).padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Checkbox(on,null)
                    Strong(name.ifEmpty { "未分组" },16,if(on)Tide else Print,Modifier.weight(1f),lines=2)
                    counts[name]?.takeIf { it>=0 }?.let { Small(it.toString()) }
                }
            }
        }
        HorizontalDivider(color=Line)
        Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
            val summary=when {
                title!="筛选分组" -> "已选 "+selected.size+" 组"
                selected.isEmpty() -> "不限分组"
                else -> "已选 "+selected.size+" 组 · 匹配任一组"
            }
            Small(summary,modifier=Modifier.weight(1f))
            Button({confirm(selected)}) { Text("确定分组") }
        }
    }
}

@Composable
internal fun SourceGroupEntry(names:String,known:List<String>,optional:Boolean=true,change:(String)->Unit) {
    var choosing by remember { mutableStateOf(false) }
    val groups=remember(names) { if(names.length>512)emptyList() else sourceGroupNames(names) }
    OutlinedTextField(names,change,Modifier.fillMaxWidth().testTag("source-group-input"),singleLine=true,
        label={Text(if(optional)"指定分组（可选）" else "指定分组",maxLines=1,overflow=TextOverflow.Ellipsis)},
        placeholder={Text("多个分组用逗号分隔")},isError=names.isNotBlank() && groups.isEmpty() || names.length>512,
        trailingIcon={if(known.isNotEmpty())IconButton({choosing=true}) { Glyph(Mark.FOLDER,Tide,21.dp,"选择已有分组") }})
    if(names.length>512)Small("分组上限为 512 字，请缩短名称",Copper)
    if(choosing)SourceGroupPicker("选择已有分组",remember(known){known.associateWith { -1 }},
        groups.toSet(),{choosing=false}) {
        change(it.joinToString(","))
        choosing=false
    }
}

@Composable
internal fun ImportGroupReport(plan:RulePlan,picked:Set<String>,options:KeepOptions,takeOwnership:Boolean) {
    var show by remember {mutableStateOf(false)}
    TextButton({show=!show},enabled=picked.isNotEmpty()) {
        Text(if(show)"收起自动分组预览" else "预览自动分组 · "+plan.automaticRules.size+" 条规则")
    }
    if(show)key(plan,picked,options,takeOwnership) {
        var problem by remember {mutableStateOf("")}
        val result by produceState<GroupReport?>(null) {
            delay(150)
            try {
                value=withContext(Dispatchers.Default) { plan.previewGroups(picked,options,takeOwnership) }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { problem=sourceError(e) }
        }
        val ready=result
        if(problem.isNotBlank())Small(problem,Copper,lines=3)
        else if(ready==null)LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            Strong("本次命中 "+ready.matches+" 个 · 追加 "+ready.changed+" 个",15,Tide,lines=2)
            ready.results.forEachIndexed { i,match->
                Small(plan.automaticRules[i].group+"  ·  "+match.count+" 个",Print)
                if(match.count>0)Small("示例  "+match.samples.joinToString("、"),lines=2)
            }
        }
    }
}

@Composable
internal fun BatchSourceGroups(index:SourceIndex,count:Int,outside:Int,close:()->Unit,save:(SourceChanges)->Unit) {
    var mode by remember { mutableIntStateOf(0) }
    var names by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val groups=remember(names){if(names.length>512)emptyList() else sourceGroupNames(names)}
    val choices=listOf("追加","移除","替换")
    val valid=names.length<=512 && (groups.isNotEmpty() || mode==2 && names.isBlank())
    fun submit()=save(SourceChanges(group=names,append=mode==0,subtract=mode==1))
    AlertDialog(onDismissRequest=close,title={Text("整理 "+count+" 个书源")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(outside>0)Small("包含当前列表之外的 "+outside+" 个书源",Copper)
            ChoiceRow(choices,mode){mode=it}
            SourceGroupEntry(names,index.groups,optional=mode==2){names=it}
            Small(when(mode) {
                0 -> "可从文件夹里多选，也可以填写新分组。保留已有分组。"
                1 -> "仅移除指定的分组，书源和其他分组都会保留。"
                else -> "将替换所选书源的全部分组。留空可清除分组。"
            },lines=4)
        }
    },confirmButton={TextButton({if(mode==2)confirm=true else submit()},enabled=valid) {
        Text(if(mode==2 && names.isBlank())"清除分组" else "保存")
    }},dismissButton={TextButton(close){Text("取消")}})
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("替换原有分组？")},
        text={Text("所选 "+count+" 个书源将"+if(groups.isEmpty())"移至未分组。" else "只保留 "+groups.joinToString("、"))},
        confirmButton={TextButton({confirm=false;submit()}){Text("确认替换",color=Copper)}},
        dismissButton={TextButton({confirm=false}){Text("返回")}})
}

@Composable
internal fun AutomaticSourceGroups(index:SourceIndex,close:()->Unit,completed:(String)->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var rules by remember { mutableStateOf<List<SourceGroupRule>?>(null) }
    var editor by remember { mutableIntStateOf(-1) }
    var failure by remember { mutableStateOf("") }
    var applying by remember { mutableStateOf(false) }
    var existing by remember { mutableStateOf(false) }
    LaunchedEffect(c) {
        try { rules=withContext(Dispatchers.IO) { SourceGrouping.load(c) } }
        catch(e:CancellationException) { throw e }
        catch(e:Exception) { failure=sourceError(e) }
    }
    val current=rules
    val preview by key(current,index) {
        produceState<SourceGroupPreview?>(null) {
            if(current!=null) {
                failure=""
                try { value=withContext(Dispatchers.Default) { SourceGrouping(current).preview(index.sites) } }
                catch(e:CancellationException) { throw e }
                catch(e:Exception) { failure=sourceError(e) }
            }
        }
    }
    val checked=preview
    LibrarySheet("自动分组",{if(!applying)close()},initiallyFull=true,headerActions={
        TextButton({editor=current?.size ?: -1},enabled=current!=null && current.size<SourceGrouping.MAX_RULES && !applying) {
            Glyph(Mark.ADD,Tide,17.dp)
            Text("添加规则")
        }
    }) {
        if(failure.isNotBlank())Small(failure,Copper,lines=4)
        if(checked==null && failure.isBlank() || applying)LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            item {
                Small("按书源名称、域名、地址或类型匹配。所有命中的组都会追加，重复组只加一次。删除规则不会清除分组。",lines=5)
            }
            if(current!=null && current.isEmpty())item { Notice("还没有规则。可添加名称规则“文库|书屋”，将匹配的书源加入同一个组。") }
            itemsIndexed(current.orEmpty()) { i,rule->
                val result=checked?.results?.getOrNull(i)
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Paper)
                    .clickable(enabled=!applying){editor=i}.padding(14.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Strong(rule.group,16,Print,Modifier.weight(1f))
                        if(result!=null)Small("命中 "+result.count+" 个",Tide)
                        Glyph(Mark.EDIT,Quiet,17.dp,"编辑第 "+(i+1)+" 条规则")
                    }
                    Small(rule.field.label+"  ·  "+rule.expression,Print,lines=3)
                    if(result!=null && result.count>0)Small("示例  "+result.samples.joinToString("、"),lines=2)
                }
            }
        }
        HorizontalDivider(color=Line)
        if(checked!=null && checked.changed>0) {
            BookSwitch("同时整理已有书源",existing,"共命中 "+checked.matches+" 个，将追加分组到 "+checked.changed+" 个书源。"){
                if(!applying)existing=it
            }
        } else if(checked!=null && current?.isNotEmpty()==true)Small("共命中 "+checked.matches+" 个，无需修改已有书源。")
        Row(Modifier.padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
            Small("保存后用于后续导入及订阅更新",modifier=Modifier.weight(1f))
            val applyExisting=existing && checked!=null && checked.changed>0
            Button({
                if(checked!=null && !applying) {
                    applying=true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { checked.save(c,applyExisting) }
                            completed(if(applyExisting)"已整理 "+checked.changed+" 个书源" else "已保存自动分组规则")
                        } catch(e:CancellationException) { throw e }
                        catch(e:Exception) { failure=sourceError(e) }
                        finally { applying=false }
                    }
                }
            },enabled=!applying && checked!=null) { Text(if(applyExisting)"保存并整理" else "保存规则") }
        }
    }
    if(current!=null && editor in 0..current.size)key(editor) {
        SourceRuleEditor(current,editor,{editor=-1}) { rules=it;editor=-1;existing=false }
    }
}

@Composable
private fun SourceRuleEditor(
    rules:List<SourceGroupRule>, at:Int, close:()->Unit, confirm:(List<SourceGroupRule>)->Unit,
) {
    val prior=rules.getOrNull(at)
    var draft by remember { mutableStateOf(prior ?: SourceGroupRule()) }
    var error by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest=close,title={Text(if(prior==null)"添加分组规则" else "编辑分组规则")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            ChoiceRow(SourceField.entries.map {it.label},draft.field.ordinal) {draft=draft.copy(field=SourceField.entries[it]);error=""}
            OutlinedTextField(draft.expression,{draft=draft.copy(expression=it);error=""},singleLine=true,
                label={Text("正则表达式")},placeholder={Text("例如  文库|书屋")})
            Small("RE2 语法，不区分大小写，最多 160 字。地址略去查询参数与片段。",lines=4)
            OutlinedTextField(draft.group,{draft=draft.copy(group=it);error=""},label={Text("加入分组")},singleLine=true)
            if(error.isNotEmpty())Small(error,Copper,lines=4)
            if(prior!=null)TextButton({confirm(rules.filterIndexed { i,_->i!=at })}){Text("删除这条规则",color=Copper)}
        }
    },confirmButton={TextButton({
        val next=rules.toMutableList()
        if(prior==null)next.add(draft) else next[at]=draft
        try { confirm(SourceGrouping(next).rules) }
        catch(e:Exception) { error=sourceError(e) }
    }){Text("预览命中")}},dismissButton={TextButton(close){Text("取消")}})
}
