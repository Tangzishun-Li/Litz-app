package site.litzs.pulse.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.ShelfFilter
import site.litzs.pulse.reader.ShelfLogic

internal val shelfFilterSaver=listSaver<ShelfFilter,String>(
    save={listOf(it.state,it.kind,it.flag,it.tag,it.source)},
    restore={ShelfFilter(it[0],it[1],it[2],it[3],it[4])},
)

@Composable
internal fun ShelfFilters(
    books:List<Volume>,query:String,initial:ShelfFilter,close:()->Unit,apply:(ShelfFilter)->Unit,
) {
    var draft by rememberSaveable(stateSaver=shelfFilterSaver) { mutableStateOf(initial) }
    val options by produceState<Pair<List<String>,List<String>>?>(null,books) {
        value=withContext(Dispatchers.Default) {
            val tags=books.flatMap {ShelfFilter.tags(it)}.groupingBy {it}.eachCount()
            val sites=books.map {it.sourceName}.filter(String::isNotBlank).groupingBy {it}.eachCount()
            tags.keys.sortedByDescending {tags[it]} to sites.keys.sortedByDescending {sites[it]}
        }
    }
    val filter=draft
    val count by key(books,query,filter) {produceState<Int?>(null) {
        value=withContext(Dispatchers.Default) {ShelfLogic.search(books,query.trim(),filter).size}
    }}
    LibrarySheet("筛选书架",close,"仅在当前书组内筛选，保留已有的勾选") {
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(query.isNotBlank())item { Small("关键词  "+query,Tide) }
            item { FilterLine("阅读进度",ShelfFilter.states,draft.state) {draft=draft.copy(state=it)} }
            item { FilterLine("书籍类型",ShelfFilter.kinds,draft.kind) {draft=draft.copy(kind=it)} }
            item { FilterLine("书架标记",ShelfFilter.flags,draft.flag) {draft=draft.copy(flag=it)} }
            options?.let { (tags,sites)->
                if(tags.isNotEmpty() || draft.tag.isNotBlank())item {
                    FilterLine("标签",tags,draft.tag) {draft=draft.copy(tag=it)}
                }
                if(sites.isNotEmpty() || draft.source.isNotBlank())item {
                    FilterLine("书源",sites,draft.source) {draft=draft.copy(source=it)}
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
            TextButton({draft=ShelfFilter()},enabled=draft.active){ResetLabel()}
            Spacer(Modifier.weight(1f))
            Button({apply(draft)},enabled=count!=null){Text("查看 "+(count?:0)+" 本")}
        }
    }
}

@Composable
private fun FilterLine(title:String,values:List<String>,selected:String,select:(String)->Unit) {
    Column {
        Strong(title,16)
        LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            item { FilterChip(selected.isEmpty(),{select("")},label={Text("不限")}) }
            items(values,key={it}) { label ->
                val on=selected==label
                FilterChip(on,{select(if(on)"" else label)},label={
                    Strong(label,14,if(on)Tide else Print,Modifier.widthIn(max=200.dp))
                })
            }
        }
    }
}
