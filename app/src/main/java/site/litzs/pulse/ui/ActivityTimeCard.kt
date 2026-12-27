package site.litzs.pulse.ui

import android.content.SharedPreferences
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.*
import androidx.lifecycle.repeatOnLifecycle

@Composable
internal fun rememberCurrentDay(): java.time.LocalDate {
    var today by remember { mutableStateOf(java.time.LocalDate.now()) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                today = java.time.LocalDate.now()
                val next = today.plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                kotlinx.coroutines.delay((next - System.currentTimeMillis()).coerceIn(1_000L, 3_600_000L))
            }
        }
    }
    return today
}

@Composable
internal fun ActivityTimeCard(open: (Destination)->Unit) {
    val c=LocalContext.current
    val parts=LocalParts.current.filter { it==Part.MUSIC || it==Part.READER }.sortedBy { if(it==Part.READER)0 else 1 }
    if(parts.isEmpty()) return
    var weekly by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val today = rememberCurrentDay()
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(parts,c) {
        val stores=parts.map { if(it==Part.MUSIC) ActivityTime.music(c) else ReaderStore.prefs(c) }
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
            if(key==null || key.startsWith("day-") || key.startsWith("ms-")) tick++
        }
        stores.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        onDispose { stores.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) } }
    }
    val data=remember(parts,tick,today) { parts.associateWith { ActivityTime.seven(c,it,today) } }
    if (expanded) TimeLedger(parts.toSet(), tick, today) { expanded = false }
    val scale=data.values.maxOf { it.maxOrNull() ?: 0L }.coerceAtLeast(60)
    var choosingPeriod by remember { mutableStateOf(false) }
    val weekStart = today.minusDays(6)
    @Composable fun Period(modifier: Modifier) {
        Box(modifier) {
            Row(Modifier.clip(RoundedCornerShape(12.dp)).testTag("activity-period")
                .clickable(role = Role.Button, onClickLabel = "切换时段") { choosingPeriod = true }
                .heightIn(min = 48.dp).padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Strong(if (weekly) "近七天" else "今日时光", 14, modifier = Modifier.weight(1f, fill = false), lines = 2)
                Glyph(Mark.DOWN, Quiet, 14.dp)
            }
            DropdownMenu(expanded = choosingPeriod, onDismissRequest = { choosingPeriod = false }) {
                listOf(false, true).forEach { option ->
                    DropdownMenuItem(text = {
                        Strong(if (option) "近七天" else "今天", 16, if (weekly == option) Tide else Print)
                    }, trailingIcon = { if (weekly == option) Glyph(Mark.DONE, Tide, 20.dp, "已选择") },
                        modifier = Modifier.testTag(if (option) "activity-week" else "activity-today"),
                        onClick = { weekly = option; choosingPeriod = false })
                }
            }
        }
    }
    @Composable fun Statistics() {
        Row(Modifier.clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { expanded = true }
            .heightIn(min = 48.dp).padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Strong("查看统计", 13, Tide)
            Glyph(Mark.NEXT, Tide, 14.dp)
        }
    }
    @Composable fun RowScope.Times() {
        parts.forEach { part ->
            val reading = part == Part.READER
            val label = if (reading) "阅读" else "听歌"
            val tint = if (reading) Tide else Plum
            val values = data.getValue(part)
            val t = if (weekly) values.sum() else values.last()
            val time = when {
                t >= 3600 -> "${t / 3600}时${t / 60 % 60}分"
                t in 1..59 -> "$t 秒"
                else -> "${t / 60} 分钟"
            }
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button) { open(if (reading) Destination.BOOKS else Destination.MUSIC) }
                .heightIn(min = 52.dp).padding(horizontal = 5.dp),
                verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Strong(label, 12, tint)
                    Row(Modifier.weight(1f).height(14.dp).semantics {
                        contentDescription = label + "近七天，从" + weekStart + "到今天，" +
                            values.joinToString("、") { "$it 秒" }
                    }, verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                        values.forEachIndexed { index, seconds ->
                            val value by animateFloatAsState(seconds.toFloat() / scale, label = "weekly usage")
                            Box(Modifier.weight(1f).height((2 + value * 12).dp)
                                .background(tint.copy(alpha = if (seconds == 0L) .14f else if (index == 6 || weekly) .94f
                                    else .4f), RoundedCornerShape(2.dp)))
                        }
                    }
                }
                Strong(time, 13, lines = 2)
            }
        }
    }
    PanelBox(Modifier.testTag("home-activity"), pad = 5) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth / LocalDensity.current.fontScale < 300.dp) {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Period(Modifier.weight(1f))
                        Statistics()
                    }
                    Row(Modifier.fillMaxWidth()) { Times() }
                }
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Period(Modifier.width(88.dp))
                Times()
                Statistics()
            }
        }
    }
}
