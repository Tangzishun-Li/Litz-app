package site.litzs.pulse.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*
import site.litzs.pulse.ui.theme.WenKai

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONObject

import androidx.compose.ui.text.font.FontFamily

@Composable
internal fun PreviewToolbar(r:ReadingSession) {
    if(r.previewing) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).background(SoftSea,RoundedCornerShape(16.dp))
            .padding(horizontal=9.dp),verticalAlignment=Alignment.CenterVertically) {
            TextButton({r.inspecting=true}) {Text("整页预览")}
            TextButton({r.cancelPreview()}) {Text("放弃")}
            if(!r.individual)TextButton({r.acceptPreview(false)}) { Text("应用到同类书") }
            Button({r.acceptPreview(true)}) { Text("仅应用本书") }
        }
    } else {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BookSwitch("本书单独设置",r.individual,
                    if (r.individual) "关闭后恢复通用设置" else "开启后只对本书生效"){r.isolate(it)}
            }
            TextButton({r.preview()}) {Text("开始试调")}
        }
    }
}

@Composable
private fun LayoutCard(style:ReadingStyle,title:String,sub:String,choose:()->Unit){
    val stock=style.stock
    Row(Modifier.fillMaxWidth().clip(Corners).background(Panel).clickable(onClick=choose).padding(12.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)){
        Box(Modifier.width(76.dp).height(88.dp).background(stock.background,RoundedCornerShape(9.dp))
            .border(1.dp,Line,RoundedCornerShape(9.dp)),contentAlignment=Alignment.Center){
            Column(horizontalAlignment=Alignment.CenterHorizontally){
                Text("山月",fontFamily=if(style.family in 0..1)WenKai else if(style.family==3)FontFamily.Serif else FontFamily.SansSerif,
                    fontWeight=if(style.bold || style.family==1)FontWeight.Bold else FontWeight.Normal,
                    color=stock.foreground,fontSize=(style.size/1.4f).coerceIn(16f,24f).sp,maxLines=1)
                Spacer(Modifier.height(7.dp))
                listOf(44,36,26).forEach {
                    Box(Modifier.width(it.dp).height(1.dp).background(stock.foreground.copy(alpha=.4f)))
                    Spacer(Modifier.height((style.line/40).dp))
                }
            }
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Strong(title,17,lines=2)
            Small(sub,lines=3)
        }
        Small("试用",Tide)
    }
}

@Composable
internal fun TypeDesk(r:ReadingSession) {
    val c=r.context
    val type=TypePresets.kind(r.book)
    var version by remember {mutableIntStateOf(0)}
    var copying by remember {mutableStateOf(false)}
    var removing by remember {mutableStateOf<TypePreset?>(null)}
    val saved=remember(version,type){TypePresets.all(c).filter {it.matches(r.book)}}
    fun preview(s:ReadingStyle){r.preview(s)}
    fun description(s:ReadingStyle):String=if(r.book.fixed){
        listOf(if(s.strip)"长条" else if(s.pair)"并排双页" else "单页",
            if(s.reverse)"从右到左" else "从左到右",listOf("整页","宽度","高度")[s.fit]).joinToString(" · ")
    }else {
        fonts[s.family]+" · "+s.size+" sp · "+s.line+"%\n"+s.stock.title+" · "+
            if(s.scrolling)"滚动" else if(s.vertical)"竖排" else "横向分页"
    }
    Section(type+"方案","另存当前设置"){copying=true}
    Small("选择一套方案后可去其他标签继续试调。关闭面板会放弃未应用的调整。方案不包含书名、正文替换或自选字体文件。",Tide,lines=5)
    if(r.previewing) {
        val s=r.style
        if(r.book.fixed)Notice(description(s)) else {
            Text("山窗临水，野渡无人。\n风吹书页，天色渐晚。",
                Modifier.fillMaxWidth().background(s.stock.background,Corners).padding(17.dp),
                color=s.stock.foreground,fontSize=s.size.sp,lineHeight=(s.size*s.line/100f).sp,
                fontFamily=if(s.family in 0..1)WenKai else if(s.family==3)FontFamily.Serif else FontFamily.SansSerif,
                letterSpacing=(s.spacing/25f).em,fontWeight=if(s.bold)FontWeight.Bold else FontWeight.Normal)
        }
    }
    saved.forEach {item->
        key(item.id) {
            LayoutCard(item.style,item.label,description(item.style)){preview(item.style)}
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End){
                TextButton({removing=item}){Text("删除方案",color=Copper)}
            }
        }
    }
    Section("内置方案")
    val presets=if(r.book.fixed)listOf(
        "整页阅读" to ReadingStyle(),
        "纵向连读" to ReadingStyle(strip=true,fit=1),
        "横屏对页" to ReadingStyle(pair=true,fit=0)
    )else listOf(
        "林间书页" to ReadingStyle(paper=1,line=175,side=21,size=21),
        "晨间通勤" to ReadingStyle(paper=2,size=18,margin=7,side=12,line=155,gap=28),
        "夜读大字" to ReadingStyle(paper=3,size=26,family=1,line=188,side=21)
    )
    presets.forEach {(name,item)->LayoutCard(item,name,description(item)){preview(item)}}
    if(copying){
        var name by remember {mutableStateOf("")}
        var error by remember {mutableStateOf("")}
        AlertDialog(onDismissRequest={copying=false},title={Text("另存为"+type+"方案")},text={
            Column {
                Small(description(r.style),lines=3)
                OutlinedTextField(name,{name=it.take(40);error=""},Modifier.fillMaxWidth(),singleLine=true,label={Text("方案名称")})
                if(error.isNotEmpty())Small(error,Copper,lines=3)
            }
        },confirmButton={TextButton({
            runCatching {TypePresets.copy(c,r.book,name,r.style)}.onSuccess {version++;copying=false}
                .onFailure {error=it.message.orEmpty()}
        },enabled=name.isNotBlank()){Text("保存副本")}},dismissButton={TextButton({copying=false}){Text("取消")}})
    }
    removing?.let {item->
        AlertDialog(onDismissRequest={removing=null},title={Text("删除「"+item.label+"」？")},
            text={Text("已应用的书籍样式不受影响。")},
            confirmButton={TextButton({TypePresets.remove(c,item.id);removing=null;version++}){Text("删除",color=Copper)}},
            dismissButton={TextButton({removing=null}){Text("取消")}})
    }
}
