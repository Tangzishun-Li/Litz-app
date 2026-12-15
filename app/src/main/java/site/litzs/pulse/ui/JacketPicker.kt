package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import site.litzs.pulse.data.Volume
import site.litzs.pulse.reader.BookFiles

private val scenes=listOf("层峦","渡海","夜车","流沙","月林")
private val pigments=listOf("松青","靛蓝","陶红","暮紫","海雾")
private val colors=listOf(0xff42635a,0xff425d89,0xffaa604a,0xff735f80,0xff477180).map {Color(it)}

/** One preview and two independent selectors. No file write while exploring. */
@Composable
internal fun JacketPicker(v:Volume,photo:()->Unit,close:()->Unit) {
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    val generated=remember(v.id){ShelfLandscapes.automatic(v.id)}
    var pick by rememberSaveable(v.id) {mutableIntStateOf(v.plate.takeIf {it>=0}?:generated)}
    var saving by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf(false)}
    val mood=pick/5
    val palette=pick%5
    fun apply(id:Int) {
        if(saving)return
        saving=true
        scope.launch {
            try {
                BookFiles.chooseJacket(c,v,id)
                close()
            }catch(e:CancellationException){throw e}
            catch(_:Exception){error=true}
            finally {saving=false}
        }
    }
    LibrarySheet("设计书封",{if(!saving)close()},v.title) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(14.dp)) {
            PanelBox(color=SoftSea,pad=16) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(18.dp)) {
                    CoverBook(v.copy(plate=pick),Modifier.width(114.dp).aspectRatio(5f/7f))
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)){
                        Small("纸上风景  /  "+(pick+1).toString().padStart(2,'0'),Tide)
                        Strong(scenes[mood]+" · "+pigments[palette],18)
                        Small("只改变这本书的显示，原有图片与原书都会保留。",lines=4)
                        TextButton({close();photo()},enabled=!saving) {Text("从手机选图")}
                    }
                }
            }
            Strong("画面",17)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                scenes.forEachIndexed {i,label->
                    val active=mood==i
                    Column(Modifier.clip(RoundedCornerShape(10.dp))
                        .semantics {selected=active}
                        .clickable(enabled=!saving){pick=i*5+palette}
                        .padding(3.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                        JacketArt(i*5+palette,Modifier.size(58.dp,81.dp)
                            .border(if(active) 3.dp else 1.dp,if(active)Tide else Line,RoundedCornerShape(9.dp))
                            .clip(RoundedCornerShape(9.dp)))
                        Spacer(Modifier.height(6.dp))
                        Small(label,if(active)Tide else Quiet)
                    }
                }
            }
            Strong("纸色",17)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                pigments.forEachIndexed {i,label->
                    val active=palette==i
                    Row(Modifier.clip(CircleShape).background(colors[i]).semantics{selected=active}
                        .clickable(enabled=!saving){pick=mood*5+i}
                        .heightIn(min=46.dp).padding(horizontal=13.dp,vertical=7.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        if(active) {
                            Glyph(Mark.DONE,Color.White,15.dp)
                            Spacer(Modifier.width(5.dp))
                        }
                        Small(label,Color.White)
                    }
                }
            }
            if(error) Notice("未能更新封面，请检查书籍与本机可用空间。",true)
            Spacer(Modifier.height(3.dp))
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp),
            verticalAlignment=Alignment.CenterVertically){
            TextButton({apply(-1)},enabled=!saving) { Text(if(v.customCover)"用已有图片" else "使用默认") }
            Button({apply(pick)},Modifier.weight(1f),enabled=!saving){Text("应用书封")}
        }
    }
}
