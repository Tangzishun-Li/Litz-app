package site.litzs.pulse.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.BookFiles
import site.litzs.pulse.reader.ShelfFolders

private const val coverWidth = 192

/** Decode the resolved local file again after invalidation, even if its path did not change. */
private suspend fun readHomeCover(read: suspend () -> Bitmap?): Bitmap? = withContext(Dispatchers.IO) {
    try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable
private fun songCover(track: Track, active: Boolean): Bitmap? {
    val c = LocalContext.current.applicationContext
    val cache = PhoneAudio.cacheVersion.collectAsStateWithLifecycle().value
    val session = if (track.onNas) NasAccess.changes.collectAsStateWithLifecycle().value else null
    val route = if (track.onNas) LitzPlayer.route.collectAsStateWithLifecycle().value else null
    val retry = if (track.onNas) PhoneAudio.listVersion.collectAsStateWithLifecycle().value else null
    val phase by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val online = active && phase == Lifecycle.State.RESUMED && (track.onNas || track.routeOnlineAudio)
    // A pause can keep the current picture. A new song, account or cover must drop it immediately.
    return key(track, cache, session, route, retry) {
        produceState<Bitmap?>(null, online) {
            if (!online && value != null) return@produceState
            value = readHomeCover {
                fun allowed() = Part.MUSIC.enabled(c) && !MusicRoutes.prefs(c).getBoolean("hide-song", false) &&
                    cache == PhoneAudio.cacheVersion.value && (session == null || session == NasAccess.changes.value)
                if (!allowed()) return@readHomeCover null
                val live = LitzPlayer.state.value
                val playing = online && live.track == track && (live.playing || live.loading)
                val file = if (playing) {
                    PhoneAudio.playingArt(c, track)
                        ?: if (track.onNas && allowed()) PhoneAudio.artwork(c, track) else null
                } else PhoneAudio.artwork(c, track)
                file?.let { BookFiles.bitmap(it, coverWidth) }?.takeIf { allowed() }
            }
        }.value
    }
}

@Composable
private fun BoxScope.Spine() {
    Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(5.dp).background(
        Brush.horizontalGradient(listOf(Navy.copy(.32f), Panel.copy(.15f), Color.Transparent))))
}

@Composable
internal fun HomeSleeve(track: Track, active: Boolean) {
    val cover = songCover(track, active)
    val seed = track.key.ifBlank { track.name }.hashCode()
    Box(Modifier.size(100.dp, 64.dp), contentAlignment = Alignment.Center) {
        Vinyl(Modifier.offset(x = 16.dp).size(60.dp), sleeveTone(seed))
        Box(Modifier.offset(x = (-14).dp).size(60.dp).shadow(3.dp, RoundedCornerShape(5.dp))) {
            if (cover == null) AlbumPrint(seed, Modifier.matchParentSize().testTag("home-sleeve-print"))
            else Image(cover.asImageBitmap(), null, Modifier.matchParentSize().testTag("home-song-art"),
                contentScale = ContentScale.Crop)
            Spine()
        }
    }
}

internal data class HomeBook(val id: String, val title: String, val progress: Int, val plate: Int) {
    fun current(c: Context) = id == ReaderStore.last(c) && !ShelfFolders.hidden(c, id)
}

@Composable
internal fun rememberHomeBook(summary: Glimpse): HomeBook? {
    val c = LocalContext.current
    val revision by ReaderStore.rev.collectAsStateWithLifecycle()
    val suppliedId = remember(c, summary) { ReaderStore.last(c) }
    return remember(c, summary, revision) {
        val id = ReaderStore.last(c)
        if (id.isBlank() || ShelfFolders.hidden(c, id)) return@remember null
        val prefs = ReaderStore.prefs(c)
        // Highlight timestamps have second precision. Two editions can even have the same title.
        val book = prefs.getString(id + "tiny", null)?.let(Glimpse::parse)
            ?: summary.takeIf { id == suppliedId } ?: return@remember null
        if (book.title.isBlank()) return@remember null
        val plate = prefs.getInt(id + "plate", -1).takeIf { it in 0 until ShelfLandscapes.count }
        HomeBook(id, book.title, book.a.coerceIn(0, 100), plate ?: -1)
    }
}

@Composable
internal fun HomeJacket(book: HomeBook) {
    val c = LocalContext.current.applicationContext
    val revision by ReaderStore.rev.collectAsStateWithLifecycle()
    val covers = BookFiles.coverVersion.collectAsStateWithLifecycle().value
    val cover = if (book.plate >= 0) null else key(book.id, covers) {
        produceState<Bitmap?>(null, revision) {
            value = readHomeCover {
                if (!Part.READER.enabled(c) || !book.current(c)) return@readHomeCover null
                val folder = ReaderStore.folder(c, book.id)
                // Serial posters can arrive after the highlight, and before a widget ever requests art.
                val image = BookFiles.bitmap(File(folder, "poster"), coverWidth)
                    ?: if (ReaderStore.meta(c, book.id).isFile) {
                        val volume = ReaderStore.load(c, book.id)
                        BookFiles.shelfCover(c, volume, coverWidth)
                    } else null
                (image ?: BookFiles.bitmap(File(folder, "widget-cover"), coverWidth))
                    ?.takeIf { book.current(c) && Part.READER.enabled(c) && covers == BookFiles.coverVersion.value }
            }
        }.value
    }
    Box(Modifier.size(44.dp, 58.dp).shadow(3.dp, RoundedCornerShape(2.dp, 5.dp, 5.dp, 2.dp))) {
        if (cover != null) Image(cover.asImageBitmap(), null, Modifier.matchParentSize().testTag("home-book-art"),
            contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
        else JacketArt(book.plate.takeIf { it >= 0 } ?: ShelfLandscapes.automatic(book.id),
            Modifier.matchParentSize().testTag("home-jacket-print"))
        Spine()
    }
}
