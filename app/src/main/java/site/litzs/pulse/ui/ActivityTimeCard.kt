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
    PanelBox(Modifier.testTag("home-activity"), pad=16) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Row(Modifier.clip(RoundedCornerShape(12.dp)).testTag("activity-period")
                    .clickable(role=Role.Button, onClickLabel="切换时段") { choosingPeriod = true }
                    .heightIn(min=48.dp).padding(end=8.dp),
                    verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Strong(if (weekly) "近七天" else "今日时光", 18, modifier=Modifier.weight(1f, fill=false), lines=2)
                    Glyph(Mark.DOWN, Quiet, 17.dp)
                }
                DropdownMenu(expanded=choosingPeriod, onDismissRequest={ choosingPeriod=false }) {
                    listOf(false, true).forEach { option ->
                        DropdownMenuItem(text={
                            Strong(if(option) "近七天" else "今天",16,if(weekly==option) Tide else Print)
                        }, trailingIcon={ if(weekly==option) Glyph(Mark.DONE,Tide,20.dp,"已选择") },
                            modifier=Modifier.testTag(if(option) "activity-week" else "activity-today"),
                            onClick={ weekly=option; choosingPeriod=false })
                    }
                }
            }
            Row(Modifier.clip(RoundedCornerShape(16.dp)).heightIn(min=48.dp)
                .clickable(role=Role.Button) { expanded = true }.padding(start=10.dp),
                verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                Strong("查看统计", 15, Tide)
                Glyph(Mark.NEXT, Tide, 17.dp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            parts.forEach { part ->
                val reading=part==Part.READER
                val label=if(reading)"阅读" else "听歌"
                val tint=if(reading)Tide else Plum
                val values=data.getValue(part)
                val t=if(weekly)values.sum() else values.last()
                val hours=t/3600
                val time=when {
                    hours>0 -> hours.toString()+" 小时 "+(t/60%60)+" 分"
                    t in 1..59 -> "$t 秒"
                    else -> (t/60).toString()+" 分钟"
                }
                Column(Modifier.weight(1f).clip(RoundedCornerShape(17.dp))
                    .background(if(reading)SoftSea else SoftPlum).clickable {
                        open(if(reading)Destination.BOOKS else Destination.MUSIC)
                    }.padding(horizontal=13.dp,vertical=12.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Glyph(if(reading)Mark.READ else Mark.MUSIC,tint,17.dp)
                        Strong(label,14,tint,Modifier.weight(1f))
                        Glyph(Mark.NEXT,tint,13.dp)
                    }
                    Spacer(Modifier.height(5.dp))
                    Strong(time,if(hours>0)17 else 22,lines=2)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth().height(28.dp).semantics {
                        contentDescription=label+"近七天，从六天前到今天，"+values.joinToString("、") { "$it 秒" }
                    },verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        values.forEachIndexed { index, seconds ->
                            val value by animateFloatAsState(seconds.toFloat()/scale,label="weekly usage")
                            Box(Modifier.weight(1f).height((3+value*25).dp)
                                .background(tint.copy(alpha=if(seconds==0L).14f else if(index==6||weekly).94f else .45f),
                                    RoundedCornerShape(5.dp)))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween) {
                        Small("${weekStart.monthValue}/${weekStart.dayOfMonth}",tint)
                        Small("今天",tint)
                    }
                }
            }
        }
    }
}
