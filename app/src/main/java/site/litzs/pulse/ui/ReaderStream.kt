package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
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
    Box(Modifier.size(size).clip(CircleShape).background(Paper), contentAlignment = Alignment.Center) {
        if (image != null) Image(image, name + "的来源头像", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else {
            val word = name.trim().ifBlank { "源" }
            // The fallback letter behaves like a logo. Keep the full source name for icon-only rows.
            val letterSize = with(LocalDensity.current) { (size * .56f).toSp() }
            Text(String(Character.toChars(Character.codePointAt(word, 0))), Modifier.clearAndSetSemantics {
                if (!style.showSource) contentDescription = word
            }, fontSize = letterSize, lineHeight = letterSize, fontWeight = FontWeight.SemiBold,
                maxLines = 1, color = Quiet)
        }
    }
}

@Composable
private fun StoryCover(row: Story, session: ReaderSession, style: ReadingStyle, wide: Boolean, modifier: Modifier) {
    val url = row.entry.thumbnail ?: return
    val photo = readerPicture(session, url, if (wide) 1080 else 420, style.autoImages, source = row.entry.link)
    val image = photo.bitmap
    if (image == null && !photo.busy) return
    Box(modifier.clip(RoundedCornerShape(if (wide) 13.dp else 10.dp)).background(Paper),
        contentAlignment = Alignment.Center) {
        if (image != null) {
            val ratio = image.width.toFloat() / image.height
            Image(image, "文章配图", Modifier.fillMaxSize(),
                contentScale = if (ratio in .65f..2.4f) ContentScale.Crop else ContentScale.Fit)
        }
        if (row.kind == Kind.Video) Box(Modifier.size(if (wide) 44.dp else 30.dp)
            .background(Navy.copy(alpha = .68f), CircleShape), contentAlignment = Alignment.Center) {
            Glyph(Mark.PLAY, Panel, if (wide) 22.dp else 16.dp, "视频")
        }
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
        .padding(start = 18.dp, end = 4.dp, top = if (style.compact) 12.dp else 16.dp)) {
        val titleSize = if (style.compact) 17.sp else 19.sp
        val titleEm = with(LocalDensity.current) { titleSize.toDp() }
        val unread = indicator && article.unread
        val controls = 48.dp + (if (unread) 14.dp else 0.dp) +
            (if (article.starred) 22.dp else 0.dp) + (if (row.pending) 22.dp else 0.dp)
        // Leave room for the 48 dp menu hit target without a blank footer when metadata is hidden.
        val inline = !style.showSource && !style.showIcon && time.isEmpty() && maxWidth - controls >= titleEm * 9
        val width = maxWidth - (if (inline) controls else 14.dp)
        val sourceWidth = maxWidth - controls - (if (style.showIcon) 26.dp else 0.dp)
        val metaEm = with(LocalDensity.current) { 14.sp.toDp() }
        val stackTime = style.showSource && time.isNotEmpty() && sourceWidth < metaEm * 10
        val compactImage = excerpt.isBlank()
        val coverWidth = (width * .27f).coerceAtMost(if (compactImage) 74.dp else 108.dp)
        val wide = mediaSection || width - coverWidth - 14.dp < titleEm * 10
        val narrow = width < titleEm * 15
        Column(Modifier.fillMaxWidth().padding(bottom = if (inline) 12.dp else 3.dp)) {
            Row(Modifier.fillMaxWidth().padding(end = if (inline) 0.dp else 14.dp),
                verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(matchingText(row.articleLabel, query), color = if (muted) Quiet else Navy,
                        fontSize = titleSize, lineHeight = if (style.compact) 24.sp else 27.sp,
                        fontWeight = if (muted) FontWeight.Medium else FontWeight.Bold,
                        style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading),
                        maxLines = when {
                            style.compact -> if (narrow) 4 else 3
                            narrow -> 6
                            else -> 4
                        }, overflow = TextOverflow.Ellipsis)
                    if (excerpt.isNotBlank()) Text(matchingText(excerpt, query), color = Quiet,
                        fontSize = 15.sp, lineHeight = 23.sp, maxLines = if (style.longSummary) 4 else 2,
                        overflow = TextOverflow.Ellipsis)
                }
                if (showPhoto && !wide) StoryCover(row, session, style, false,
                    Modifier.padding(start = 14.dp, top = 2.dp).width(coverWidth)
                        .aspectRatio(if (compactImage) 1.55f else 1.15f))
                if (inline) StoryActions(row, unread, more)
            }
            if (showPhoto && wide) StoryCover(row, session, style, true,
                Modifier.padding(top = 11.dp, end = 14.dp).fillMaxWidth().aspectRatio(when {
                    mediaSection && row.kind == Kind.Image -> 1.5f
                    mediaSection -> 16f / 9
                    else -> 2f
                }))
            if (row.marker != null || pick != null) {
                Row(Modifier.fillMaxWidth().padding(top = 7.dp, end = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.marker?.let {
                        Text(it.label, color = Color(it.light), fontWeight = FontWeight.Medium,
                            fontSize = 14.sp, lineHeight = 20.sp)
                    }
                    if (pick != null) Text(if (pick.explore) "换个话题" else pick.reason,
                        color = Tide, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            if (!inline) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (style.showIcon || style.showSource) {
                            StorySource(row, style, session, query, source, more, narrow, if (stackTime) time else "")
                        }
                    }
                    StoryActions(row, unread, more, if (stackTime) "" else time)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StorySource(
    row: Story, style: ReadingStyle, session: ReaderSession, query: String, source: (() -> Unit)?,
    more: () -> Unit, narrow: Boolean, stackedTime: String,
) {
    val label = row.sourceLabel
    val tap = if (source == null) Modifier else Modifier.clip(RoundedCornerShape(10.dp))
        .testTag("rss-source-link")
        .combinedClickable(onClickLabel = "只看" + label, role = Role.Button,
            onClick = source, onLongClick = more, onLongClickLabel = "文章操作")
    Row(tap.sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (style.showIcon) ReaderSourceIcon(label, row, session, style, 19.dp)
        if (style.showSource) Column(Modifier.weight(1f, fill = false)) {
            Text(matchingText(label, query), color = Quiet, fontSize = 14.sp, lineHeight = 20.sp,
                fontWeight = FontWeight.Medium, maxLines = if (narrow || stackedTime.isNotBlank()) 2 else 1,
                overflow = TextOverflow.Ellipsis)
            if (stackedTime.isNotBlank()) Text(stackedTime, color = Quiet, fontSize = 14.sp,
                lineHeight = 20.sp, maxLines = 1)
        }
    }
}

@Composable
private fun StoryActions(row: Story, unread: Boolean, more: () -> Unit, time: String = "") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (unread) Box(Modifier.padding(horizontal = 4.dp).size(6.dp).background(Tide, CircleShape))
        if (row.entry.starred) Icon(Icons.Filled.Star, "已加星标",
            Modifier.padding(horizontal = 3.dp).size(16.dp), Copper)
        if (row.pending) Glyph(Mark.CLOCK, Copper, 16.dp, "尚未同步", Modifier.padding(horizontal = 3.dp))
        if (time.isNotEmpty()) Text(time, Modifier.padding(start = 6.dp),
            color = Quiet, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 1)
        IconButton(more) { Glyph(Mark.MORE, Quiet, 18.dp, "文章操作") }
    }
}
