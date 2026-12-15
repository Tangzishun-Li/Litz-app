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
import site.litzs.pulse.reader.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import site.litzs.pulse.data.ReaderStore
import kotlin.math.roundToInt

@Composable
internal fun FolderManager(
    books: List<Volume>, groups: List<String>, create: Boolean, current: String,
    close: () -> Unit, authenticate:(()->Unit)->Unit, open: (String) -> Unit,
) {
    val c = LocalContext.current
    var editing by rememberSaveable { mutableStateOf<String?>(if (create) "" else null) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(current.takeIf { it in groups && !create }) }
    var query by rememberSaveable { mutableStateOf("") }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var error by remember { mutableStateOf("") }
    val folder = adding
    val revision by ReaderStore.rev.collectAsState()
    val byFolder=remember(books) { books.flatMap {v->v.groups.map { it to v }}.groupBy({it.first},{it.second}) }
    var options by remember {mutableStateOf<String?>(null)}
    val locked=remember(revision){ShelfFolders.confidential(c)}
    var destination by remember {mutableIntStateOf(-1)}
    val list=rememberLazyListState()
    fun back() {
        if (adding != null) {
            picked = emptySet()
            adding = null
            query = ""
        } else close()
    }
    LibrarySheet(if (folder == null) "藏书文件夹" else "加入「" + folder + "」", ::back) {
        if(error.isNotBlank())Notice(error,true)
        if (folder == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Small("可加入多个分组。拖动左侧图标调整顺序。", modifier = Modifier.weight(1f))
                TextButton({ editing = "" }) { Text("新建文件夹") }
            }
            LazyColumn(Modifier.weight(1f), state=list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (groups.isEmpty()) item { Notice("先建一个文件夹，再从藏书中挑选书籍。也可以在书架长按多选。") }
                itemsIndexed(groups,key={_,v->v}) { index,name ->
                val style=remember(revision,name){ShelfFolders.style(c,name)}
                    Column(Modifier.fillMaxWidth().clip(Corners).background(if(index==destination)SoftSea else Paper).padding(10.dp)) {
                        Row(Modifier.fillMaxWidth().clickable { open(name) }.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(41.dp).pointerInput(groups,index) {
                            var offset=0f
                            detectVerticalDragGestures(onDragStart={offset=0f;destination=index},
                                onDragEnd={
                                    if(destination in groups.indices && destination!=index)
                                        ShelfFolders.reorder(c,ShelfLogic.move(groups,index,destination))
                                    destination=-1
                                },onDragCancel={destination=-1}) { event,dy->
                                event.consume()
                                offset+=dy
                                val size=list.layoutInfo.visibleItemsInfo.firstOrNull {it.index==index}?.size ?: 1
                                destination=(index+(offset/size.coerceAtLeast(1)).roundToInt()).coerceIn(groups.indices)
                            }
                        },contentAlignment=Alignment.Center){Glyph(Mark.SORT,Tide,20.dp,"拖动调整 "+name)}
                            Column(Modifier.weight(1f)) {
                                Strong(name)
                                Small(listOfNotNull(""+byFolder[name].orEmpty().size+" 本",
                                if(name in locked)"私密" else if(!style.visible)"已隐藏" else null,
                                if(!style.watch)"暂停查更" else null).joinToString("  ·  "))
                            }
                            Glyph(Mark.NEXT, Quiet, 17.dp)
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TextButton({ adding = name }) { Text("添加书籍") }
                        TextButton({options=name}) {Text("分组设置")}
                            TextButton({ editing = name }) { Text("重命名") }
                            TextButton({ removing = name }) { Text("解散", color = Copper) }
                        }
                    }
                }
            }
        } else {
            val choices = remember(books, query, folder) {
                books.filter { folder !in it.groups && (it.title.contains(query,true) || it.author.contains(query,true)) }
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("筛选书名、作者") }, shape = RoundedCornerShape(15.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ picked = picked + choices.map { it.id } }) { Text("全选当前") }
                TextButton({ picked = emptySet() }) { Text("清空") }
                Spacer(Modifier.weight(1f))
                Button({
                    try {
                        ShelfFolders.assign(c, books.filter { it.id in picked },folder,Membership.ADD)
                        open(folder)
                    } catch(e:IllegalArgumentException){error=e.message.orEmpty()}
                },enabled = picked.isNotEmpty()) { Text("加入 " + picked.size + " 本") }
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
                            Small(listOf(book.author, book.groups.joinToString("、").ifBlank { "未归档" })
                                .filter { it.isNotBlank() }.joinToString("  ·  "))
                        }
                    }
                }
            }
        }
    }
    options?.let { group ->
        val existing=remember(group,revision){ShelfFolders.style(c,group)}
        var style by remember(group) {mutableStateOf(existing)}
        var privateGroup by remember(group){mutableStateOf(group in locked)}
        val members=byFolder[group].orEmpty()
        AlertDialog(onDismissRequest={options=null},title={Text(group)},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BookSwitch("在书架显示",style.visible,"隐藏只收起入口，不影响全部藏书。"){style=style.copy(visible=it)}
                BookSwitch("自动查更",style.watch,"多组归属时，任一组开启即可。单书关闭优先。"){style=style.copy(watch=it)}
                BookSwitch("私密分组",privateGroup,"需系统验证。组内图书只在私密书架显示，不参与之后的常规同步。"){privateGroup=it}
                Section("组内排序")
                ChoiceRow(listOf("跟随全局")+shelfSorts,style.sort+1){style=style.copy(sort=it-1)}
                if(style.sort>=0) BookSwitch("反向排列",style.reverse){style=style.copy(reverse=it)}
                Section("封面拼图的主封面")
                LazyRow(horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                    item {TextButton({style=style.copy(cover="")}){Text("自动")}}
                    items(members,key={it.id}) { v ->
                        Column(Modifier.width(76.dp).clickable {style=style.copy(cover=v.id)}) {
                            CoverBook(v,Modifier.size(60.dp,85.dp))
                            Small((if(style.cover==v.id)"已选 · " else "")+v.title,if(style.cover==v.id)Tide else Quiet,lines=2)
                        }
                    }
                }
            }
        },confirmButton={ TextButton({
            val apply:()->Unit={
                if(privateGroup!=(group in locked))ShelfFolders.privateGroup(c,group,privateGroup)
                ShelfFolders.customize(c,group,style)
                options=null
            }
            if(privateGroup!=(group in locked))authenticate(apply) else apply()
        }) {Text("保存")} },dismissButton={TextButton({options=null}){Text("取消")}})
    }
    editing?.let { old ->
        var value by rememberSaveable(old) { mutableStateOf(old) }
        val name = value.trim()
        val duplicate = name != old && (name in groups || name in locked)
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
            text = { Text("只解除这个分组关系，保留其他分组、进度、收藏和笔记。私密分组中的书会继续隐藏。") },
            confirmButton = { TextButton({
                ShelfFolders.move(c, byFolder[name].orEmpty(), "", name)
                removing = null
                open("")
            }) { Text("解散") } },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
