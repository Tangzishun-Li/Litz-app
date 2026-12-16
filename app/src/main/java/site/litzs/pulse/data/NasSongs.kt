package site.litzs.pulse.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A synthetic view of the NAS, ordered by its song index, never by folders.
 * Server playlists keep duplicates. Only this synthetic collection requires unique IDs. */
internal fun NasPage.followedBy(next: NasPage): NasPage {
    if (!more || next.songPage != songPage + 1 || next.groups.isNotEmpty())
        throw NasError("歌曲列表顺序已变化，请刷新")
    if (tracks.size + next.tracks.size > QueueIds.LIMIT)
        throw NasError("列表超过 20,000 首，可分批选择歌曲")
    val keys = tracks.mapTo(HashSet()) { it.key }
    if (next.tracks.any { !keys.add(it.key) })
        throw NasError("读取期间曲库有变化，请刷新。已显示的歌曲仍可播放")
    return NasPage(tracks = tracks + next.tracks, more = next.more, songPage = next.songPage)
}

internal suspend fun NasPage.moreSongs(c: Context, profile: NasProfile, revision: Long): NasPage =
    withContext(Dispatchers.IO) {
        if (revision != NasAccess.changes.value) throw NasError("连接已更换，请重新打开曲库")
        val (source, batch) = NasAccess.page(c, NasMusic(profile), NasList.TRACKS, songPage + 1)
        ensureActive()
        if (source.profile.identity != profile.identity || revision != NasAccess.changes.value ||
            !Part.MUSIC.enabled(c)) throw NasError("连接已切换，请刷新歌曲列表")
        followedBy(batch)
    }

/** Extend a playing queue only while it consists of the same occurrences in
 * the same order. Replaying the same titles creates different occurrence IDs. */
internal class NasQueueTail(private val ids: List<Long>, private val first: List<Track>) {
    fun matches(deck: Deck): Boolean = ids.isNotEmpty() && deck.ids == ids &&
        deck.songs.size == first.size && first.indices.all { deck.songs[it].key == first[it].key }
    fun append(c: Context, songs: List<Track>): QueueChange? {
        if (!matches(LitzPlayer.state.value) || !Part.MUSIC.enabled(c) ||
            songs.size <= first.size || first.indices.any { songs[it].key != first[it].key }) return null
        return LitzPlayer.append(c, songs.drop(first.size))
    }
}
