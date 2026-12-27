package site.litzs.pulse.data

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.id3.BinaryFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import java.nio.charset.Charset
import java.util.Locale

/** The extractor's selected stream, not a guess from the title or the Bluetooth sink. */
internal data class PlayingFormat(
    val key:String, val codec:String, val container:String, val sampleRate:Int,
    val channels:Int, val bitrate:Int, val seekable:Boolean, val route:String, val delivery:String,
) {
    val fields get() = listOfNotNull(
        container.takeIf { it.isNotBlank() && it!=codec },
        bitrate.takeIf { it>0 }?.let { ((it+500L)/1000).toString()+" kbps" },
        sampleRate.takeIf { it>0 }?.let { it.toString()+" Hz" },
        when(channels) { 2 -> "立体声"; 1 -> "单声道"; else -> if (channels>0) "$channels 声道" else null }
    )

    /** Friendly label from the selected stream's actual codec and bitrate, never from sample rate alone. */
    fun qualityLabel(): String {
        val kbps = bitrate.takeIf { it > 0 }?.let { (it + 500) / 1000 }
        val format = codec.trim().ifBlank { container.trim().ifBlank { "格式未声明" } }
        return listOfNotNull(format, audioQualityLabel(codec, bitrateKbps = kbps), kbps?.let { "$it kbps" })
            .joinToString(" · ")
    }
}

private val losslessAudioCodecs = setOf(
    "FLAC", "ALAC", "PCM", "LINEARPCM", "LPCM", "APE", "WAVPACK", "WV",
    "TTA", "TAK", "MLP", "TRUEHD", "DSD", "SHORTEN",
)
private val lossyAudioCodecs = setOf(
    "MP3", "MPEG", "AAC", "HEAAC", "VORBIS", "OPUS", "WMA", "AT9", "AC3", "EAC3", "AMR",
    "ATRAC", "DTS", "MUSEPACK", "MPC",
)

internal fun isLosslessAudioFormat(vararg names: String): Boolean = names.any { raw ->
    formatName(raw) in losslessAudioCodecs
}

private fun formatName(raw: String?): String =
    raw.orEmpty().trim().uppercase(Locale.ROOT).removePrefix("AUDIO/").removePrefix("X-")
        .substringBefore('/').substringBefore(';')

/**
 * Quality labels follow the actual codec first. A container name (WAV, AIFF-C,
 * OGG, M4A...) is never evidence of lossless audio and cannot turn a lossy codec
 * into a lossless label. Missing/unknown codecs fall back to bitrate or remain
 * undeclared rather than guessing from the container.
 */
@Suppress("UNUSED_PARAMETER")
internal fun audioQualityLabel(codec: String?, container: String? = null, bitrateKbps: Int? = null): String {
    val name = formatName(codec)
    if (name in losslessAudioCodecs) return "无损音频"
    if (name in lossyAudioCodecs) return qualityFromBitrate(bitrateKbps, "压缩音频")
    return qualityFromBitrate(bitrateKbps, "音质未声明")
}

private fun qualityFromBitrate(bitrateKbps: Int?, fallback: String): String = when {
    bitrateKbps != null && bitrateKbps >= 256 -> "高品质音频"
    bitrateKbps != null && bitrateKbps > 0 -> "标准音质"
    else -> fallback
}

@androidx.annotation.OptIn(UnstableApi::class)
internal object MusicProbe {
    fun selected(tracks: Tracks): Format? {
        for (group in tracks.groups) {
            if (group.type!=C.TRACK_TYPE_AUDIO || !group.isSelected) continue
            for (i in 0 until group.length) if (group.isTrackSelected(i)) return group.getTrackFormat(i)
        }
        return null
    }

    fun encoding(mime:String?):String = when(mime?.lowercase()) {
        "audio/mp4a-latm","audio/aac"->"AAC"
        "audio/mpeg"->"MP3"
        "audio/x-flac"->"FLAC"
        "audio/alac","audio/x-alac"->"ALAC"
        "audio/x-aiff","audio/aiff"->"AIFF"
        "audio/ape","audio/x-ape"->"APE"
        "audio/mp4"->"M4A"
        "audio/raw"->"PCM"
        "audio/x-wav","audio/wav"->"WAV"
        "audio/vorbis" -> "Vorbis"
        "audio/opus" -> "Opus"
        "audio/ogg" -> "Ogg"
        else -> mime.orEmpty().substringAfter('/').uppercase()
    }

    /** An extension can identify a container but doesn't always specify the codec. */
    fun catalog(suffix:String,mime:String):String=when(suffix.lowercase()) {
        "mp3" -> "MP3"
        "flac" -> "FLAC"
        "opus" -> "Opus"
        "aac" -> "AAC"
        "m4a" -> "M4A"
        "ogg","oga" -> "Ogg"
        "wav" -> "WAV"
        else->encoding(mime).takeIf {it in setOf("WAV","MP3","FLAC","Opus","Vorbis","Ogg","AAC","M4A")}.orEmpty()
    }
    fun delivery(reported:String,received:String):String {
        if (reported.isBlank())return "飞牛 · 请求原音"
        if (reported in setOf("WAV","M4A","Ogg") || received.isBlank())return "库内 $reported · 请求原音"
        if (reported==received)return "库内及当前编码均为 $reported"
        return "库内 $reported → 当前 $received · 编码有变化"
    }

    fun describe(t:Track,format:Format,route:NasRoute?,offline:Boolean,seekable:Boolean,matchedOnline:Boolean=false):PlayingFormat {
        val label=when {
            offline -> "手机副本"
            t.phoneAudio -> "手机文件"
            matchedOnline -> "网易云 · 原线路"
            t.onNas -> route?.label ?: "飞牛"
            else -> t.provider
        }
        val method=when {
            offline -> "离线播放"
            t.phoneAudio -> "读取原文件"
            matchedOnline -> "同曲择快播放 · 在线音频"
            t.onNas -> delivery(t.pressing.sourceCodec,encoding(format.sampleMimeType))
            else -> "在线音频 · 来源未声明转码状态"
        }
        return PlayingFormat(t.key,encoding(format.sampleMimeType).ifBlank { "未知编码" },
            encoding(format.containerMimeType),format.sampleRate,format.channelCount,format.bitrate,
            seekable,label,method)
    }

    /** ID3 USLT: text encoding, ISO language, terminated descriptor, payload. */
    fun unsynced(data:ByteArray):String? {
        if (data.size !in 6..LyricTimeline.LIMIT) return null
        val charset: Charset=when (data[0].toInt()) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> return null
        }
        val span=if (data[0].toInt() in 1..2) 2 else 1
        var i=4
        while (i+span<=data.size) {
            if(data[i].toInt()==0 && (span==1 || data[i+1].toInt()==0)) {
                return String(data,i+span,data.size-i-span,charset).trim('\u0000','\uFEFF',' ','\r','\n')
            }
            i+=span
        }
        return null
    }
    private val labels=setOf("LYRICS","UNSYNCEDLYRICS","UNSYNCED LYRICS","SYNCEDLYRICS","LRC","USLT")
    fun embedded(tags:Metadata?):String? {
        if (tags==null) return null
        for(i in 0 until minOf(tags.length(),1024)) {
            val text=when(val entry=tags.get(i)) {
                is VorbisComment -> entry.value.takeIf { entry.key.uppercase() in labels }
                is TextInformationFrame -> entry.values.firstOrNull()?.takeIf {
                    entry.id in labels || entry.description?.uppercase() in labels
                }
                is BinaryFrame -> if(entry.id=="USLT" || entry.id=="ULT") unsynced(entry.data) else null
                else -> null
            }
            if(!text.isNullOrBlank() && text.length<=LyricTimeline.LIMIT) return text
        }
        return null
    }
}
