package site.litzs.pulse.sync

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import site.litzs.pulse.data.AudioBooks
import site.litzs.pulse.data.CollectionEntry
import site.litzs.pulse.data.Deck
import site.litzs.pulse.data.ListeningLibrary
import site.litzs.pulse.data.ListeningLibrary.PersonalLibrary
import site.litzs.pulse.data.ListeningLibrary.PersonalMix
import site.litzs.pulse.data.LitzPlayer
import site.litzs.pulse.data.MusicHandoff
import site.litzs.pulse.data.MusicRoutes
import site.litzs.pulse.data.NasAccess
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.QueueIds
import site.litzs.pulse.data.QueueMode
import site.litzs.pulse.data.Track
import site.litzs.pulse.data.onNas
import site.litzs.pulse.data.originalLabel
import site.litzs.pulse.data.phoneAudio
import site.litzs.pulse.reader.digest

private val nasRef = Regex("[0-9a-f]{32}")
private val stationRef = Regex("[0-9a-f]{24}")

/** Reject unsupported labels or references instead of silently dropping members
 * or ever accepting a document URI, stream, profile identity or cover URL. */
internal fun syncSongId(song: JSONObject): String? {
    if (song.has("version") || !song.allowed("kind", "title", "artist", "album", "seconds", "ref", "provider"))
        return null
    val kind = song.opt("kind") as? String ?: return null
    val title = song.text("title", 160)?.takeIf { it.isNotBlank() } ?: return null
    val artist = song.text("artist", 160) ?: return null
    val album = song.text("album", 160) ?: return null
    val seconds = song.number("seconds", 0, 604800) ?: return null
    val ref = if (song.has("ref")) song.text("ref", 32) ?: return null else ""
    val provider = if (song.has("provider")) song.text("provider", 32) ?: return null else ""
    when (kind) {
        "local" -> if (song.has("ref") || song.has("provider")) return null
        "nas" -> if (song.has("provider") || song.has("ref") && !nasRef.matches(ref)) return null
        "station" -> if (song.has("ref") && !stationRef.matches(ref) ||
            provider.isNotEmpty() && provider !in Track.origins) return null
        else -> return null
    }
    return digest(listOf(kind, title, artist, album, seconds.toString(), ref, provider).joinToString("\u0000"))
}

private fun String.playlistId() = "playlist-" + replace("-", "")
private fun String.mixKey() = removePrefix("playlist-").let { id ->
    UUID(id.take(16).toULong(16).toLong(), id.takeLast(16).toULong(16).toLong()).toString()
}

internal class MusicMapping(private val app: Context) {
    private var generation = Long.MIN_VALUE
    private var identities = emptyList<String>()
    private var account = ""
    private var indexRevision = Long.MIN_VALUE
    private var historyIndex = emptyMap<String, String>()

    // Each NAS login has a random local identity. Its removal or replacement
    // invalidates the consent for this music catalog, including retry attempts.
    fun scope(): String = synchronized(NasAccess) {
        val version = NasAccess.changes.value
        if (generation != version) {
            identities = NasAccess.library(app).map { it.identity }.sorted()
            account = syncDigest("music\n" + identities.joinToString("\n"))
            generation = version
            indexRevision = Long.MIN_VALUE
            historyIndex = emptyMap()
        }
        account
    }

    fun active(kind: String, scope: String) = generation == NasAccess.changes.value && scope == account &&
        Part.MUSIC.enabled(app) && (kind != "history" || MusicRoutes.prefs(app).getBoolean("record", true))

    private fun song(track: Track): JSONObject? {
        if (!track.song || track.duration !in 0..604800) return null
        val labels = track.originalLabel
        if (labels.title.isBlank() || !labels.title.syncText(160) || !labels.artist.syncText(160) ||
            !labels.album.syncText(160)) return null
        if (track.onNas && identities.none { track.document.startsWith("litz-nas:$it:") }) return null
        if (!track.phoneAudio && !track.onNas &&
            (!stationRef.matches(track.key) || track.source !in Track.origins)) return null
        val row = MusicHandoff.song(track)
        if (row.opt("title") != labels.title || row.opt("artist") != labels.artist ||
            row.opt("album") != labels.album) return null
        if (track.onNas && !row.has("ref")) return null
        return row.takeIf { syncSongId(it) != null }
    }

    private fun songList(tracks: List<Track>): JSONArray? {
        if (tracks.size > QueueIds.LIMIT) return null
        val array = JSONArray()
        for (track in tracks) array.put(song(track) ?: return null)
        return array
    }

    private fun mix(record: PersonalMix): SyncItem? {
        if (record.title.isBlank() || !record.title.syncText(80)) return null
        val list = songList(record.songs) ?: return null
        return SyncItem(record.id.playlistId(), record.changed.coerceAtLeast(1),
            syncValue().put("title", record.title).put("songs", list))
    }

    private fun favorites(rows: List<CollectionEntry>, at: Long?): SyncItem? {
        val liked = rows.filter { it.liked }
        if (liked.isEmpty() && at == null) return null
        val list = songList(liked.map { it.track }) ?: return null
        return SyncItem("favorites", (at ?: liked.maxOf { it.added }).coerceAtLeast(1), syncValue().put("songs", list))
    }

    private fun history(entry: CollectionEntry): SyncItem? {
        if (entry.played <= 0) return null
        val recording = song(entry.track) ?: return null
        val id = syncSongId(recording) ?: return null
        return SyncItem("history-$id", entry.played, syncValue().put("playedAt", entry.played).put("song", recording))
    }

    private fun queue(deck: Deck): SyncItem? {
        if (deck.track == null || deck.bookMix != null || deck.position !in 0L..604800000L ||
            deck.songs.any { song(it) == null }) return null
        val body = MusicHandoff.encode(deck)
        if (deck.playing && !deck.ended) body.put("position", deck.position / 15000 * 15000)
        return SyncItem("queue", System.currentTimeMillis(), body)
    }

    suspend fun scan(kind: String, scope: String): List<SyncItem> {
        if (kind == "queue") {
            val deck = withContext(Dispatchers.Main.immediate) {
                LitzPlayer.restore(app)
                LitzPlayer.state.value
            }
            return listOfNotNull(queue(deck))
        }
        return checkNotNull(ListeningLibrary.personal(app, false, { active(kind, scope) }) {
            when (kind) {
                "playlist" -> {
                    val books = AudioBooks.ids(app)
                    val mixes = mixes()
                    val present = mixes.mapTo(hashSetOf()) { it.id }
                    val list = mixes.filter { it.id !in books }.mapNotNull(::mix).toMutableList()
                    for ((id, at) in edits()) {
                        if (id != "favorites" && id !in present && id !in books)
                            list.add(SyncItem(id.playlistId(), at, null))
                    }
                    list
                }
                "favorites" -> listOfNotNull(favorites(songs(liked = true), edits()["favorites"]))
                "history" -> songs(played = true).mapNotNull(::history).groupBy { it.id }.values.mapNotNull { it.singleOrNull() }
                else -> error("未知音乐内容")
            }
        })
    }

    // Match only pre-existing catalog entries. No metadata received over sync
    // can grant media access, enqueue a download or create a runnable URL.
    private inner class Matches(val rows: List<CollectionEntry>) {
        private val index = rows.mapNotNull { entry ->
            song(entry.track)?.let(::syncSongId)?.let { it to entry }
        }.groupBy({ it.first }, { it.second })

        fun one(code: String) = index[code]?.singleOrNull()

        fun tracks(value: JSONObject): List<Track>? {
            val list = value.optJSONArray("songs") ?: return null
            if (list.length() > QueueIds.LIMIT) return null
            return List(list.length()) { i ->
                val code = syncSongId(list.optJSONObject(i) ?: return null) ?: return null
                one(code)?.track ?: return null
            }
        }
    }

    private fun PersonalLibrary.applyMix(item: SyncItem, expected: SyncItem?): SyncItem? {
        val id = item.id.mixKey()
        if (id in AudioBooks.ids(app)) return null
        val current = mixes(id).singleOrNull()
        val actual = if (current != null) mix(current) ?: return null
            else edits()[id]?.let { SyncItem(item.id, it, null) }
        if (!matchesSnapshot(actual, expected)) return null
        val value = item.value
        if (value == null) {
            if (current != null) removeMix(id)
            return item
        }
        if (!value.allowed("title", "songs")) return null
        val title = value.text("title", 80)?.takeIf { it.isNotBlank() } ?: return null
        val tracks = Matches(songs()).tracks(value) ?: return null
        replaceMix(id, title, tracks.map { it.key }, item.modifiedMs)
        return mix(PersonalMix(id, title, item.modifiedMs, tracks))
    }

    private fun PersonalLibrary.applyLikes(item: SyncItem, expected: SyncItem?): SyncItem? {
        val rows = songs()
        val actual = favorites(rows, edits()["favorites"])
        if (actual == null && rows.any { it.liked } || !matchesSnapshot(actual, expected)) return null
        // Removing a snapshot from sync does not unlike music on this device.
        val value = item.value ?: return actual ?: item
        if (!value.allowed("songs")) return null
        val tracks = Matches(rows).tracks(value) ?: return null
        val keys = tracks.mapTo(hashSetOf()) { it.key }
        if (keys.size != tracks.size) return null
        replaceLikes(keys)
        return favorites(rows.map { it.copy(liked = it.track.key in keys) }, item.modifiedMs)
    }

    private fun PersonalLibrary.applyPlay(item: SyncItem, expected: SyncItem?): SyncItem? {
        val code = item.id.substringAfter('-')
        val revision = ListeningLibrary.catalogRevision.value
        if (indexRevision != revision) {
            historyIndex = songs().mapNotNull { row ->
                song(row.track)?.let(::syncSongId)?.let { it to row.track.key }
            }.groupBy({ it.first }, { it.second }).mapNotNull { (hash, keys) ->
                keys.singleOrNull()?.let { hash to it }
            }.toMap()
            indexRevision = revision
        }
        val key = historyIndex[code] ?: return null
        val entry = songs(key).singleOrNull() ?: return null
        if (song(entry.track)?.let(::syncSongId) != code) return null
        if (!matchesSnapshot(history(entry), expected)) return null
        val value = item.value
        val played = if (value == null) 0L else {
            if (!value.allowed("song", "playedAt") ||
                syncSongId(value.optJSONObject("song") ?: return null) != code) return null
            val at = value.number("playedAt", 1, 253402300799999L) ?: return null
            if (at < entry.played) return null
            at
        }
        lastPlayed(entry.track.key, played)
        return item
    }

    private suspend fun adopt(scope: String, item: SyncItem, expected: SyncItem?): SyncItem? {
        val old = LitzPlayer.state.value
        if (old.playing || old.loading || old.bookMix != null || !matchesSnapshot(queue(old), expected)) return null
        val value = item.value ?: return expected ?: item
        if (!value.allowed("index", "position", "songs", "mode", "shuffle")) return null
        val tracks = ListeningLibrary.personal(app, false, { active("queue", scope) }) {
            Matches(songs()).tracks(value)
        } ?: return null
        val slot = value.number("index", 0, tracks.lastIndex.toLong())?.toInt() ?: return null
        val position = value.number("position", 0, 604800000) ?: return null
        val mode = QueueMode.entries.firstOrNull { it.name == value.opt("mode") } ?: return null
        val duration = tracks[slot].duration * 1000L
        val deck = Deck(tracks, slot, if (duration > 0) minOf(position, duration) else position, duration, mode = mode)
        val next = if (value.has("shuffle")) {
            val raw = value.optJSONArray("shuffle") ?: return null
            if (mode != QueueMode.RANDOM || raw.length() != tracks.size) return null
            val order = tracks.indices.map { raw.opt(it) as? Int ?: return null }
            if (order.any { it !in tracks.indices } || order.distinct().size != tracks.size) return null
            deck.copy(shuffled = order.map { deck.ids[it] })
        } else deck
        // Only called after the user chose to resume this inbox item.
        val saved = withContext(Dispatchers.Main.immediate) {
            if (LitzPlayer.state.value !== old || !active("queue", scope)) return@withContext null
            LitzPlayer.adopt(app, next)
            LitzPlayer.state.value
        }
        return saved?.let(::queue)
    }

    suspend fun apply(kind: String, scope: String, item: SyncItem, expected: SyncItem?): SyncItem? {
        if (kind == "queue") return adopt(scope, item, expected)
        return ListeningLibrary.personal(app, true, { active(kind, scope) }, catalogChange = kind != "history") {
            when (kind) {
                "favorites" -> applyLikes(item, expected)
                "playlist" -> applyMix(item, expected)
                "history" -> applyPlay(item, expected)
                else -> null
            }
        }
    }
}
