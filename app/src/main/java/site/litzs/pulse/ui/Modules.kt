package site.litzs.pulse.ui

import android.content.Context
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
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
import androidx.compose.ui.platform.testTag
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
    Part.BEECOUNT->Destination.BEECOUNT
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
    Destination.BEECOUNT->"记账"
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
    val readingAndMusic = listOf(Destination.BOOKS, Destination.READ_YOU, Destination.MUSIC)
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
        val preset = ModuleLayout.readingAndMusic
        val missing = preset.filterNot { active.accessible(it) }
        OutlinedButton(
            onClick = { ModuleLayout.store(ctx, preset) },
            modifier = Modifier.fillMaxWidth().testTag("dock-reader-preset"),
            enabled = missing.isEmpty() && saved != preset,
        ) {
            Glyph(if (saved == preset) Mark.DONE else Mark.NOTE, if (missing.isEmpty()) Tide else Quiet, 19.dp)
            Spacer(Modifier.width(8.dp))
            Text(preset.joinToString(" · ") { it.dockName }, fontSize = 15.sp)
        }
        if (missing.isNotEmpty()) {
            Small("启用" + missing.joinToString("、") { it.dockName } + "后可使用这个组合。", lines = 2)
        }
        Spacer(Modifier.height(8.dp))
        if (remember(revision, saved) { ModuleLayout.temporarilyReplaced(ctx) }) {
            Small("这个预览包暂时用其他入口代替兴趣馆。切回后会恢复原排列，编辑底栏会保存新排列。", Tide, lines = 4)
        } else Small("点位置更换或交换顺序，点组合一次更换三项。收藏馆也可从工作台顶部打开。停用模块会保留位置。",lines=4)
    }
    if(slot>=0)ModalBottomSheet(onDismissRequest={slot=-1},containerColor=Paper) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(),contentPadding=PaddingValues(20.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
            item{Strong("固定在第 "+(slot+2)+" 个位置",22)}
            val ordered = (ModuleLayout.readingAndMusic + ModuleLayout.choices).distinct()
            items(ordered.filter { active.accessible(it) }){ dest->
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
    private var generation = 0L
    fun finish(commit: Boolean, open: (Destination) -> Unit, velocityDp: Float = 0f) {
        val next = preview ?: return
        if (moving) return
        val ticket = ++generation
        motion = scope.launch {
            try {
                val to = if (commit) 1f else 0f
                val start = distance
                val remaining = abs(start - to)
                if (remaining > 0f) {
                    val flick = if (commit) velocityDp else -velocityDp
                    val duration = (92 + 125 * remaining - (flick / 30f).coerceIn(0f, 50f)).roundToInt()
                    val easing = if (start == 0f) FastOutSlowInEasing else LinearOutSlowInEasing
                    animate(start, to, animationSpec = tween(duration, easing = easing)) { value, _ ->
                        if (ticket == generation) distance = value
                    }
                }
                if (ticket == generation && commit) open(next)
            } finally {
                if (ticket == generation) { preview = null; distance = 0f }
            }
        }
    }
    fun reset() {
        generation++
        motion?.cancel()
        motion = null
        preview = null
        distance = 0f
    }
}

@Composable
internal fun Modifier.tabMotion(
    current: Destination, tabs: List<Destination>, slide: TabMotion, open: (Destination) -> Unit,
): Modifier {
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    val system = WindowInsets.systemGestures
    val changeTab by rememberUpdatedState(open)
    return pointerInput(current, tabs, slide, direction) {
        val home = tabs.indexOf(current)
        if (home < 0) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val edge = 28.dp.toPx()
            if (slide.preview != null || down.position.x < maxOf(edge, system.getLeft(this, direction).toFloat()) ||
                down.position.x > size.width - maxOf(edge, system.getRight(this, direction).toFloat())) return@awaitEachGesture
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, down.position)
            var sign = 0
            var target: Destination? = null
            val width = size.width.coerceAtLeast(1).toFloat()
            try {
                while (true) {
                    // Main pass bubbles from child to parent. A pager, seek bar or carousel gets first refusal.
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    velocity.addPosition(change.uptimeMillis, change.position)
                    if (!change.pressed) {
                        if (target != null) {
                            val speed = velocity.calculateVelocity().x * sign / density
                            slide.finish(commitTab(slide.distance, speed), changeTab, speed)
                            change.consume()
                        }
                        break
                    }
                    val diff = change.position - down.position
                    if (target == null) {
                        val slop = viewConfiguration.touchSlop
                        if (abs(diff.y) > slop && abs(diff.y) >= abs(diff.x) * .7f) break
                        if (abs(diff.x) < slop || abs(diff.x) < abs(diff.y) * 1.35f) continue
                        if (slide.preview != null) break
                        sign = if (diff.x < 0) -1 else 1
                        val index = adjacentTab(home, sign, direction == LayoutDirection.Rtl)
                        target = tabs.getOrNull(index) ?: break
                    }
                    change.consume()
                    slide.drag(target, sign, sign * diff.x / width)
                }
            } finally {
                if (target != null && slide.preview == target && !slide.moving) slide.finish(false, changeTab)
            }
        }
    }
}
