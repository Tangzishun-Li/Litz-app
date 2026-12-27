package site.litzs.pulse.ui

import android.content.Context
import androidx.core.content.edit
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
import androidx.compose.ui.draw.clip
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
    Destination.INTERESTS->"收藏夹"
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
    // Older clients keep three slots. Bind the new order to that projection so
    // a layout edited on an older APK wins over an obsolete ring.
    const val RING = "dock_ring_v1"
    private val home = Destination.HOME
    private val settings = Destination.SETTINGS
    val standard = listOf(home) + defaults + listOf(settings, Destination.READ_YOU)
    private fun legacy(order: List<Destination>) =
        (order.filter { it in choices } + defaults).distinct().take(3).joinToString(",") { it.name }
    private fun valid(order: List<Destination>) =
        order.firstOrNull() == home && settings in order && order.size == order.distinct().size &&
            order.all { it == home || it == settings || it in choices }
    internal fun decodeRing(value: String?, record: String?): List<Destination>? {
        if (record == null || record.length > 512 || slots(value) == null ||
            record.substringBefore('|') != value) return null
        val order = record.substringAfter('|', "").split(',').map { name ->
            Destination.entries.find { it.name == name } ?: return null
        }
        return order.takeIf { valid(it) && legacy(it) == value }
    }
    fun restore(c: Context, value: String, record: String? = null) {
        val names = slots(value) ?: defaults.map { it.name }
        c.getSharedPreferences("sections_v3", 0).edit {
            putString("dock", names.joinToString(","))
            if (decodeRing(value, record) != null) putString(RING, record) else remove(RING)
        }
        Part.revision.update { it + 1 }
    }
    fun saved(c:Context) = parse(c.getSharedPreferences("sections_v3",0).getString("dock",null))
    fun order(c: Context): List<Destination> {
        val prefs = c.getSharedPreferences("sections_v3", 0)
        val value = prefs.getString("dock", null)
        decodeRing(value, prefs.getString(RING, null))?.let { return it }
        val old = parse(value)
        return if (old == defaults) standard else listOf(home) + old + settings
    }
    fun storeOrder(c: Context, order: List<Destination>) {
        require(valid(order))
        val value = legacy(order)
        restore(c, value, value + "|" + order.joinToString(",") { it.name })
    }
    fun visible(c: Context, active: Set<Part>) = order(c).filter { active.accessible(it) }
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
internal val LocalDock = staticCompositionLocalOf { ModuleLayout.standard }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DockSettings() {
    val ctx = LocalContext.current
    val active = LocalParts.current
    val revision by Part.revision.collectAsState()
    val order = remember(revision) { ModuleLayout.order(ctx) }
    var edit by remember(order) { mutableStateOf<Destination?>(null) }
    var adding by remember(order) { mutableStateOf(false) }
    val available = ModuleLayout.choices.filter { active.accessible(it) && it !in order }
    PanelBox(pad = 15) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Strong("底部导航", 17, modifier = Modifier.weight(1f))
            TextButton({ ModuleLayout.store(ctx, ModuleLayout.defaults) }) { Text("恢复默认") }
        }
        order.chunked(3).forEach { line ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (dest in line) {
                    val on = active.accessible(dest)
                    Column(Modifier.weight(1f).testTag("arrange-" + dest.name)
                        .clip(RoundedCornerShape(18.dp)).background(if (on) SoftSea else Paper)
                        .clickable(enabled = dest != Destination.HOME, onClickLabel = "调整" + dest.dockName) { edit = dest }
                        .padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Glyph(dest.dockMark, if (on) Tide else Quiet, 21.dp)
                        Strong(dest.dockName, 14)
                        if (!on) Small("已停用")
                    }
                }
                repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        if (available.isNotEmpty()) TextButton({ adding = true }, Modifier.fillMaxWidth().testTag("dock-add")) {
            Glyph(Mark.ADD, Tide, 18.dp)
            Text("添加入口")
        }
        val preset = ModuleLayout.readingAndMusic
        val chosen = order == listOf(Destination.HOME) + preset + Destination.SETTINGS
        val enabled = preset.all { active.accessible(it) }
        OutlinedButton(
            onClick = { ModuleLayout.store(ctx, preset) },
            modifier = Modifier.fillMaxWidth().testTag("dock-reader-preset"),
            enabled = enabled && !chosen,
        ) {
            Glyph(if (chosen) Mark.DONE else Mark.NOTE, if (enabled) Tide else Quiet, 19.dp)
            Spacer(Modifier.width(8.dp))
            Text(preset.joinToString(" · ") { it.dockName }, fontSize = 15.sp)
        }
        if (remember(revision) { ModuleLayout.temporarilyReplaced(ctx) }) {
            Small("此版本缺少收藏夹，编辑后将保存新排列。", Tide, lines = 2)
        }
    }
    if (adding || edit != null) ModalBottomSheet(onDismissRequest = { edit = null; adding = false }, containerColor = Paper) {
        val target = edit
        val index = target?.let { order.indexOf(it) } ?: -1
        fun save(next: List<Destination>) {
            ModuleLayout.storeOrder(ctx, next)
            edit = null
            adding = false
        }
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Strong(target?.dockName ?: "添加入口", 22) }
            if (target != null && index > 0) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        fun move(step: Int) = save(order.toMutableList().apply { add(index + step, removeAt(index)) })
                        TextButton({ move(-1) }, enabled = index > 1) { Text("前移") }
                        TextButton({ move(1) }, enabled = index < order.lastIndex) { Text("后移") }
                        if (target != Destination.SETTINGS) TextButton({ save(order - target) }) { Text("移出底栏") }
                    }
                }
            }
            if (target != Destination.SETTINGS) {
                if (target != null && available.isNotEmpty()) item { Strong("替换为", 16) }
                items(available) { dest ->
                    Shortcut(dest.dockMark, dest.part?.menuName ?: dest.title, "") {
                        save(if (target == null) order + dest else order.map { if (it == target) dest else it })
                    }
                }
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
    current: Destination, tabs: List<Destination>, slide: TabMotion, open: (Destination) -> Unit, rail: Boolean = false,
): Modifier {
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    val system = WindowInsets.systemGestures
    val changeTab by rememberUpdatedState(open)
    return pointerInput(current, tabs, slide, direction) {
        val home = tabs.indexOf(current)
        if (home < 0 || tabs.size < 2) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val edge = 28.dp.toPx()
            if (slide.preview != null || down.position.x < maxOf(edge, system.getLeft(this, direction).toFloat()) ||
                down.position.x > size.width - maxOf(edge, system.getRight(this, direction).toFloat())) return@awaitEachGesture
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, down.position)
            var sign = 0
            var target: Destination? = null
            val width = size.width.coerceAtLeast(1).toFloat() / if (rail) 5 else 1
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
                        target = tabs[ringStep(home, sign, direction == LayoutDirection.Rtl, tabs.size)]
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
