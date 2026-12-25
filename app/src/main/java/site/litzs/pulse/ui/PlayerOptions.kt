package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import site.litzs.pulse.data.Track

/** All three rooms share one bottom sheet. Its secondary pages scroll independently. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerOptions(
    track: Track, close: () -> Unit, favorite: @Composable () -> Unit,
    section: String? = null, back: (() -> Unit)? = null,
    note: String? = null, onRetry: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val textScale = LocalDensity.current.fontScale
    val screenHeight = LocalWindowInfo.current.containerSize.height
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), containerColor = Paper,
        scrimColor = Navy.copy(alpha = .34f),
        dragHandle = { Box(Modifier.padding(vertical = 10.dp).size(36.dp, 4.dp).background(Cloud, CircleShape)) },
    ) {
        val density = LocalDensity.current
        val panelDensity = remember(density, textScale) {
            if (density.fontScale == textScale) density else Density(density.density, textScale)
        }
        CompositionLocalProvider(LocalDensity provides panelDensity) {
            val optionsReturn = rememberLocalReturn(back != null, section ?: Unit) { back?.invoke() }
            val height = with(density) { screenHeight.toDp() }
            val limit = when {
                height <= 0.dp -> Dp.Unspecified
                height < 500.dp -> height
                else -> height * .82f
            }
            Column(Modifier.fillMaxWidth().heightIn(max = limit).localReturn(optionsReturn).testTag("player-actions")
                .padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (section == null) {
                        Cover(track, 46.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Strong(track.name, 17)
                            Small(track.artist.ifBlank { track.provider }, lines = 1)
                        }
                        favorite()
                    } else {
                        IconButton(onClick = back ?: close) { Glyph(Mark.BACK, Tide, 21.dp, "返回上一级") }
                        Strong(section, 18, modifier = Modifier.weight(1f))
                    }
                    IconButton(onClick = close) {
                        Box(Modifier.size(32.dp).background(Panel, CircleShape), contentAlignment = Alignment.Center) {
                            Glyph(Mark.CLOSE, Quiet, 18.dp, "收起选项")
                        }
                    }
                }
                if (!note.isNullOrBlank()) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("player-favorite-note"),
                        verticalAlignment = Alignment.CenterVertically) {
                        Small(note, Quiet, Modifier.weight(1f), lines = 4)
                        if (onRetry != null) TextButton(onClick = onRetry) { Text("重试") }
                    }
                }
                key(section) {
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        content()
                    }
                }
            }
        }
    }
}

@Composable
internal fun OptionGroup(color: Color = Panel, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(color).padding(vertical = 3.dp),
        content = content)
}

@Composable
internal fun PlayerOption(
    icon: Mark, title: String, enabled: Boolean = true, selected: Boolean? = null, danger: Boolean = false,
    onClick: () -> Unit,
) {
    val ink = when { danger -> Copper; !enabled -> Quiet; selected == true -> Tide; else -> Print }
    val choice = selected
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp)
        .then(if (choice != null) Modifier.semantics { this.selected = choice } else Modifier)
        .clickable(enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(icon, if (danger || !enabled) ink else Tide, 20.dp)
        Text(title, Modifier.weight(1f), color = ink, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 21.sp)
        if (selected == true) Glyph(Mark.DONE, Tide, 19.dp)
        else if (selected == null && enabled && !danger) Glyph(Mark.DOWN, Quiet, 16.dp, modifier = Modifier.rotate(-90f))
    }
}

@Composable
internal fun LyricShortcuts(
    timed: Boolean, singing: Boolean, mode: () -> Unit, adjust: () -> Unit, lines: () -> Unit,
) {
    val modeLabel = if (singing) "标准模式" else "跟唱"
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SoftSea)
        .testTag("lyric-shortcuts")) {
        val fits = with(LocalDensity.current) { 14.sp.toDp() * 5 + 12.dp <= maxWidth / 3 }
        if (!timed || !fits) {
            OptionGroup(SoftSea) {
                if (timed) {
                    PlayerOption(Mark.MUSIC, modeLabel, onClick = mode)
                    PlayerOption(Mark.CLOCK, "校准歌词", onClick = adjust)
                }
                PlayerOption(Mark.READ, "歌词与翻译", onClick = lines)
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                @Composable fun RowScope.LyricTool(icon: Mark, title: String, action: () -> Unit) {
                    Column(Modifier.weight(1f).clickable(role = Role.Button, onClick = action)
                        .padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Glyph(icon, Tide, 22.dp)
                        Text(title, Modifier.fillMaxWidth(), color = Print, fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
                    }
                }
                LyricTool(Mark.MUSIC, modeLabel, mode)
                VerticalDivider(Modifier.height(30.dp), color = Tide.copy(.16f))
                LyricTool(Mark.CLOCK, "校准歌词", adjust)
                VerticalDivider(Modifier.height(30.dp), color = Tide.copy(.16f))
                LyricTool(Mark.READ, "歌词与翻译", lines)
            }
        }
    }
}
