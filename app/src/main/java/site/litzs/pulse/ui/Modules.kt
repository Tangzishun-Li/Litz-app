package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import site.litzs.pulse.data.*

/** Entrypoints are stable enum names. Titles, placement and visibility are not storage keys. */
internal val Part.landing: Destination get()=when(this){
    Part.AI->Destination.AI
    Part.TRAFFIC->Destination.TRAFFIC
    Part.MUSIC->Destination.MUSIC
    Part.READER->Destination.BOOKS
    Part.DEVICES->Destination.DEVICES
    Part.TOOLS->Destination.TOOLS
    Part.RSS->Destination.RSS
    Part.BLOG->Destination.BLOG
    Part.INTERESTS->Destination.INTERESTS
    Part.READ_YOU->Destination.READ_YOU
}
internal val Destination.dockName: String get()=when(this){
    Destination.MUSIC->"音乐"
    Destination.BOOKS->"阅读"
    Destination.TRAFFIC->"节点"
    Destination.TOOLS->"电脑"
    Destination.RSS->"RSS"
    Destination.READ_YOU->"RSS 阅读"
    Destination.AI->"AI"
    Destination.BLOG->"博客"
    Destination.INTERESTS->"兴趣"
    else->title
}
internal val Destination.dockMark: Mark get()=when(this){
    Destination.HOME->Mark.GRID
    Destination.LIBRARY->Mark.LIBRARY
    Destination.WIDGETS->Mark.WIDGET
    else->part?.mark?:Mark.SETTINGS
}

internal object ModuleLayout {
    val defaults = listOf(Destination.BOOKS,Destination.LIBRARY,Destination.MUSIC)
    val choices = listOf(Destination.LIBRARY, Destination.WIDGETS) + Part.entries.map { it.landing }
    // Sibling APKs share preferences. A temporarily absent module must not reset the
    // two unrelated slots or overwrite the original layout during settings recovery.
    private fun slots(value: String?): List<String>? {
        if (value == null || value.length > 120) return null
        return value.split(',').takeIf { names ->
            names.size == 3 && names.distinct().size == 3 &&
                names.all { name -> name == "INTERESTS" || choices.any { it.name == name } }
        }
    }
    fun parse(value:String?):List<Destination> {
        val names = slots(value) ?: return defaults
        return names.map { name ->
            choices.find { it.name == name } ?: defaults.first { it.name !in names }
        }
    }
    fun temporarilyReplaced(c: Context): Boolean {
        val names = slots(c.getSharedPreferences("sections_v3",0).getString("dock",null)) ?: return false
        return names.any { name -> choices.none { it.name == name } }
    }
    fun restore(c: Context, value: String) {
        val names = slots(value) ?: defaults.map { it.name }
        c.getSharedPreferences("sections_v3",0).edit().putString("dock", names.joinToString(",")).apply()
        Part.revision.update { it + 1 }
    }
    fun saved(c:Context) = parse(c.getSharedPreferences("sections_v3",0).getString("dock",null))
    fun visible(c:Context,active:Set<Part>):List<Destination> {
        val middle=saved(c).filter{ active.accessible(it) }
        return listOf(Destination.HOME)+middle+Destination.SETTINGS
    }
    fun change(previous:List<Destination>,slot:Int,dest:Destination):List<Destination>{
        require(dest in choices && slot in 0..2)
        return previous.toMutableList().apply {
            val old=indexOf(dest)
            if(old>=0) this[old]=this[slot]
            this[slot]=dest
        }
    }
    fun store(c:Context,tabs:List<Destination>){
        require(tabs.size==3 && tabs.distinct().size==3 && tabs.all{ it in choices })
        restore(c, tabs.joinToString(","){it.name})
    }
}
internal val LocalDock=staticCompositionLocalOf { listOf(Destination.HOME)+ModuleLayout.defaults+Destination.SETTINGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DockSettings() {
    val ctx=LocalContext.current
    val active=LocalParts.current
    val current=LocalDock.current
    val revision by Part.revision.collectAsState()
    val saved=remember(current,active,revision){ModuleLayout.saved(ctx)}
    var slot by remember{ mutableIntStateOf(-1) }
    PanelBox(pad=15) {
        Row(verticalAlignment=Alignment.CenterVertically){
            Strong("底部导航",17,modifier=Modifier.weight(1f))
            TextButton(onClick={ModuleLayout.store(ctx,ModuleLayout.defaults)}){Text("恢复默认")}
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            saved.forEachIndexed { i,dest->
                Column(Modifier.weight(1f).background(if(dest in current) SoftSea else Paper,RoundedCornerShape(18.dp))
                    .clickable{slot=i}.padding(vertical=14.dp),horizontalAlignment=Alignment.CenterHorizontally){
                    Glyph(dest.dockMark, if(dest in current)Tide else Quiet,23.dp)
                    Strong(dest.dockName,14)
                    Small(if(dest in current)"更换" else "已停用")
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        if (remember(revision, saved) { ModuleLayout.temporarilyReplaced(ctx) }) {
            Small("这个预览包暂时用其他入口代替兴趣馆。切回后会恢复原排列，编辑底栏会保存新排列。", Tide, lines = 4)
        } else Small("点选位置更换或交换顺序。移走收藏馆后，可从工作台顶部打开。关闭模块会保留它的位置。",lines=4)
    }
    if(slot>=0)ModalBottomSheet(onDismissRequest={slot=-1},containerColor=Paper) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            item{Strong("固定在第 "+(slot+2)+" 个位置",22)}
            items(ModuleLayout.choices.filter { active.accessible(it) }){ dest->
                val occupied=saved.indexOf(dest)
                Shortcut(dest.dockMark,dest.part?.menuName?:dest.title,
                    when(occupied){ -1->"固定到底部"; slot->"当前位置"; else->"与第 "+(occupied+2)+" 个位置交换"},
                    if(occupied==slot)Tide else Lime, if(occupied==slot)SoftSea else SoftBlue
                ){ ModuleLayout.store(ctx,ModuleLayout.change(saved,slot,dest));slot=-1 }
            }
        }
    }
}

/** Keep Android edge-back intact. The inner horizontal components receive gestures first. */
@Stable internal class TabMotion(private val scope:CoroutineScope) {
    var preview by mutableStateOf<Destination?>(null)
        private set
    var distance by mutableFloatStateOf(0f)
        private set
    var side by mutableIntStateOf(1)
        private set
    private var motion:Job?=null
    val moving get()=motion?.isActive==true
    fun drag(target:Destination,sign:Int,value:Float){
        if(moving)return
        side=sign
        preview=target
        distance=value.coerceIn(0f,1f)
    }
    fun finish(commit:Boolean,open:(Destination)->Unit){
        val next=preview?:return
        if(moving)return
        motion=scope.launch {
            try{
                val to=if(commit)1f else 0f
                animate(distance,to,animationSpec=tween((90+190*abs(distance-to)).roundToInt())){v,_->distance=v}
                if(commit)open(next)
            } finally{preview=null;distance=0f}
        }
    }
    fun reset(){motion?.cancel();motion=null;preview=null;distance=0f}
}

internal fun Modifier.tabMotion(current: Destination,tabs:List<Destination>,slide:TabMotion,
    open:(Destination)->Unit):Modifier = pointerInput(current,tabs,slide){
    val home=tabs.indexOf(current)
    if(home<0)return@pointerInput
    awaitEachGesture {
        val down=awaitFirstDown(requireUnconsumed=false)
        val edge=28.dp.toPx()
        if(slide.moving||down.position.x<edge||down.position.x>size.width-edge)return@awaitEachGesture
        val velocity=VelocityTracker()
        velocity.addPosition(down.uptimeMillis,down.position)
        var owned=false
        var sign=0
        val w=size.width.coerceAtLeast(1).toFloat()
        while(true) {
            val event=awaitPointerEvent(PointerEventPass.Main)
            val change=event.changes.firstOrNull{it.id==down.id}
            if(change==null||event.changes.size>1||change.isConsumed){
                if(owned)slide.finish(false,open)
                break
            }
            velocity.addPosition(change.uptimeMillis,change.position)
            if(!change.pressed){
                if(owned){
                    val v=velocity.calculateVelocity().x*sign
                    slide.finish(v > 780.dp.toPx() || slide.distance>.24f && v> -650.dp.toPx(),open)
                    change.consume()
                }
                break
            }
            val diff=change.position-down.position
            if(!owned){
                if(abs(diff.y)>viewConfiguration.touchSlop && abs(diff.y)>=abs(diff.x)*.7f)break
                if(abs(diff.x)<viewConfiguration.touchSlop || abs(diff.x)<abs(diff.y)*1.35f)continue
                sign=if(diff.x<0) -1 else 1
                if(home-sign !in tabs.indices)break
                owned=true
            }
            change.consume()
            slide.drag(tabs[home-sign],sign,sign*diff.x/w)
        }
    }
}
