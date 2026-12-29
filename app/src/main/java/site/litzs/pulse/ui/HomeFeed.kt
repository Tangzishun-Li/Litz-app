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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    val today = rememberCurrentDay()
    val issues = remember(items, today) {
        listOf(HomeUpdateKind.Radar, HomeUpdateKind.Digest)
            .map { homeEditions(items, it, today) }.filter { it.isNotEmpty() }
    }
    PanelBox(Modifier.testTag("home-daily"), pad = 0) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.weight(1f).testTag("home-open-READ_YOU").clip(Corners)
                .clickable(role = Role.Button) { open(Destination.READ_YOU) }
                .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Glyph(Mark.RSS, Tide, 19.dp)
                Strong("RSS 阅读", 16, Navy, lines = 2)
            }
            Row(Modifier.testTag("home-resume-READ_YOU").clip(CircleShape)
                .clickable(role = Role.Button) { open(Destination.RSS_RESUME) }
                .heightIn(min = 48.dp).padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Strong("接着读", 14, Tide)
                Glyph(Mark.NEXT, Tide, 14.dp)
            }
        }
        if (issues.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
            if (maxWidth / LocalDensity.current.fontScale < 274.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    issues.forEach { EditionTile(it, visit, Modifier.fillMaxWidth()) }
                }
            } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                issues.forEach { EditionTile(it, visit, Modifier.weight(1f).fillMaxHeight()) }
            }
        }
    }
}

@Composable
private fun EditionTile(issues: List<HomeEdition>, visit: (HomeUpdate) -> Unit, modifier: Modifier) {
    val latest = issues.first().item
    val radar = latest.kind == HomeUpdateKind.Radar
    val tag = if (radar) "home-radar" else "home-digest"
    val title = if (radar) site.litzs.pulse.rss.BRIEF_FEED_TITLE else "每日邮件"
    val accent = if (radar) Lime else Copper
    val tint = if (radar) Color(0xfff0f4fd) else Color(0xfffff4eb)
    Column(modifier.testTag(tag).clip(RoundedCornerShape(16.dp)).background(tint)
        .clickable(role = Role.Button, onClickLabel = "打开最新一期$title") { visit(latest) }) {
        Row(Modifier.padding(start = 9.dp, top = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            EditionArt(radar)
            Strong(title, 14, Navy, Modifier.weight(1f), lines = 2)
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp)) {
            issues.forEachIndexed { index, issue ->
                val label = issue.label
                val state = if (issue.unread) "还没看" else "看过了"
                Box(Modifier.weight(1f).testTag("$tag-$index").clip(RoundedCornerShape(12.dp))
                    .semantics { stateDescription = state }
                    .clickable(role = Role.Button, onClickLabel = "打开$title · $label") { visit(issue.item) }
                    .heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.clip(RoundedCornerShape(9.dp))
                        .background(if (issue.unread) Color.White else Color.Transparent)
                        .padding(horizontal = 4.dp, vertical = 3.dp)) {
                        if (issue.unread) Strong(label, 12, accent, lines = 2)
                        else Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Glyph(Mark.DONE, Quiet, 10.dp)
                            Small(label, Quiet, lines = 2)
                        }
                    }
                }
            }
        }
    }
}

/** Small illustrations drawn in place, independent of the feed's remote favicon. */
@Composable
private fun EditionArt(radar: Boolean) {
    Canvas(Modifier.size(28.dp)) {
        val u = size.minDimension / 32f
        fun xy(x: Float, y: Float) = Offset(x * u, y * u)
        fun rect(w: Float, h: Float) = Size(w * u, h * u)
        if (radar) {
            drawCircle(Brush.linearGradient(listOf(Color(0xff374a82), Color(0xff162342))))
            val stroke = Stroke(1.35f * u, cap = StrokeCap.Round)
            val mint = Color(0xff83edd0)
            drawArc(Color.White.copy(.92f), -27f, 318f, false, xy(5.6f, 5.6f), rect(20.8f, 20.8f), style = stroke)
            drawArc(mint, 15f, 270f, false, xy(10f, 10f), rect(12f, 12f), style = stroke)
            drawArc(mint.copy(.3f), -46f, 57f, true, xy(5f, 5f), rect(22f, 22f))
            drawLine(mint, center, xy(24f, 8f), 1.8f * u, StrokeCap.Round)
            drawCircle(Color.White, 2.2f * u)
            drawCircle(Color(0xffffd296), 2.2f * u, xy(7.8f, 22.3f))
        } else {
            drawRoundRect(Brush.linearGradient(listOf(Color(0xffffb270), Color(0xffed7451))),
                cornerRadius = CornerRadius(10f * u))
            drawRoundRect(Color(0xffb44a32), xy(5.5f, 10f), rect(21f, 14f), CornerRadius(3f * u))
            drawRoundRect(Color.White, xy(8f, 6f), rect(16f, 14f), CornerRadius(2f * u))
            drawLine(Color(0xffe89875), xy(11f, 10f), xy(18f, 10f), 1.4f * u, StrokeCap.Round)
            drawLine(Color(0xffe89875), xy(11f, 13f), xy(20f, 13f), 1.4f * u, StrokeCap.Round)
            val flap = Path().apply {
                moveTo(5f*u, 11f*u); lineTo(16f*u, 18f*u); lineTo(27f*u, 11f*u)
                lineTo(27f*u, 23f*u); quadraticTo(27f*u, 25f*u, 25f*u, 25f*u)
                lineTo(7f*u, 25f*u); quadraticTo(5f*u, 25f*u, 5f*u, 23f*u); close()
            }
            drawPath(flap, Color(0xffffe4bb))
            drawLine(Color(0xffffbe8d), xy(6.3f, 23.5f), xy(15f, 17.7f), 1.1f*u)
            drawLine(Color(0xffffbe8d), xy(25.7f, 23.5f), xy(17f, 17.7f), 1.1f*u)
        }
    }
}

@Composable
internal fun Following(items: List<HomeUpdate>, visit: (HomeUpdate) -> Unit, room: Int) {
    val rows = remember(items) { followOrder(items) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    // With less vertical space, keep one story from each platform side by side.
    val strip = room in 104..161 && LocalDensity.current.fontScale <= 1.10f && rows.size >= 3
    val limit = if (strip) 3 else (room / 54).coerceIn(1, 5)
    PanelBox(Modifier.testTag("home-following"), pad = 0) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 14.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Strong("关注动态", 16, modifier = Modifier.weight(1f))
            if (rows.size > limit || strip || expanded) {
                Row(Modifier.testTag("home-show-more").clip(CircleShape)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = 48.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Strong(if (expanded) "收起" else "更多", 14, Tide)
                }
            }
        }
        if (strip && !expanded) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rows.take(limit).forEach { item ->
                    key(item.target) { StoryTile(item, Modifier.weight(1f)) { visit(item) } }
                }
            }
        } else (if (expanded) rows else rows.take(limit)).forEach { item ->
            key(item.target) { UpdateStory(item, expanded) { visit(item) } }
        }
        Spacer(Modifier.height(6.dp))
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
    val diameter = if (small) 16.dp else 40.dp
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

private fun platform(kind: HomeUpdateKind) = when (kind) {
    HomeUpdateKind.Bilibili -> "哔哩哔哩"
    HomeUpdateKind.YouTube -> "YouTube"
    else -> "GitHub"
}

@Composable
private fun StoryTile(item: HomeUpdate, modifier: Modifier, open: () -> Unit) {
    val cover = picture(item, false, with(LocalDensity.current) { 128.dp.roundToPx() })
    Column(modifier.testTag("home-follow-" + item.kind.name).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClickLabel = "打开" + platform(item.kind), onClick = open),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(12.dp))
            .background(SoftBlue), contentAlignment = Alignment.Center) {
            if (cover == null) Identity(item, small = false)
            else Image(cover.asImageBitmap(), null, Modifier.fillMaxSize().testTag("home-cover"),
                contentScale = ContentScale.Crop)
        }
        Strong(item.title, 13)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (cover != null && item.avatar != null) Identity(item, small = true)
            Small(item.source, Quiet, lines = 1)
        }
    }
}

@Composable
private fun UpdateStory(item: HomeUpdate, expanded: Boolean, open: () -> Unit) {
    val label = platform(item.kind)
    val cover = picture(item, false, with(LocalDensity.current) { 80.dp.roundToPx() })
    Row(Modifier.fillMaxWidth().testTag("home-follow-" + item.kind.name)
        .clickable(role = Role.Button, onClick = open)
        .heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (cover == null) Identity(item, small = false)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Strong(item.title, 15, lines = if (expanded || LocalDensity.current.fontScale > 1.15f) 2 else 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (cover != null && item.avatar != null) Identity(item, small = true)
                Small(item.source, Quiet, Modifier.weight(1f, fill = false), lines = 1)
                Small(label, Quiet, lines = 1)
            }
        }
        if (cover != null) Image(cover.asImageBitmap(), null,
            Modifier.testTag("home-cover").width(74.dp)
                .aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
            contentScale = ContentScale.Crop)
    }
}
