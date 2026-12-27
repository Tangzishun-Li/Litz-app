package site.litzs.pulse.data

import android.content.Context
import kotlin.math.abs

/** NAS routing decides where the library lives. This separate preference only compares a
 * verified recording on the relay with the normal, independently authorized online stream. */
internal enum class MatchedMode {
    AUTO, RELAY_ONLY, UNAVAILABLE;

    fun enabled(c: Context) = this != UNAVAILABLE && MusicRoutes.prefs(c).getBoolean(option, this == AUTO)

    companion object {
        private const val option = "compare-matched-audio"

        fun read(c: Context): MatchedMode = when (MusicRoutes.preference(c)) {
            RoutePreference.AUTO -> if (MusicRoutes.paired(c)) AUTO else UNAVAILABLE
            RoutePreference.ORIGINAL -> if (NasAccess.route(c) == NasRoute.RELAY &&
                NasAccess.read(c, NasRoute.RELAY) != null && NasAccess.read(c, NasRoute.HOME) == null)
                RELAY_ONLY else UNAVAILABLE
            else -> UNAVAILABLE
        }

        fun set(c: Context, enabled: Boolean) {
            MusicRoutes.prefs(c).edit().putBoolean(option, enabled).apply()
            NasAccess.notifyRoutes()
            if (!enabled) LitzPlayer.service?.reloadMatched()
        }
    }
}

internal fun Track.sameAlbumRecording(other: Track): Boolean {
    val a = originalLabel
    val b = other.originalLabel
    val id = pressing.recordingId
    val otherId = other.pressing.recordingId
    return song && other.song && a.title.isNotBlank() && a.artist.isNotBlank() && a.album.isNotBlank() &&
        a.title.musicKey() == b.title.musicKey() && a.artist.musicKey() == b.artist.musicKey() &&
        a.album.musicKey() == b.album.musicKey() && duration > 0 && other.duration > 0 &&
        abs(duration.toLong() - other.duration) <= 2L && (id.isBlank() || otherId.isBlank() || id.equals(otherId, true))
}

/** No request, URI, credential or persistent authorization in a queue occurrence. */
internal class MatchedLibrary(
    private val cache: CloudCache, private val ticket: Long, private val routes: Long, private val server: Long,
) {
    fun check() {
        if (routes != NasAccess.changes.value || server != ServiceProfile.revision.value) throw AudioRouteChanged()
        cache.verify(ticket)
    }
}

internal class MatchedSong(val online: Track, private val library: MatchedLibrary) {
    /** Recheck the actual account and receipt on the loader, including on every seek. */
    suspend fun permission(c: Context, nas: Track): (() -> Unit)? {
        library.check()
        if (!online.routeOnlineAudio || !online.sameAlbumRecording(nas) || !CloudAudioRoute.enabled(c) ||
            !MatchedMode.read(c).enabled(c) || !Seoul.supports(SettingsRepository(c).current().pairing))
            return null
        val profiles = NasAccess.library(c)
        var revision = DownloadReview.revision.value
        if (!DownloadReview.linked(c, profiles, online.key, nas)) return null
        return {
            library.check()
            if (!Part.MUSIC.enabled(c) || !CloudAudioRoute.enabled(c)) throw AudioRouteChanged()
            val updated = DownloadReview.revision.value
            if (updated != revision) {
                if (!DownloadReview.linked(c, profiles, online.key, nas)) throw AudioRouteChanged()
                revision = updated
            }
            MusicRoutes.ensureNetwork(c)
        }
    }
}
