package site.litzs.pulse.ui

import android.content.SharedPreferences
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import java.time.format.DateTimeFormatter
import java.util.Locale
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.ShelfFolders

private val dateFormat = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
private val weekdayFormat = DateTimeFormatter.ofPattern("EEEE", Locale.SIMPLIFIED_CHINESE)

@Composable
internal fun HomeDate(library: Boolean, open: (Destination) -> Unit) {
    val day = rememberCurrentDay()
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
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
                Strong(date, 24)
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
        Tool(Mark.SETTINGS, "打开设置", Navy) { open(Destination.SETTINGS) }
    }
}

/** A change of track or transport matters here, playback position does not. */
@Composable
private fun currentMusic(): HomeTrack? {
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
    if (hidden) return null
    val state = LitzPlayer.state.collectAsStateWithLifecycle()
    val selection by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) { state.value.homeTrack() }
    }
    return selection
}

private data class HomeTrack(
    val id: Long?, val song: Track, val control: String, val issue: PlaybackIssue, val playing: Boolean,
) {
    fun toggle(c: android.content.Context) {
        val live = LitzPlayer.state.value
        if (live.homeTrack() == this) live.toggleHere(c)
    }
}

private fun Deck.homeTrack(): HomeTrack? = track?.let {
    HomeTrack(currentId, it, transportLabel, failure, playing || loading)
}

@Composable
private fun Sleeve(track: Track?) {
    val version by PhoneAudio.cacheVersion.collectAsStateWithLifecycle()
    val cover = remember(track, version) { track?.let { PhoneAudio.cached(it) } }
    Box(Modifier.size(126.dp, 86.dp), contentAlignment = Alignment.Center) {
        Vinyl(Modifier.offset(x = 20.dp).size(79.dp))
        Box(Modifier.offset(x = (-19).dp).size(79.dp).shadow(3.dp, RoundedCornerShape(6.dp))
            .clip(RoundedCornerShape(6.dp))) {
            Image(painterResource(R.drawable.art_coast), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            if (cover != null) AsyncImage(model = cover, contentDescription = null,
                modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxHeight().width(6.dp).background(Brush.horizontalGradient(
                listOf(Navy.copy(.32f), Panel.copy(.15f), Color.Transparent))))
        }
    }
}

@Composable
private fun MediaTile(
    modifier: Modifier, music: Boolean, detail: String, open: () -> Unit, action: (() -> Unit)?,
    actionMark: Mark, actionName: String, art: @Composable () -> Unit,
) {
    val ink = if (music) Color(0xff743e32) else Color(0xff12564d)
    val fill = if (music) listOf(SoftOrange, Color(0xffffdac5)) else listOf(SoftSea, Color(0xffbbe6db))
    val prefix = if (music) "home-music" else "home-book"
    Column(modifier.testTag(prefix).clip(Corners).background(Brush.linearGradient(fill))
        .clickable(role = Role.Button, onClickLabel = if (music) "打开音乐库" else "打开书架", onClick = open)
        .padding(start = 14.dp, top = 6.dp, end = 10.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Strong(if (music) "音乐" else "阅读", 20, ink, Modifier.weight(1f), lines = 2)
            if (action == null) Glyph(Mark.NEXT, ink, 16.dp, modifier = Modifier.padding(end = 8.dp))
            else Box(Modifier.size(48.dp).testTag("$prefix-action")
                .clip(CircleShape).clickable(role = Role.Button, onClick = action),
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(34.dp).background(Panel.copy(.82f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Glyph(actionMark, ink, 18.dp, actionName)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(92.dp).padding(end = 4.dp), contentAlignment = Alignment.Center) { art() }
        if (detail.isNotBlank()) {
            Strong(detail, 15, Print, Modifier.padding(top = 6.dp, end = 4.dp), lines = 1)
        }
    }
}

@Composable
internal fun ListenAndRead(parts: Set<Part>, book: Glimpse, open: (Destination) -> Unit) {
    val c = LocalContext.current
    val music = Part.MUSIC in parts
    val reader = Part.READER in parts
    val deck = if (music) currentMusic() else null
    val id = if (reader) ReaderStore.last(c) else ""
    val publicBook = book.takeIf { id.isNotBlank() && it.title.isNotBlank() && !ShelfFolders.hidden(c, id) }
    @Composable fun Album(modifier: Modifier) {
        MediaTile(modifier, true, deck?.song?.name.orEmpty(), { open(Destination.MUSIC) },
            deck?.let { { it.toggle(c) } },
            if (deck?.playing == true) Mark.PAUSE else Mark.PLAY,
            deck?.control.orEmpty()) { Sleeve(deck?.song) }
    }
    @Composable fun Shelf(modifier: Modifier) {
        MediaTile(modifier, false, publicBook?.title.orEmpty(), { open(Destination.BOOKS) },
            publicBook?.let {
                {
                    val safe = id == ReaderStore.last(c) && !ShelfFolders.hidden(c, id)
                    open(if (safe) Destination.READING else Destination.BOOKS)
                }
            }, Mark.BOOKMARK, "继续阅读") {
            key(id, publicBook?.at) { BookArt(publicBook ?: Glimpse(), defaultTitle = "") }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (music && reader && (maxWidth < 300.dp || LocalDensity.current.fontScale > 1.42f)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Album(Modifier.fillMaxWidth())
                Shelf(Modifier.fillMaxWidth())
            }
        } else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (music) Album(Modifier.weight(1f).fillMaxHeight())
            if (reader) Shelf(Modifier.weight(1f).fillMaxHeight())
        }
    }
}
