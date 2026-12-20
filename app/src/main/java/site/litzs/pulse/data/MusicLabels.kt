package site.litzs.pulse.data

import org.json.JSONObject

/** A recording retains the identifiers and credit returned by its source.
 * The editor only changes Litz display metadata; route checks use source labels. */
internal data class OriginalLabel(val title:String,val artist:String,val album:String)
internal data class Pressing(
    val year:String="", val credit:String="", val number:String="", val disc:String="",
    val art:String="", val embeddedCover:Boolean=false, val original:OriginalLabel?=null,
    val releaseId:String="", val recordingId:String="", val sourceCodec:String="",
    val nasAlbumArt:String=""
) {
    fun json()=JSONObject().put("year",year).put("credit",credit).put("number",number)
        .put("disc",disc).put("art",art).put("hasCover",embeddedCover)
        .put("codec",sourceCodec).put("releaseId",releaseId).put("recordingId",recordingId)
        .also { if(nasAlbumArt.isNotEmpty())it.put("nasAlbumArt",nasAlbumArt) }
        .also { j->original?.let { j.put("sourceTitle",it.title).put("sourceArtist",it.artist).put("sourceAlbum",it.album) } }

    companion object {
        val Empty=Pressing()
        fun read(j:JSONObject?):Pressing {
            if (j==null) return Empty
            return Pressing(j.optString("year"),j.optString("credit"),j.optString("number"),j.optString("disc"),
                j.optString("art").takeIf { it.matches(Regex("[0-9a-f]{64}")) }.orEmpty(),j.optBoolean("hasCover"),
                if (j.has("sourceTitle")) OriginalLabel(j.optString("sourceTitle"),j.optString("sourceArtist"),j.optString("sourceAlbum")) else null,
                j.optString("releaseId"),j.optString("recordingId"),j.optString("codec").take(12),
                j.optString("nasAlbumArt").artToken())
        }
    }
}

internal val Track.originalLabel get()=pressing.original ?: OriginalLabel(name,artist,album)
internal val Track.hasCover get()=cover.isNotBlank() || nasCover.isNotBlank() || pressing.art.isNotBlank() || pressing.embeddedCover
internal enum class LabelField(val title:String,val limit:Int=180) {
    NAME("曲名"),ARTIST("歌手"),ALBUM("专辑"),CREDIT("专辑艺人"),YEAR("年份",4),DISC("碟号",4),NUMBER("曲序",4),ART("封面",64)
}
internal fun Track.field(field:LabelField):String = when(field) {
    LabelField.NAME->name
    LabelField.ARTIST->artist
    LabelField.ALBUM->album
    LabelField.CREDIT->pressing.credit
    LabelField.YEAR->pressing.year
    LabelField.DISC->pressing.disc
    LabelField.NUMBER->pressing.number
    LabelField.ART->pressing.art
}
internal data class LabelRow(val track:Track,val locked:Set<LabelField> = emptySet(),val sidecar:Boolean=false,
    val source:String="",val changed:Long=0) {
    fun change(input:Map<LabelField,String>,newLocks:Set<LabelField> = locked,fill:Boolean=false,
               origin:String="手动整理",release:String="",recording:String=""):LabelChange? {
        val values=input.filter { (field,value)->
            field !in (locked intersect newLocks) && value.trim()!=track.field(field) &&
                (!fill || value.isNotBlank() && track.field(field).isBlank() && (field!=LabelField.ART || !track.hasCover))
        }.mapValues { it.value.trim() }
        values.forEach { (k,v) ->
            require(v.length<=k.limit && v.none(Char::isISOControl)) { "字段内容不合法" }
            if (k==LabelField.ART) require(v.isEmpty() || v.matches(Regex("[0-9a-f]{64}")))
            if (k in listOf(LabelField.YEAR,LabelField.NUMBER,LabelField.DISC)) require(v.isBlank() || v.all(Char::isDigit))
            if (k==LabelField.NAME)require(v.isNotBlank()) { "请保留曲名" }
        }
        if (values.isEmpty() && newLocks==locked) return null
        fun field(f:LabelField)=values[f] ?: track.field(f)
        val next=track.copy(name=field(LabelField.NAME),artist=field(LabelField.ARTIST),album=field(LabelField.ALBUM),
            pressing=track.pressing.copy(year=field(LabelField.YEAR),credit=field(LabelField.CREDIT),disc=field(LabelField.DISC),
                number=field(LabelField.NUMBER),art=field(LabelField.ART),original=track.originalLabel,
                releaseId=release.ifBlank { track.pressing.releaseId },recordingId=recording.ifBlank {track.pressing.recordingId}))
        return LabelChange(this,next,newLocks,values.keys,origin)
    }
}
internal data class LabelChange(val before:LabelRow,val after:Track,val locks:Set<LabelField>,val fields:Set<LabelField>,val source:String)
internal data class LabelBatch(val id:Long,val at:Long,val source:String,val count:Int)
internal class LabelConflict:IllegalStateException("曲库已变动，请重新预览")

internal object CreditRules {
    private val split=Regex("""(?i)\s*(?:[;；、]|(?:\s+(?:feat\.?|ft\.?|featuring|&|×|/)\s+))\s*""")
    /** Explicitly separated performers only; names such as AC/DC without separators stay whole. */
    fun artists(artist:String)=artist.trim().split(split).map(String::trim)
        .filter(String::isNotEmpty).distinctBy { it.musicKey() }
    fun normalize(artist:String)=artists(artist).joinToString("、")
    private val terms=Regex("""(?i)(?<![a-z])(live|remix|acoustic|instrumental|demo|mix|version|edit|cover|remaster(?:ed)?|karaoke|radio|unplugged|sped\s+up|slowed)(?![a-z])|现场|伴奏|翻唱|混音|重制|不插电|纯音乐|加速|慢速|演唱会""")
    fun editions(title:String)=terms.findAll(title.musicKey()).map { it.value }.toSet()
    fun sameEdition(title:String,other:String)=editions(title)==editions(other)
    fun albumKey(t:Track) = t.album.musicKey() to t.pressing.credit.ifBlank { t.artist }.musicKey()
}
