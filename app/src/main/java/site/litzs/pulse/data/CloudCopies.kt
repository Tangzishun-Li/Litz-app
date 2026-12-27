package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A read-only view of the currently selected library. Never probes a NAS while a list scrolls. */
internal class CloudCopies(
    entries: List<CollectionEntry>,
    owners: List<String>,
    private val pointers: Map<String, String>,
    private val routes: Long = NasAccess.changes.value,
    private val receipts: Long = DownloadReview.revision.value,
    private val server: Long = ServiceProfile.revision.value,
    private val comparison: MatchedLibrary? = null,
) {
    val likes = entries.filter { it.liked }.map { it.track.key }.toSet()
    private val offline = entries.filter { it.offline }.map { it.track.key }.toSet()
    private val tracks = entries.map { it.track }.filter { track ->
        track.onNas && owners.any { owner -> track.document.startsWith("litz-nas:" + owner + ":") }
    }.distinctBy { it.document }
    private val known = tracks.associateBy { it.key }
    private val candidates = tracks.groupBy { it.originalLabel.title.musicKey() }
    fun current() = NasAccess.changes.value == routes && DownloadReview.revision.value == receipts &&
        server == ServiceProfile.revision.value

    fun verified(song: Track): Track? = if (current()) pointers[song.key]?.let { known[it] } else null

    fun preferred(song: Track): Track? {
        if (song.key in offline) return null
        val nas = match(song) ?: return null
        val chosen = pointers[song.key] == nas.key
        val exact = song.sameAlbumRecording(nas)
        // A deliberately linked edition remains playable, but must not compete with another edition.
        if (!chosen && !exact) return null
        if (comparison == null || !chosen || !exact || !song.routeOnlineAudio || nas.key in offline ||
            candidates[song.originalLabel.title.musicKey()]?.singleOrNull { song.sameAlbumRecording(it) } != nas)
            return nas
        return nas.copy(matched = MatchedSong(song, comparison))
    }

    fun match(song: Track): Track? {
        if (!song.song || song.source != "netease" || song.document.isNotEmpty() || !current()) return null
        pointers[song.key]?.let { return known[it] }
        val label = song.originalLabel
        if (label.title.isBlank() || label.artist.isBlank() || song.duration <= 0) return null
        return candidates[label.title.musicKey()]?.singleOrNull { copy ->
            val a = song.pressing.recordingId
            val b = copy.pressing.recordingId
            (a.isBlank() || b.isBlank() || a.equals(b, true)) &&
                song.sameRecording(copy) && label.album.musicKey() == copy.originalLabel.album.musicKey() &&
                (song.bytes <= 0 || copy.bytes <= 0 || song.bytes == copy.bytes)
        }
    }

    companion object {
        suspend fun read(c: Context): CloudCopies = withContext(Dispatchers.IO) {
            val generation = NasAccess.changes.value
            val reviewed = DownloadReview.revision.value
            val server = ServiceProfile.revision.value
            val profiles = try { NasAccess.library(c) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
            val pointers = DownloadReview.cloudPointers(c, profiles)
            val entries = ListeningLibrary.entries(c, if (profiles.isEmpty()) MusicView.FAVORITES else MusicView.ALL)
            ensureActive()
            val comparison = try {
                if (profiles.isNotEmpty() && CloudAudioRoute.enabled(c) && MatchedMode.read(c).enabled(c) &&
                    Seoul.supports(SettingsRepository(c).current().pairing)) {
                    val cache = CloudCache.device(c)
                    MatchedLibrary(cache, cache.ticket(), generation, server)
                } else null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            CloudCopies(entries, profiles.map { it.identity }, pointers, generation, reviewed, server, comparison)
        }
    }
}

/** Keep distinct occurrence objects so a second copy starts at the second queue position. */
internal fun cloudPlayback(rows: List<Track>, copies: CloudCopies?): MutableList<Track> =
    rows.mapTo(ArrayList(rows.size)) { song -> (copies?.preferred(song) ?: song).copy() }

internal fun cloudQueue(rows: List<Track>, submitted: Set<String>, copies: CloudCopies?): List<Track> =
    rows.distinctBy { it.key }.filter {
        it.song && !it.onNas && !it.phoneAudio && it.key !in submitted &&
            it.state !in setOf("waiting", "working", "failed", "done") && copies?.match(it) == null
    }
