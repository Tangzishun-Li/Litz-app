package site.litzs.pulse.beecount

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.ui.*
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal val beeIcons = listOf(Mark.NOTE, Mark.HEART, Mark.TRAFFIC, Mark.QUOTA, Mark.FOLDER, Mark.TARGET, Mark.CLOCK, Mark.DEVICE)
internal val beeColors = listOf(Navy, Copper, Lime, Tide, Plum, Quiet)
internal val beeSurfaces = listOf(Line, SoftOrange, SoftBlue, SoftSea, SoftPlum, Paper)
internal val beeClock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
internal val beeStamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@Composable
internal fun BeePlaces(local: Boolean, enabled: Boolean, switch: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
        .background(Panel, Corners).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf("本机记账", "BeeCount 云端").forEachIndexed { index, label ->
            val selected = (index == 0) == local
            BeeAction(label, Modifier.weight(1f), if (selected) Navy else Panel, if (selected) Foam else Print,
                enabled = enabled || selected, mark = if (index == 0) Mark.NOTE else Mark.CLOUD) {
                if (!selected && enabled) switch()
            }
        }
    }
}

@Composable
internal fun LocalField(
    label: String, value: String, modifier: Modifier = Modifier, limit: Int = 64,
    type: KeyboardType = KeyboardType.Text, enabled: Boolean = true, change: (String) -> Unit,
) {
    OutlinedTextField(
        value, { if (it.length <= limit) change(it) },
        modifier = modifier.fillMaxWidth(), singleLine = true, label = { Text(label) },
        shape = RoundedCornerShape(16.dp), enabled = enabled,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = type),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Print, unfocusedTextColor = Print, focusedBorderColor = Tide,
            unfocusedBorderColor = Quiet, focusedLabelColor = Tide, unfocusedLabelColor = Quiet,
            focusedContainerColor = Panel, unfocusedContainerColor = Panel, cursorColor = Tide,
        ),
    )
}

@Composable
internal fun LocalToggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(Corners).clickable(role = Role.Checkbox) { change(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, null, Modifier.padding(12.dp))
        Strong(label, 14, if (checked) Tide else Print, Modifier.weight(1f), lines = 3)
    }
}

@Composable
internal fun LocalChip(
    label: String, selected: Boolean = false, modifier: Modifier = Modifier, color: Int = 3,
    icon: Int? = null, enabled: Boolean = true, click: () -> Unit,
) {
    val ink = if (!enabled) Quiet else if (selected) Color.White else beeColors[color]
    Row(
        modifier.clip(RoundedCornerShape(16.dp))
            .background(if (!enabled) Paper else if (selected) beeColors[color] else beeSurfaces[color])
            .clickable(enabled = enabled, role = Role.Button, onClick = click).heightIn(min = 44.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Glyph(beeIcons[icon], ink, 17.dp)
        Strong(label, 14, ink, lines = 3)
    }
}

@Composable
internal fun LocalSection(label: String, link: String = "", enabled: Boolean = true, click: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 36.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Strong(label, 18, modifier = Modifier.weight(1f))
        if (link.isNotEmpty()) Row(
            Modifier.clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = click)
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Small(link, if (enabled) Lime else Quiet)
            Spacer(Modifier.width(4.dp))
            Glyph(Mark.NEXT, if (enabled) Lime else Quiet, 13.dp)
        }
    }
}

@Composable
internal fun LocalStrip(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp), content = content)
}

@Composable
internal fun <T> LocalGrid(items: List<T>, columns: Int = 3, cell: @Composable (T, Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val count = if (maxWidth < 320.dp) minOf(2, columns) else columns
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            items.chunked(count).forEach { cells ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    cells.forEach { cell(it, Modifier.weight(1f)) }
                    repeat(count - cells.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
internal fun LocalStyle(icon: Int?, color: Int, pickIcon: (Int) -> Unit = {}, pickColor: (Int) -> Unit) {
    if (icon != null) {
        Small("图标")
        LocalStrip {
            beeIcons.forEachIndexed { i, mark ->
                Tool(mark, "图标 ${i + 1}", if (icon == i) Color.White else Print,
                    if (icon == i) beeColors[color] else Paper) { pickIcon(i) }
            }
        }
    }
    Small("颜色")
    LocalStrip {
        beeColors.forEachIndexed { i, tint ->
            Box(Modifier.size(44.dp).clip(CircleShape).background(tint)
                .clickable(onClickLabel = "颜色 ${i + 1}") { pickColor(i) }, contentAlignment = Alignment.Center) {
                if (i == color) Glyph(Mark.DONE, Color.White, 22.dp)
            }
        }
    }
}

@Composable
internal fun LocalDay(label: String, value: LocalDate, modifier: Modifier = Modifier, pick: (LocalDate) -> Unit) {
    val context = LocalContext.current
    BeeAction("$label  $value", modifier, Paper, Print) {
        DatePickerDialog(context, { _, year, month, day ->
            if (year in 1900..2200) pick(LocalDate.of(year, month + 1, day))
        }, value.year, value.monthValue - 1, value.dayOfMonth).apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            show()
        }
    }
}

@Composable
internal fun LocalClock(time: LocalTime, modifier: Modifier = Modifier, pick: (LocalTime) -> Unit) {
    val context = LocalContext.current
    BeeAction(beeClock.format(time), modifier, Paper, Print, mark = Mark.CLOCK) {
        TimePickerDialog(context, { _, hour, minute -> pick(LocalTime.of(hour, minute)) },
            time.hour, time.minute, true).apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            show()
        }
    }
}

@Composable
internal fun LocalPair(label: String, value: String, tint: Color = Print, tap: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (tap != null) Modifier.clip(Corners).clickable(onClick = tap) else Modifier)
        .padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Small(label, Quiet, Modifier.weight(1f), lines = 3)
        Strong(value, 15, tint, lines = 3)
        if (tap != null) Glyph(Mark.NEXT, Quiet, 14.dp)
    }
}

@Composable
internal fun LocalCurrency(code: String, select: (String) -> Unit) {
    LocalField("币种代码", code, limit = 3, type = KeyboardType.Ascii) { select(it.uppercase()) }
    LocalStrip {
        listOf("CNY", "HKD", "USD", "EUR", "JPY", "KRW", "GBP").forEach {
            LocalChip(it, it == code) { select(it) }
        }
    }
}

@Composable
internal fun LocalPager(
    title: String, label: String = "", previous: () -> Unit, next: () -> Unit, focus: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tool(Mark.BACK, "上期", click = previous)
        Column(Modifier.weight(1f).clip(Corners).clickable(onClick = focus).padding(vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Strong(title, 16, lines = 2)
            if (label.isNotBlank()) Small(label, lines = 3)
        }
        Tool(Mark.NEXT, "下期", click = next)
    }
}
