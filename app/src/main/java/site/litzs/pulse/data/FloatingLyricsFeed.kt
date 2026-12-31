package site.litzs.pulse.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** A timed selection from the player's parsed lyrics. The window owns no playback clock. */
internal class FloatingTrackLyrics private constructor(
    private val lines: List<LyricLine>,
    private val paired: Map<Int, String>,
    private val secondary: Int,
    private val offset: Int,
    private val current: () -> Boolean,
) {
    private fun adjusted(positionMs: Long): Int? {
        if (positionMs !in 0L..Int.MAX_VALUE.toLong() || !current()) return null
        // Keep the full negative lead-in for a delayed first line.
        return (positionMs + offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** A single wake-up can bridge an explicit end or a line transition between player samples. */
    fun nextDelayMs(positionMs: Long): Long? {
        val time = adjusted(positionMs) ?: return null
        val index = LyricTimeline.index(lines, time)
        val end = lines.getOrNull(index)?.end?.takeIf { it > time }
        val next = lines.getOrNull(index + 1)?.at
        val boundary = when {
            next == null -> end ?: return null
            end == null -> next
            else -> minOf(next, end)
        }
        return (boundary.toLong() - time).coerceAtLeast(1L)
    }

    fun at(positionMs: Long, translation: Boolean): FloatingLine? {
        val time = adjusted(positionMs) ?: return null
        val line = lines.getOrNull(LyricTimeline.index(lines, time)) ?: return null
        if (line.end != null && time >= line.end) return null
        val main = line.mainText
        if (main.isBlank()) return null
        val extra = if (!translation) "" else when (secondary) {
            -1 -> line.translation.ifBlank { paired[line.at].orEmpty() }.ifBlank { line.phonetic }
            -2 -> line.translation
            -3 -> line.phonetic
            -4 -> ""
            else -> paired[line.at].orEmpty()
        }
        return FloatingLine(main, extra.takeUnless { it.isBlank() || it.trim() == main.trim() }.orEmpty())
    }

    fun withOffset(ms: Int): FloatingTrackLyrics =
        FloatingTrackLyrics(lines, paired, secondary, ms.coerceIn(-30_000, 30_000), current)

    companion object {
        fun select(
            page: WordsPage,
            preferred: Int,
            secondary: Int,
            current: () -> Boolean = { true },
        ): FloatingTrackLyrics? {
            if (page.instrumental) return null
            val versions = page.versions
            val primary = versions.getOrNull(preferred) ?: versions.firstOrNull() ?: return null
            if (primary.lines.isEmpty()) return null
            val companion = if (secondary == -1) versions.firstOrNull {
                it !== primary && it.lines.isNotEmpty() && it.label.startsWith("译词")
            } else versions.getOrNull(secondary)?.takeIf { it !== primary }
            val paired = companion?.let { LyricTimeline.pair(primary.lines, it.lines) }.orEmpty()
            return FloatingTrackLyrics(primary.lines, paired, secondary, 0, current)
        }
    }
}

internal object FloatingLyricsFeed {
    private data class Source(
        val revision: Long,
        val embedded: String?,
        val profile: Long,
        val binding: Long,
        val enabled: Boolean,
    )

    private data class Choice(val main: Int, val secondary: Int, val offset: Int)

    private fun updates(prefs: SharedPreferences, key: String): Flow<Unit> = callbackFlow {
        val fields = setOf(key, "version-name:$key", "version:$key", "sub:$key", "no-words:$key")
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed in fields) trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    fun observe(context: Context, track: Track): Flow<FloatingTrackLyrics?> {
        val app = context.applicationContext
        val owner = ServiceProfile.bindingRevision.value
        val occurrence = LitzPlayer.state.value.currentId
        return channelFlow<FloatingTrackLyrics?> {
            val prefs = SongLyrics.prefs(app)
            combine(SongLyrics.revision, SongLyrics.embedded, NasAccess.changes,
                ServiceProfile.bindingRevision, Part.revision) { revision, embedded, profile, binding, _ ->
                Source(revision, embedded?.takeIf { it.first == track.key }?.second,
                    profile, binding, Part.MUSIC.enabled(app))
            }.distinctUntilChanged().collectLatest { source ->
                // Invalidate even while a superseded provider request is still unwinding.
                fun current(): Boolean {
                    val deck = LitzPlayer.state.value
                    return source.enabled && Part.MUSIC.enabled(app) && source.binding == owner &&
                        ServiceProfile.bindingRevision.value == owner && source.profile == NasAccess.changes.value &&
                        source.revision == SongLyrics.revision.value &&
                        source.embedded == SongLyrics.embedded.value?.takeIf { it.first == track.key }?.second &&
                        deck.playing && deck.bookMix == null && deck.currentId == occurrence && deck.track == track &&
                        !prefs.getBoolean("no-words:" + track.key, false)
                }
                send(null)
                if (!current()) return@collectLatest
                val page = try {
                    SongLyrics.page(app, track)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed source must not leave the last line visible or stop playback.
                    return@collectLatest
                }
                if (!current() || page.instrumental || page.versions.isEmpty()) return@collectLatest
                var previous: Choice? = null
                var timed: FloatingTrackLyrics? = null
                updates(prefs, track.key).map {
                    Choice(SongLyrics.preferred(app, track, page.versions),
                        SongLyrics.secondary(app, track, page.versions), prefs.getInt(track.key, 0))
                }.distinctUntilChanged().collect { choice ->
                    if (previous?.main != choice.main || previous?.secondary != choice.secondary) {
                        timed = FloatingTrackLyrics.select(page, choice.main, choice.secondary, ::current)
                    }
                    previous = choice
                    send(if (current()) timed?.withOffset(choice.offset) else null)
                }
            }
        }.buffer(0).flowOn(Dispatchers.Default)
    }
}
