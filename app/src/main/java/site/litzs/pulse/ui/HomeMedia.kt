package site.litzs.pulse.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter
import java.util.Locale
import site.litzs.pulse.data.*

private val dateFormat = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
private val weekdayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.SIMPLIFIED_CHINESE)

@Composable
internal fun HomeDate(library: Boolean, open: (Destination) -> Unit) {
    val day = rememberCurrentDay()
    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BoxWithConstraints(Modifier.testTag("home-date").weight(1f)) {
            val date = day.format(dateFormat)
            val weekday = day.format(weekdayFormat)
            if (maxWidth / LocalDensity.current.fontScale < 186.dp) {
                Column {
                    Strong(date, 21, lines = 2)
                    Small(weekday)
                }
            } else Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Strong(date, 22)
                Strong(weekday, 15, Quiet)
            }
        }
        if (library) {
            Row(Modifier.testTag("home-library").clip(CircleShape).background(Panel)
                .clickable(role = Role.Button) { open(Destination.LIBRARY) }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Glyph(Mark.LIBRARY, Tide, 20.dp, "打开工具组")
                if (LocalDensity.current.fontScale <= 1.24f) Strong("工具组", 15, Tide)
            }
        }
    }
}

@Composable
internal fun rememberSongHidden(): Boolean {
    val c = LocalContext.current
    val prefs = remember(c) { MusicRoutes.prefs(c) }
    var hidden by remember(prefs) { mutableStateOf(prefs.getBoolean("hide-song", false)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, k ->
            if (k == null || k == "hide-song") hidden = p.getBoolean("hide-song", false)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return hidden
}

/** A change of track or transport matters here, playback position does not. */
@Composable
private fun currentMusic(): HomeTrack? {
    if (rememberSongHidden()) return null
    val state = LitzPlayer.state.collectAsStateWithLifecycle()
    val selection by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) { state.value.homeTrack() }
    }
    return selection
}

private data class HomeTrack(
    val id: Long, val song: Track, val control: String, val issue: PlaybackIssue,
    val active: Boolean, val canSkip: Boolean,
) {
    // Act on the displayed occurrence, even if another copy has the same media key.
    fun transport(c: Context, step: Int = 0) {
        if (!Part.MUSIC.enabled(c) || MusicRoutes.prefs(c).getBoolean("hide-song", false)) return
        val live = LitzPlayer.state.value
        if (live.homeTrack() != this) return
        if (step == 0) live.toggleHere(c)
        else if (canSkip) LitzPlayer.next(c, step)
    }
}

private fun Deck.homeTrack(): HomeTrack? {
    val id = currentId ?: return null
    val song = track ?: return null
    return HomeTrack(id, song, transportLabel, failure,
        error.isBlank() && failure == PlaybackIssue.NONE && (playing || loading), songs.size > 1)
}

private val albumInk = Color(0xff743e32)
private val shelfInk = Color(0xff12564d)

@Composable
private fun MediaTile(
    modifier: Modifier, music: Boolean, label: String, open: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val fill = if (music) listOf(SoftOrange, Color(0xffffdac5)) else listOf(SoftSea, Color(0xffbbe6db))
    Column(modifier.testTag(if (music) "home-music" else "home-book")
        .heightIn(min = 148.dp).clip(RoundedCornerShape(20.dp)).background(Brush.linearGradient(fill))
        .clickable(role = Role.Button, onClickLabel = label, onClick = open)
        .padding(top = 6.dp, bottom = 2.dp), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally, content = content)
}

@Composable
private fun TileHeader(title: String, ink: Color, shelf: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Strong(title, 17, ink, Modifier.weight(1f), lines = 2)
        if (shelf == null) Glyph(Mark.NEXT, ink, 16.dp, modifier = Modifier.padding(end = 8.dp))
        else Box(Modifier.size(48.dp).testTag("home-book-action")
            .clip(CircleShape).clickable(role = Role.Button, onClick = shelf),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(31.dp).background(Panel.copy(.82f), CircleShape),
                contentAlignment = Alignment.Center) {
                Glyph(Mark.LIBRARY, ink, 18.dp, "打开书架")
            }
        }
    }
}

/** Position ticks invalidate only this drawing, never the shelf, cover or transport controls. */
@Composable
private fun TileProgress(ink: Color, fraction: () -> Float) {
    Canvas(Modifier.widthIn(max = 180.dp).fillMaxWidth(.72f).height(3.dp).clip(CircleShape)) {
        val portion = fraction()
        if (portion >= 0f) {
            drawRect(ink.copy(alpha = .14f))
            drawRect(ink.copy(alpha = .83f), size = Size(size.width * portion.coerceAtMost(1f), size.height))
        }
    }
}

@Composable
private fun MiniPlayer(track: HomeTrack, visible: Boolean) {
    val c = LocalContext.current
    val playback = LitzPlayer.state.collectAsStateWithLifecycle()
    HomeSleeve(track.song, visible && track.active)
    Strong(track.song.name, 15, Print, Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
    TileProgress(albumInk) {
        val deck = playback.value
        if (deck.currentId == track.id && deck.duration > 0) deck.position.toFloat() / deck.duration
        else -1f
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (track.canSkip) SkipButton(-1, albumInk, 48.dp, "首页上一首") { track.transport(c, -1) }
        Box(Modifier.size(48.dp).testTag("home-music-action").clip(CircleShape)
            .clickable(role = Role.Button) { track.transport(c) }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(34.dp).background(albumInk, CircleShape), contentAlignment = Alignment.Center) {
                Glyph(if (track.active) Mark.PAUSE else Mark.PLAY, Color.White, 21.dp, track.control)
            }
        }
        if (track.canSkip) SkipButton(1, albumInk, 48.dp, "首页下一首") { track.transport(c, 1) }
    }
}

@Composable
internal fun ListenAndRead(parts: Set<Part>, book: Glimpse, open: (Destination) -> Unit) =
    ListenAndRead(parts, book, true, open)

@Composable
internal fun ListenAndRead(
    parts: Set<Part>, book: Glimpse, visible: Boolean, open: (Destination) -> Unit,
) {
    val c = LocalContext.current
    val music = Part.MUSIC in parts
    val reader = Part.READER in parts
    val deck = if (music) currentMusic() else null
    val publicBook = if (reader) rememberHomeBook(book) else null
    @Composable fun Album(modifier: Modifier) {
        MediaTile(modifier, true, "打开音乐库", { open(Destination.MUSIC) }) {
            if (deck == null) {
                TileHeader("音乐", albumInk)
                Vinyl(Modifier.size(68.dp))
                Spacer(Modifier.height(14.dp))
            } else MiniPlayer(deck, visible)
        }
    }
    @Composable fun Shelf(modifier: Modifier) {
        val progress = publicBook?.progress
        val target = if (progress == null) modifier else modifier.semantics { stateDescription = "已读 $progress%" }
        MediaTile(target, false, if (publicBook == null) "打开书架" else "继续阅读", {
            if (Part.READER.enabled(c)) {
                val safe = publicBook?.current(c) == true
                open(if (safe) Destination.READING else Destination.BOOKS)
            }
        }) {
            if (publicBook == null) {
                TileHeader("阅读", shelfInk)
                Glyph(Mark.READ, shelfInk, 68.dp)
                Spacer(Modifier.height(14.dp))
            } else {
                TileHeader("继续看", shelfInk) { if (Part.READER.enabled(c)) open(Destination.BOOKS) }
                HomeJacket(publicBook)
                Strong(publicBook.title, 15, Print, Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                TileProgress(shelfInk) { publicBook.progress / 100f }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (music && reader && (maxWidth < 296.dp || LocalDensity.current.fontScale > 1.42f)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Album(Modifier.fillMaxWidth())
                Shelf(Modifier.fillMaxWidth())
            }
        } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (music) Album(Modifier.weight(1f).fillMaxHeight())
            if (reader) Shelf(Modifier.weight(1f).fillMaxHeight())
        }
    }
}
