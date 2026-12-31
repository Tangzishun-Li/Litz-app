package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderSourceIcon(
    name: String, row: Story?, session: ReaderSession, style: ReadingStyle, size: Dp,
) {
    val entry = row?.entry
    val url = remember(entry?.sourceIcon, entry?.link, session.gateway) {
        entry?.sourceIcon?.takeIf { session.gateway && GatewayImages.id(it) != null }
            ?: ReaderWeb.icon(entry?.sourceIcon, entry?.link)
    }
    val picture = readerPicture(session, url, 144, style.showImage && style.autoImages && style.showIcon,
        source = row?.entry?.link)
    val image = picture.bitmap
    val colors = when (name.hashCode() and 3) {
        0 -> SoftSea to Tide
        1 -> SoftBlue to Lime
        2 -> SoftOrange to Copper
        else -> SoftPlum to Color(0xff785691)
    }
    Box(Modifier.size(size).clip(CircleShape).background(colors.first), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, name + "的来源头像", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else {
            val word = name.trim().ifBlank { "源" }
            Text(String(Character.toChars(Character.codePointAt(word, 0))), fontSize = (size.value * .51f).sp,
                fontWeight = FontWeight.Bold, maxLines = 1, color = colors.second)
        }
    }
}

@Composable
private fun StoryCover(row: Story, session: ReaderSession, style: ReadingStyle, wide: Boolean, modifier: Modifier) {
    val url = row.entry.thumbnail ?: return
    val photo = readerPicture(session, url, if (wide) 1080 else 420, style.autoImages, source = row.entry.link)
    val image = photo.bitmap
    if (image == null && !photo.busy) return
    Box(modifier.clip(RoundedCornerShape(if (wide) 15.dp else 13.dp)).background(Paper),
        contentAlignment = Alignment.Center) {
        if (image != null) Image(image, "文章配图", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (row.kind == Kind.Video) Box(Modifier.size(46.dp).background(Navy.copy(alpha = .68f), CircleShape),
            contentAlignment = Alignment.Center) { Glyph(Mark.PLAY, Panel, 22.dp, "视频") }
    }
}

@Composable
private fun matchingText(text: String, query: String) = remember(text, query) {
    buildAnnotatedString {
        append(text)
        if (query.isNotEmpty()) {
            val accent = SpanStyle(color = Tide, background = SoftSea, fontWeight = FontWeight.Bold)
            var index = text.indexOf(query, ignoreCase = true)
            while (index >= 0) {
                addStyle(accent, index, index + query.length)
                index = text.indexOf(query, index + query.length, ignoreCase = true)
            }
        }
    }
}

// Mixed streams use small previews. Dedicated photo/video sections keep their landscape framing.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StoryRow(
    row: Story, style: ReadingStyle, session: ReaderSession, pick: Related?, mediaSection: Boolean,
    query: String, source: (() -> Unit)?, open: () -> Unit, more: () -> Unit,
) {
    val article = row.entry
    val indicator = style.readIndicator != 2 && (style.readIndicator != 0 || !article.starred)
    val muted = indicator && !article.unread
    val excerpt = remember(article.summary, article.title, row.source, style.compact, query) {
        if (style.compact) "" else readerCardExcerpt(article.summary, article.title, row.source, query)
    }
    val time = remember(article.published, style.showTime) {
        if (!style.showTime || article.published <= 0) "" else Instant.ofEpochSecond(article.published)
            .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    val showPhoto = style.showImage && style.autoImages && !article.thumbnail.isNullOrBlank()
    val mode = row.kind.label + if (!indicator) "" else if (article.unread) "，未读" else "，已读"
    BoxWithConstraints(Modifier.fillMaxWidth().background(Panel).testTag("rss-story-row")
        .semantics { stateDescription = mode }
        .combinedClickable(onClick = open, onLongClick = more, onLongClickLabel = "文章操作")
        .padding(start = 18.dp, end = 8.dp, bottom = if (style.compact) 11.dp else 15.dp)) {
        val narrow = maxWidth < with(LocalDensity.current) { 265.sp.toDp() }
        val wide = narrow || mediaSection
        val edge = (maxWidth * .235f).coerceAtMost(if (style.compact) 58.dp else 84.dp)
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (indicator && article.unread) Box(Modifier.size(7.dp).background(Tide, CircleShape))
                Box(Modifier.weight(1f)) {
                    if (style.showIcon || style.showSource) {
                        val tap = if (source == null) Modifier else Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .testTag("rss-source-link")
                            .combinedClickable(onClickLabel = "只看" + row.sourceLabel,
                                onClick = source, onLongClick = more, onLongClickLabel = "文章操作")
                        Row(tap.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            if (style.showIcon) ReaderSourceIcon(row.sourceLabel, row, session, style, 21.dp)
                            if (style.showSource) Text(matchingText(row.sourceLabel, query),
                                Modifier.weight(1f, fill = false).padding(vertical = 5.dp),
                                color = if (muted) Quiet else Tide, fontSize = 14.sp, lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = if (narrow) 2 else 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (article.starred) Icon(Icons.Filled.Star, "已加星标", Modifier.size(16.dp), Copper)
                if (row.pending) Glyph(Mark.CLOCK, Copper, 16.dp, "尚未同步")
                if (time.isNotBlank()) Text(time, color = Quiet, fontSize = 14.sp, maxLines = 1)
                IconButton(more) { Glyph(Mark.MORE, Quiet, 18.dp, "文章操作") }
            }
            Row(Modifier.fillMaxWidth().padding(end = 10.dp), verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(matchingText(row.articleLabel, query), color = if (muted) Quiet else Navy,
                        fontSize = if (style.compact) 16.sp else 18.sp,
                        lineHeight = if (style.compact) 23.sp else 26.sp, maxLines = if (style.compact) 2 else 3,
                        overflow = TextOverflow.Ellipsis, fontWeight = if (muted) FontWeight.Medium else FontWeight.Bold)
                    if (!style.compact && excerpt.isNotBlank()) Text(matchingText(excerpt, query), color = Quiet,
                        fontSize = 15.sp, lineHeight = 22.sp, maxLines = if (style.longSummary) 4 else 2,
                        overflow = TextOverflow.Ellipsis)
                    if (row.marker != null || pick != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.marker?.let { Small(it.label, Color(it.light)) }
                        if (pick != null) Small(if (pick.explore) "换个话题" else pick.reason, Tide, lines = 1)
                    }
                }
                if (showPhoto && !wide) StoryCover(row, session, style, false, Modifier.size(edge))
            }
            if (showPhoto && wide) StoryCover(row, session, style, true, Modifier.padding(top = 10.dp, end = 10.dp)
                .fillMaxWidth().aspectRatio(if (mediaSection && row.kind == Kind.Image) 1.55f else 16f / 9))
        }
    }
}
