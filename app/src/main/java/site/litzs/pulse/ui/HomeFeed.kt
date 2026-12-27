package site.litzs.pulse.ui

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun rememberHomeVisit(items: List<HomeUpdate>, onOpen: (HomeUpdateTarget) -> Unit): (HomeUpdate) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(items)
    val open by rememberUpdatedState(onOpen)
    var opening by remember { mutableStateOf<HomeUpdate?>(null) }
    return { item ->
        if (opening == null) {
            opening = item
            scope.launch {
                try {
                    if (homeUpdateAvailable(context, item) && item in latest) open(item.target)
                } finally {
                    opening = null
                }
            }
        }
    }
}

@Composable
internal fun DailyReading(
    items: List<HomeUpdate>, open: (Destination) -> Unit, visit: (HomeUpdate) -> Unit,
) {
    PanelBox(Modifier.testTag("home-daily"), pad = 0) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.weight(1f).testTag("home-open-READ_YOU").clip(Corners)
                .clickable(role = Role.Button) { open(Destination.READ_YOU) }
                .heightIn(min = 50.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Glyph(Mark.RSS, Tide, 22.dp)
                Strong("RSS 阅读", 18, Navy, lines = 2)
            }
            Row(Modifier.testTag("home-resume-READ_YOU").clip(CircleShape)
                .clickable(role = Role.Button) { open(Destination.RSS_RESUME) }
                .heightIn(min = 48.dp).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Strong("接着读", 15, Tide)
                Glyph(Mark.NEXT, Tide, 14.dp)
            }
        }
        val daily = items.filter { it.daily }
        for (item in daily) {
            val radar = item.kind == HomeUpdateKind.Radar
            Row(Modifier.fillMaxWidth().testTag(if (radar) "home-radar" else "home-digest")
                .clickable(role = Role.Button) { visit(item) }
                .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(37.dp).background(if (radar) Navy else SoftSea, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center) {
                    if (radar) Strong("GH", 13, Color.White) else Glyph(Mark.NOTE, Tide, 20.dp)
                }
                Strong(item.title, 16, modifier = Modifier.weight(1f), lines = 2)
            }
        }
        if (daily.isNotEmpty()) Spacer(Modifier.height(9.dp))
    }
}

@Composable
internal fun Following(items: List<HomeUpdate>, visit: (HomeUpdate) -> Unit) {
    val rows = remember(items) { followOrder(items) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val limit = 5
    PanelBox(Modifier.testTag("home-following"), pad = 0) {
        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(start = 16.dp, end = 10.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Strong("关注动态", 18, modifier = Modifier.weight(1f))
            if (rows.size > limit) {
                Row(Modifier.testTag("home-show-more").clip(CircleShape)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = 48.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Strong(if (expanded) "收起" else "更多", 15, Tide)
                }
            }
        }
        (if (expanded) rows else rows.take(limit)).forEach { item ->
            key(item.target) { UpdateStory(item) { visit(item) } }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun picture(item: HomeUpdate, avatar: Boolean, edge: Int): Bitmap? {
    val context = LocalContext.current
    val ref = if (avatar) item.avatar else item.thumbnail
    if (ref.isNullOrBlank()) return null
    // Drop the previous bitmap before loading a new source, including on a space change.
    return key(item.target, ref, avatar, edge) {
        val bitmap by produceState<Bitmap?>(null, item) {
            value = homeUpdateImage(context, item, edge, avatar)
        }
        bitmap
    }
}

@Composable
private fun Identity(item: HomeUpdate, small: Boolean) {
    val diameter = if (small) 19.dp else 48.dp
    val avatar = picture(item, true, with(LocalDensity.current) { diameter.roundToPx() })
    val colors = listOf(SoftSea to Tide, SoftBlue to Lime, SoftOrange to Copper, SoftPlum to Plum)
    val (paper, ink) = colors[Math.floorMod(item.source.hashCode(), colors.size)]
    Box(Modifier.size(diameter).clip(CircleShape).background(paper), contentAlignment = Alignment.Center) {
        if (avatar != null) Image(avatar.asImageBitmap(), null, Modifier.fillMaxSize().testTag("home-avatar"),
            contentScale = ContentScale.Crop)
        else if (item.kind == HomeUpdateKind.Repository) Strong("GH", 15, ink)
        else {
            val name = item.source.trim().ifBlank { "♪" }
            val initial = name.substring(0, name.offsetByCodePoints(0, 1)).uppercase()
            Text(initial, color = ink, fontSize = if (small) 10.sp else 20.sp, maxLines = 1,
                fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun UpdateStory(item: HomeUpdate, open: () -> Unit) {
    val label = when (item.kind) {
        HomeUpdateKind.Bilibili -> "哔哩哔哩"
        HomeUpdateKind.YouTube -> "YouTube"
        else -> "GitHub"
    }
    val cover = picture(item, false, with(LocalDensity.current) { 104.dp.roundToPx() })
    Row(Modifier.fillMaxWidth().testTag("home-follow-" + item.kind.name)
        .clickable(role = Role.Button, onClick = open)
        .heightIn(min = 70.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (cover == null) Identity(item, small = false)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Strong(item.title, 16, lines = 2)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (cover != null && item.avatar != null) Identity(item, small = true)
                Small(item.source, Quiet, Modifier.weight(1f, fill = false), lines = 1)
                Small(label, Quiet, lines = 1)
            }
        }
        if (cover != null) Image(cover.asImageBitmap(), null,
            Modifier.testTag("home-cover").width(96.dp)
                .aspectRatio(16f / 10f).clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Crop)
    }
}
