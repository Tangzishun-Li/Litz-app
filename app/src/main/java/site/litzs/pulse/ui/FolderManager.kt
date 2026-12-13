package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.ShelfFolders

@Composable
internal fun FolderManager(
    books: List<Volume>, groups: List<String>, create: Boolean, current: String,
    close: () -> Unit, open: (String) -> Unit,
) {
    val c = LocalContext.current
    var editing by rememberSaveable { mutableStateOf<String?>(if (create) "" else null) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(current.takeIf { it in groups && !create }) }
    var query by rememberSaveable { mutableStateOf("") }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    val folder = adding
    val byFolder = remember(books) { books.groupBy { it.shelf } }
    fun back() {
        if (adding != null) {
            picked = emptySet()
            adding = null
            query = ""
        } else close()
    }
    LibrarySheet(if (folder == null) "藏书文件夹" else "移入「" + folder + "」", ::back) {
        if (folder == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Small("每本书归入一个文件夹，原有分组已保留。", modifier = Modifier.weight(1f))
                TextButton({ editing = "" }) { Text("新建文件夹") }
            }
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (groups.isEmpty()) item { Notice("先建一个文件夹，再从藏书中挑选书籍。也可以在书架长按多选。") }
                items(groups, key = { it }) { name ->
                    Column(Modifier.fillMaxWidth().clip(Corners).background(Paper).padding(10.dp)) {
                        Row(Modifier.fillMaxWidth().clickable { open(name) }.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Glyph(Mark.FOLDER, Tide)
                            Column(Modifier.weight(1f)) {
                                Strong(name)
                                Small(byFolder[name].orEmpty().size.toString() + " 本")
                            }
                            Glyph(Mark.NEXT, Quiet, 17.dp)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TextButton({ adding = name }) { Text("添加书籍") }
                            TextButton({ editing = name }) { Text("重命名") }
                            TextButton({ removing = name }) { Text("解散", color = Copper) }
                        }
                    }
                }
            }
        } else {
            val choices = remember(books, query, folder) {
                books.filter { it.shelf != folder && (it.title.contains(query,true) || it.author.contains(query,true)) }
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("筛选书名、作者") }, shape = RoundedCornerShape(15.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ picked = picked + choices.map { it.id } }) { Text("全选当前") }
                TextButton({ picked = emptySet() }) { Text("清空") }
                Spacer(Modifier.weight(1f))
                Button({
                    ShelfFolders.move(c, books.filter { it.id in picked }, folder)
                    open(folder)
                },enabled = picked.isNotEmpty()) { Text("移入 " + picked.size + " 本") }
            }
            LazyColumn(Modifier.weight(1f)) {
                if (choices.isEmpty()) item { Small("没有其他符合条件的藏书") }
                items(choices,key = { it.id }) { book ->
                    val on = book.id in picked
                    Row(Modifier.fillMaxWidth().clickable {
                        picked = if (on) picked - book.id else picked + book.id
                    }.padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(on, null, Modifier.padding(10.dp))
                        Column(Modifier.weight(1f)) {
                            Strong(book.title)
                            Small(listOf(book.author, book.shelf.ifBlank { "未归档" }).filter { it.isNotBlank() }.joinToString("  ·  "))
                        }
                    }
                }
            }
        }
    }
    editing?.let { old ->
        var value by rememberSaveable(old) { mutableStateOf(old) }
        val name = value.trim()
        val duplicate = name != old && name in groups
        AlertDialog(onDismissRequest = { editing = null }, title = { Text(if (old.isEmpty()) "新建文件夹" else "重命名") },
            text = {
                OutlinedTextField(value, { value = it.take(40) }, singleLine = true, isError = duplicate,
                    label = { Text(if (duplicate) "文件夹已存在" else "文件夹名称") })
            },
            confirmButton = {
                TextButton({
                    ShelfFolders.move(c, if (old.isBlank()) emptyList() else byFolder[old].orEmpty(), name, old)
                    editing = null
                    open(name)
                }, enabled = name.isNotBlank() && name != old && !duplicate) { Text("保存") }
            }, dismissButton = { TextButton({ editing = null }) { Text("取消") } })
    }
    removing?.let { name ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("解散「" + name + "」？") },
            text = { Text("书籍会移到未归档，保留阅读进度、收藏和笔记。") },
            confirmButton = { TextButton({
                ShelfFolders.move(c, byFolder[name].orEmpty(), "", name)
                removing = null
                open("")
            }) { Text("解散") } },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
