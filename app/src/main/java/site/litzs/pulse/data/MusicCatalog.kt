package site.litzs.pulse.data

import android.content.Context
import android.icu.text.AlphabeticIndex
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import java.text.Collator
import java.util.Locale

internal enum class ShelfSection(val title: String) {
    MIXES("我的歌单"), ALBUMS("收藏专辑"), ARTISTS("关注歌手"), RECENT("最近播放"),
    FREQUENT("最近常听"), ADDED("最近入库")
}

internal data class ShelfPlan(
    val order: List<ShelfSection> = ShelfSection.entries.toList(),
    val hidden: Set<ShelfSection> = emptySet()
) {
    fun move(section: ShelfSection, by: Int): ShelfPlan {
        val from = order.indexOf(section)
        if (from < 0 || from + by !in order.indices) return this
        return copy(order = order.toMutableList().apply { add(from + by, removeAt(from)) })
    }
    fun show(section: ShelfSection, on: Boolean) =
        copy(hidden = if (on) hidden - section else hidden + section)
    fun save(c: Context) {
        MusicRoutes.prefs(c).edit {
            putString("shelf", order.joinToString(",") { it.name })
            putStringSet("hidden-shelves", hidden.map { it.name }.toSet())
        }
    }
    companion object {
        fun read(c: Context): ShelfPlan {
            val p = MusicRoutes.prefs(c)
            val all = ShelfSection.entries.associateBy { it.name }
            val saved = p.getString("shelf", "").orEmpty().split(',').mapNotNull(all::get)
            val hidden = p.getStringSet("hidden-shelves", emptySet()).orEmpty()
            val excluded = hidden.mapNotNull(all::get).toMutableSet()
            // Respect hidden history on an older layout until the new section is explicitly configured.
            if (ShelfSection.FREQUENT !in saved && ShelfSection.RECENT in excluded) excluded += ShelfSection.FREQUENT
            return ShelfPlan((saved + all.values).distinct(), excluded)
        }
    }
}

internal data class SongTags(val genre: String = "", val folder: String = "", val folderKey: String = "") {
    companion object {
        /** A path is only available from some SAF providers. Never display their opaque IDs. */
        fun from(uri: Uri, genre: String = ""): SongTags {
            val path = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
            val parent = path.substringBeforeLast('/', "")
            val folder = parent.substringAfterLast('/').substringAfterLast(':').trim().take(120)
            return SongTags(genre.trim().take(120), folder, if (folder.isBlank()) "" else uri.authority + "|" + parent)
        }
    }
}

internal enum class LibraryFacet(val title: String) {
    TRACK("单曲"), ALBUM("专辑"), ARTIST("歌手"), GENRE("流派"), FOLDER("文件夹"), MIX("歌单")
}
internal enum class MusicOrigin(val title: String) {
    ALL("全部"), PHONE("手机"), NAS("飞牛"), ONLINE("在线");
    fun accepts(row: CatalogSong) = when (this) {
        ALL -> true
        PHONE -> row.track.phoneAudio || row.offline
        NAS -> row.track.onNas
        ONLINE -> !row.track.phoneAudio && !row.track.onNas
    }
}
internal data class CatalogSong(val track: Track, val offline: Boolean, val tags: SongTags) {
    val source get() = when {
        track.phoneAudio -> "手机"
        track.onNas -> if (offline) "飞牛 · 已离线" else "飞牛"
        else -> track.provider
    }
}

internal data class LibraryKey(val facet: LibraryFacet, val name: String, val credit: String = "")
internal fun Track.collectionKey(kind: LibraryFacet): LibraryKey? = when (kind) {
    LibraryFacet.ALBUM -> album.musicKey().takeIf { it.isNotEmpty() }?.let { LibraryKey(kind, it, artist.musicKey()) }
    LibraryFacet.ARTIST -> artist.musicKey().takeIf { it.isNotEmpty() }?.let { LibraryKey(kind, it) }
    else -> null
}
internal data class MusicBookmark(val id: LibraryKey, val cover: Track, val pinned: Boolean) {
    val title get() = if (id.facet == LibraryFacet.ALBUM) cover.album else cover.artist
}
internal data class CoverMix(val mix: Mix, val cover: Track?)
internal class MusicHomeSnapshot(
    val liked: Int = 0, val likesCover: Track? = null,
    val mixes: List<CoverMix> = emptyList(),
    val saved: List<MusicBookmark> = emptyList(),
    val recent: List<Track> = emptyList(), val added: List<Track> = emptyList()
)
internal data class LibraryGroup(
    val id: LibraryKey, val title: String, val subtitle: String, val songs: List<Track>
)
internal enum class SongOrder(val title: String) {
    TITLE("曲名"), ARTIST("歌手"), ALBUM("专辑与曲序"), DURATION("时长从长到短")
}
internal class LibraryIndex(
    val rows: List<CatalogSong> = emptyList(),
    val groups: List<LibraryGroup> = emptyList(),
    val letters: Map<String, Int> = emptyMap()
) {
    val tracks = rows.map { it.track }
    companion object {
        /** Build on a worker thread. Android ICU includes Chinese pinyin buckets. */
        fun build(all: List<CatalogSong>, facet: LibraryFacet, origin: MusicOrigin, term: String,
                  order: SongOrder = SongOrder.TITLE): LibraryIndex {
            val needle = term.musicKey()
            val seen = all.filter { row ->
                origin.accepts(row) && (needle.isBlank() || with(row) {
                    (track.name + " " + track.artist + " " + track.album + " " + tags.genre + " " + tags.folder)
                        .musicKey().contains(needle)
                })
            }
            val index = AlphabeticIndex<Unit>(Locale.SIMPLIFIED_CHINESE).addLabels(Locale.ENGLISH).buildImmutableIndex()
            val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
            val positions = linkedMapOf<String, Int>()
            fun <T> sorted(items: List<T>, title: (T) -> String): List<T> {
                val keyed = items.map { item ->
                    val label = title(item)
                    val bucket = index.getBucket(index.getBucketIndex(label))?.label.orEmpty()
                    val letter = bucket.takeIf { it.length == 1 && it[0] in 'A'..'Z' } ?: "#"
                    Triple(letter, collator.getCollationKey(label), item)
                }.sortedWith(compareBy({ it.first == "#" }, { it.first }, { it.second }))
                return keyed.mapIndexed { i, item ->
                    positions.putIfAbsent(item.first, i)
                    item.third
                }
            }
            if (facet == LibraryFacet.TRACK) {
                val rows = when (order) {
                    SongOrder.TITLE -> sorted(seen) { it.track.name }
                    SongOrder.ARTIST -> sorted(seen) { it.track.artist }
                    SongOrder.ALBUM -> {
                        val byNumber = seen.sortedWith(compareBy(
                            { it.track.pressing.disc.toIntOrNull() ?: 1 },
                            { it.track.pressing.number.toIntOrNull() ?: Int.MAX_VALUE }))
                        sorted(byNumber) { it.track.album }
                    }
                    SongOrder.DURATION -> seen.sortedByDescending { it.track.duration }
                }
                return LibraryIndex(rows = rows, letters = positions)
            }
            val groups = seen.groupBy { row ->
                val t = row.track
                when (facet) {
                    LibraryFacet.GENRE -> LibraryKey(facet, row.tags.genre.musicKey())
                    LibraryFacet.FOLDER -> LibraryKey(facet, row.tags.folderKey.ifBlank {
                        when { t.phoneAudio -> "phone"; t.onNas -> "nas"; else -> "source:" + t.source }
                    })
                    else -> t.collectionKey(facet) ?: LibraryKey(facet, "")
                }
            }.map { (key, entries) ->
                val row = entries.first()
                val t = row.track
                val title = when (facet) {
                    LibraryFacet.ALBUM -> t.album.ifBlank { "未知专辑" }
                    LibraryFacet.ARTIST -> t.artist.ifBlank { "未知歌手" }
                    LibraryFacet.GENRE -> row.tags.genre.ifBlank { "未标注流派" }
                    else -> row.tags.folder.ifBlank {
                        when { t.phoneAudio -> "单独导入"; t.onNas -> "飞牛曲库"; else -> t.provider }
                    }
                }
                LibraryGroup(key, title, if (facet == LibraryFacet.ALBUM) t.artist else "",
                    entries.map { it.track }.let { tracks ->
                        if(facet!=LibraryFacet.ALBUM)tracks else tracks.sortedWith(compareBy(
                            {it.pressing.disc.toIntOrNull() ?: 1}, {it.pressing.number.toIntOrNull() ?: Int.MAX_VALUE}))
                    })
            }
            return LibraryIndex(groups = sorted(groups) { it.title }, letters = positions)
        }
    }
}
