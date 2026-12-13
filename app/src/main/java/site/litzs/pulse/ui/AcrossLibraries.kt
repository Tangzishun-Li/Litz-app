package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

internal data class Matches(val site: ReadingSource, val listing: Listing?, val error: String = "")

internal class AcrossLibraries {
    var choosing by mutableStateOf(true)
    var terms by mutableStateOf("")
    var sent by mutableStateOf("")
    var selected by mutableStateOf(emptySet<String>())
    var total by mutableIntStateOf(0)
    var filter by mutableStateOf("")
    val results = mutableStateListOf<Matches>()
    var selectedSite by mutableStateOf("")
    var running by mutableStateOf<Job?>(null)

    fun stop() {
        running?.cancel()
        running = null
    }

    fun start(c: Context, scope: CoroutineScope, sources: List<ReadingSource>) {
        val chosen = sources.filter { it.id in selected }
        val term = terms.trim()
        if (chosen.isEmpty() || term.isEmpty()) return
        stop()
        sent = term
        results.clear()
        selectedSite = ""
        total = chosen.size
        choosing = false
        running =
            scope.launch {
                try {
                    Catalog.federated(c, chosen, term) { site, listing, err ->
                        results.add(
                            Matches(site, listing, if (err != null) sourceError(err) else "")
                        )
                    }
                } finally {
                    if (running == coroutineContext.job) running = null
                }
            }
    }
}

@Composable
internal fun ColumnScope.SearchLibraries(
    state: AcrossLibraries,
    sources: List<ReadingSource>,
    onList: (Matches) -> Unit,
    onBook: (Matches, ShelfHit) -> Unit,
) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val available =
        remember(sources) { sources.filter { it.mode != "legado" || it.search.isNotBlank() } }
    fun start() {
        focus.clearFocus()
        state.start(c, scope, available)
    }
    if (state.choosing) {
        val filter = state.filter.trim()
        val shown = matchingSources(available,filter)
        OutlinedTextField(
            state.terms,
            { state.terms = it.take(120) },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("书名或作者") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { start() }),
            shape = RoundedCornerShape(17.dp),
        )
        Spacer(Modifier.height(8.dp))
        Small("仅查询选中的来源，最多同时连接三个。可按分组筛选后批量勾选。", lines = 3)
        OutlinedTextField(
            state.filter,
            { state.filter = it.take(90) },
            Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("筛选书源、类型或分组") },
            shape = RoundedCornerShape(17.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Small(
                "已选 " + state.selected.size + " / " + available.size,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { state.selected = state.selected + shown.map { it.id } }) {
                Text("选中筛选项")
            }
            TextButton(onClick = { state.selected = emptySet() }) { Text("清空") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.id }) { site ->
                val on = site.id in state.selected
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            state.selected =
                                if (on) state.selected - site.id else state.selected + site.id
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                ) {
                    Checkbox(on, null)
                    Column(Modifier.weight(1f)) {
                        Strong(site.name, 16, lines = 1)
                        Small(
                            listOf(site.kind, site.host, site.group)
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                            lines = 2,
                        )
                    }
                }
            }
        }
        Button(
            onClick = { start() },
            Modifier.fillMaxWidth(),
            enabled = state.terms.isNotBlank() && state.selected.isNotEmpty(),
        ) {
            Text("搜索已选书源")
        }
        Spacer(Modifier.height(15.dp))
        return
    }
    val all = state.results.toList()
    val active = state.running != null
    val selected = state.selectedSite
    val term=state.sent
    // Stable four-way ranking in a single pass. Conflate updates from concurrent searches so
    // slow devices can draw intermediate results without queuing every partial sort.
    val found by produceState<List<Pair<Matches,ShelfHit>>>(emptyList(),term,selected) {
        value=emptyList()
        snapshotFlow { state.results.toList() }.conflate().collect { ready ->
            value=withContext(Dispatchers.Default) {
                val ranks=List(4) { ArrayList<Pair<Matches,ShelfHit>>() }
                for (row in ready) {
                    if (selected.isNotEmpty() && row.site.id!=selected) continue
                    for (item in row.listing?.items.orEmpty()) {
                        val rank=when {
                            item.title.equals(term,true) -> 0
                            item.title.startsWith(term,true) -> 1
                            item.title.contains(term,true) -> 2
                            else -> 3
                        }
                        ranks[rank].add(row to item)
                    }
                }
                ranks.flatten()
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Strong(state.sent, 19, lines = 1)
            Small("书源 " + all.size + " / " + state.total + "    找到 " + found.size + " 条")
        }
        if (active) TextButton(onClick = { state.stop() }) { Text("停止") }
        TextButton(
            onClick = {
                state.stop()
                state.choosing = true
            }
        ) {
            Text("改选书源")
        }
    }
    if (active)
        LinearProgressIndicator(
            progress = { all.size.toFloat() / state.total.coerceAtLeast(1) },
            modifier = Modifier.fillMaxWidth(),
        )
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { FilterChip(selected.isEmpty(), { state.selectedSite = "" }, label = { Text("全部") }) }
        items(all, key = { it.site.id }) { row ->
            FilterChip(
                selected == row.site.id,
                { state.selectedSite = row.site.id },
                label = {
                    Text(
                        row.site.name.take(16) +
                            "  " +
                            (row.listing?.items?.size?.toString() ?: "异常")
                    )
                },
            )
        }
    }
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 19.dp)) {
        items(
            all.filter { it.error.isNotBlank() && (selected.isEmpty() || it.site.id == selected) }
        ) { row ->
            Small(
                row.site.name + "  ·  " + row.error,
                Copper,
                lines = 3,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        if (!active && found.isEmpty()) item { Notice("没有匹配的书籍。可修改书名或换一组书源。") }
        items(found) { (row, item) ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable {
                        state.stop()
                        if (item.sub) onList(row) else onBook(row, item)
                    }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BookLandscape(
                    item.title.hashCode(),
                    Modifier.size(46.dp, 64.dp).clip(RoundedCornerShape(7.dp)),
                )
                Column(Modifier.weight(1f)) {
                    Strong(item.title, 17, lines = 2)
                    if (item.author.isNotBlank()) Small(item.author, lines = 1)
                    if (item.latest.isNotBlank()) Small("最新 · " + item.latest, Tide, lines = 1)
                    Small(
                        row.site.name + "  ·  " + item.file.uppercase().ifBlank { row.site.kind },
                        Tide,
                        lines = 1,
                    )
                }
                if (!item.sub) Glyph(Mark.NEXT, Quiet, 16.dp)
            }
            HorizontalDivider(color = Line)
        }
        if (!active && all.any { it.listing != null }) item { Section("按来源浏览与翻页") }
        items(all.filter { !active && it.listing != null }) { row ->
            TextButton(onClick = { onList(row) }) {
                Text(row.site.name + "   " + row.listing!!.items.size + " 条")
            }
        }
    }
}
