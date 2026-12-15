package site.litzs.pulse.ui

import android.net.Uri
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

@Composable
internal fun ColumnScope.SourceEditor(
    existing: ReadingSource?,
    save: (ReadingSource) -> Unit,
    parse: (String) -> Unit,
) {
    var mode by remember {
        mutableIntStateOf(
            when (existing?.mode) {
                "opds" -> 0
                "legado" -> 2
                else -> 0
            }
        )
    }
    var seed by remember {mutableStateOf(existing)}
    val keys=remember {mutableStateMapOf<String,String>().apply {putAll(SourceForm.fields(existing))}}
    var comic by remember { mutableStateOf(existing?.comic == true) }
    var reason by remember { mutableStateOf("") }
    var help by remember {mutableStateOf(false)}
    var clipboard by remember {mutableStateOf<String?>(null)}
    fun current()=SourceForm.merge(seed,keys,mode==0,comic)
    fun rawSite():ReadingSource? {
        val found=runCatching {Sources.fromText(keys["json"].orEmpty()).single()}.getOrNull()
        if(found==null || (existing!=null && found.mode!=existing.mode)){
            reason="请输入单个有效书源，保留原来的书源类型"
            return null
        }
        return if(existing==null)found else ReadingSource(found.raw.put("pulseId",existing.id))
    }
    if (existing == null)
        ChoiceRow(listOf("OPDS 书库", "导入 JSON", "自建规则"), mode) {
            mode = it
            reason = ""
        }
    else if (existing.mode == "legado")
        ChoiceRow(listOf("规则字段", "原始 JSON"), if (mode == 1) 1 else 0) {pick ->
            reason=""
            if(pick==1 && mode!=1) {
                keys["json"]=current().raw.toString(2)
                mode=1
            }else if(pick==0 && mode==1)rawSite()?.let {s->
                keys.putAll(SourceForm.fields(s))
                seed=s;comic=s.comic;mode=2
            }
        }
    Row(Modifier.horizontalScroll(rememberScrollState())){
        TextButton({help=true}){Text("编辑帮助")}
        if(existing!=null) TextButton({
            val copy=(if(mode==1)rawSite() else current())?.raw?.toString()
            if(copy!=null && copy.toByteArray().size>128*1024)reason="完整规则过大，请保存到本机后使用文件备份"
            else clipboard=copy
        }){Text("复制完整规则")}
    }
    if(help) SourceEditorHelp {help=false}
    clipboard?.let {copy->SourceCopy(copy){clipboard=null}}
    if(reason.isNotBlank())Notice(reason,true)
    @Composable
    fun field(id: String, title: String, hint: String = "", lines: Int = 1) {
        var focused by remember(id){mutableStateOf(false)}
        val raw=keys[id].orEmpty()
        OutlinedTextField(
            raw,
            { if(it.length>(if (id == "json") 1000000 else 12000))
                reason=if(id=="json")"超过粘贴上限，未截断写入。可从文件导入最多 16 MB。" else "字段过长，原内容未截断"
              else { keys[id]=it;reason="" } },
            Modifier.fillMaxWidth().onFocusChanged {focused=it.isFocused},
            singleLine = lines == 1,
            minLines = lines,
            maxLines = if (lines == 1) 1 else 12,
            shape = RoundedCornerShape(16.dp),
            label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            placeholder = { Text(hint, fontSize = 14.sp) },
        )
        if(focused && id!="json" && raw.length<500){
            val choices=remember(id,hint,raw){SourceForm.suggestions(id,raw,hint)}
            if(choices.isNotEmpty()) LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                items(choices){next->
                    val tail=next.removePrefix(raw)
                    SuggestionChip(onClick={keys[id]=next},label={Text(if(tail.length>45)tail.takeLast(45) else tail)})
                }
            }
        }
    }
    fun build() {
        val name = keys["name"].orEmpty().trim()
        val url = keys["url"].orEmpty().trim()
        if (mode == 1) {
            val raw = keys["json"].orEmpty().trim()
            if (existing == null) parse(raw)
            else rawSite()?.let(save)
            return
        }
        if (
            name.isEmpty() ||
                Uri.parse(url).host.isNullOrBlank() ||
                Uri.parse(url).scheme !in setOf("http", "https") ||
                Uri.parse(url).userInfo != null
        ) {
            reason = "请填写名称及完整的 HTTP 或 HTTPS 地址，地址内不要放账号密码"
            return
        }
        val site=current()
        if (site.structuralProblem.isNotBlank() && existing == null &&
            ReadingStep.SEARCH.problem(site).isNotBlank() && ReadingStep.DISCOVER.problem(site).isNotBlank()) reason = site.structuralProblem else save(site)
    }
    Column(
        Modifier.weight(1f)
            .verticalScroll(rememberScrollState())
            .padding(top = 4.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (mode == 1) {
            Small("支持阅读书源对象、数组和订阅地址。导入后可逐个授权隔离脚本。", lines = 4)
            field("json", if (existing == null) "粘贴书源 JSON 或订阅地址" else "书源 JSON", lines = 7)
        } else {
            field("name", "书源名称")
            field(
                "url",
                if (mode == 0) "OPDS 目录地址" else "网站首页",
                if (mode == 0) "https://books.example.org/opds" else "https://books.example.org",
            )
            if (keys["url"].orEmpty().startsWith("http://"))
                Small("此地址使用明文 HTTP，只建议连接自己可信的局域网服务。", Copper, lines = 3)
            field("group", "分组 · 可选")
            field(
                "search",
                if (mode == 0) "可选搜索模板 · {{key}}" else "搜索地址 · {{key}} 和 {{page}}",
                "/search?q={{key}}&page={{page}}",
            )
            if (mode == 0)
                Small(
                    "支持 OPDS 1.x XML 和 2.0 JSON。没有搜索链接时可填搜索模板。保存后点「账号」配置 HTTPS Basic 登录。仅支持无 DRM 的图书。",
                    lines = 4,
                )
            else {
                ChoiceRow(listOf("文字小说", "图片漫画"), if (comic) 1 else 0) { comic = it == 1 }
                field("login","站内登录页 · 可选","/login")
                field("discover","发现分类 · 可选","连载::/list",2)
                Section("搜索结果")
                Small("支持 CSS、常见阅读选择器、XPath 和简单 JSON 路径。@text 取文字，@href 取地址。", lines = 3)
                field("search.bookList", "书籍列表", ".book")
                field("search.name", "书名", "a@text")
                field("search.author", "作者 · 可选", ".author@text")
                field("search.bookUrl", "详情地址", "a@href")
                field("search.coverUrl", "封面 · 可选", "img@src")
                field("search.intro", "简介 · 可选", ".intro@text")
                field("search.lastChapter", "最新章节 · 可选", ".latest@text")
                field("search.wordCount","字数 · 可选",".words@text")
                Section("详情页")
                field("info.init","根节点 · 可选",".info")
                field("info.name","书名 · 可选","h1@text")
                field("info.author","作者 · 可选",".author@text")
                field("info.coverUrl","封面 · 可选","img@src")
                field("info.intro","简介 · 可选",".intro@text")
                field("info.lastChapter","最新章节 · 可选",".latest@text")
                field("info.wordCount","字数 · 可选",".words@text")
                Section("章节目录")
                field("info.tocUrl", "目录地址 · 详情页含目录则留空", ".toc@href")
                field("toc.chapterList", "章节列表", "#chapters a")
                field("toc.chapterName", "章节名", "text")
                field("toc.chapterUrl", "章节地址", "href")
                field("toc.nextTocUrl", "下一页目录 · 可选", "a.next@href")
                Section("正文")
                field(
                    "body.content",
                    if (comic) "漫画图片" else "正文",
                    if (comic) ".page img@src" else "#chapter p@text",
                )
                field("body.nextContentUrl", "下一页正文 · 可选", "a.next@href")
                field("body.replaceRegex", "清理规则 · 可选", "##表达式##替换内容")
            }
        }
        Button(onClick = ::build, modifier = Modifier.fillMaxWidth()) {
            Text(if (mode == 1 && existing == null) "检查并选择" else "保存书源")
        }
    }
}

@Composable
internal fun ColumnScope.ImportSources(
    document: RuleDocument,
    confirm: (List<ReadingSource>) -> Unit,
) {
    val list = remember(document) { document.items.mapNotNull { it.site } }
    var picks by
        remember(list) {
            mutableStateOf(list.filter { it.participation(null)==Participation.READY || it.participation(null)==Participation.DISCOVER }.map { it.id }.toSet())
        }
    var query by remember { mutableStateOf("") }
    val filtered = matchingSources(list,query)
    OutlinedTextField(
        query,
        { query = it },
        Modifier.fillMaxWidth(),
        placeholder = { Text("筛选名称、分组、域名") },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
    )
    ImportMeter(document, filtered.size, picks.size)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
            TextButton(onClick = { picks = picks + filtered.map { it.id } }) { Text("全选当前") }
            TextButton(onClick = {
                val ids = filtered.map { it.id }.toSet()
                picks = (picks - ids) + (ids - picks)
            }) { Text("反选") }
            TextButton(onClick = { picks = emptySet() }) { Text("清空") }
            TextButton(onClick = {
                picks = filtered.filter { it.participation(null)==Participation.READY }.map { it.id }.toSet()
            }) { Text("仅兼容项") }
        }
        Button(onClick = { confirm(list.filter { it.id in picks }) }, enabled = picks.isNotEmpty()) {
            Text("导入 " + picks.size)
        }
    }
    LazyColumn(Modifier.weight(1f)) {
        item { Small("相同地址会更新。导入只保存规则，不代表同意脚本运行。", lines = 3) }
        if (filtered.isEmpty()) item { Notice("没有匹配的书源") }
        items(filtered, key = { it.id }) { s ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable { picks = if (s.id in picks) picks - s.id else picks + s.id }
                    .padding(vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    s.id in picks,
                    onCheckedChange = { picks = if (it) picks + s.id else picks - s.id },
                )
                Column(Modifier.weight(1f)) {
                    Strong(s.name)
                    Small(s.kind + " · " + s.host + " " + s.group)
                    if (s.problem.isNotBlank()) Small(s.problem, Copper)
                }
            }
        }
    }
}
