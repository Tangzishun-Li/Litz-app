package site.litzs.pulse.data

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource

/** FLAC metadata blocks (RFC 9639 §8). A PICTURE may precede every sample
 * by several MiB. Replace that block with equally long PADDING in the player
 * only. Frame offsets, seek tables, tags, samples and the remote file stay put. */
internal object FlacLead {
    const val WINDOW = 32768
    private const val LARGE = 192 * 1024
    class Jump(val header: Int, val resume: Int)

    fun picture(bytes: ByteArray, total: Long): Jump? {
        if (bytes.size<46 || total<=bytes.size || bytes[0]!=102.toByte() || bytes[1]!=76.toByte() ||
            bytes[2]!=97.toByte() || bytes[3]!=67.toByte()) return null
        fun octet(i:Int)=bytes[i].toInt() and 255
        var at=4
        repeat(64) {
            if (at>bytes.size-4) return null
            val type=octet(at) and 127
            val n=(octet(at+1) shl 16) or (octet(at+2) shl 8) or octet(at+3)
            if (at==4 && (type!=0 || n!=34) || at!=4 && type==0 || type>6) return null
            val next=at+4+n
            if (next>=total) return null
            if (type==6 && n>=LARGE) return Jump(at,next)
            if (octet(at) and 128 != 0) return null
            at=next
        }
        return null
    }
}

/** Bounded prefix + one authenticated continuation. Never keep the complete
 * picture, audio or signed playback request in a cache. Only relay playback
 * opts in. Normal seeks, local files, copies and other codecs are untouched. */
@UnstableApi
internal class RelayAudioSource(private val source: DataSource) : DataSource by source {
    private var lead:ByteArray?=null
    private var used=0
    private var padding=0
    private var combinedLength: Long? = null

    // Preserve media metadata for the decoder and matched-stream MIME check. The internal
    // validators and delivery headers are consumed below this boundary.
    override fun getResponseHeaders(): Map<String, List<String>> {
        val headers = java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER)
        for ((name, values) in source.responseHeaders) {
            when (name.lowercase()) {
                "content-type", "content-length", "content-range", "accept-ranges" -> headers[name] = values
            }
        }
        // After a successful probe the 206 describes only the tail. The caller reads a
        // complete stream, even after it has consumed the buffered lead and padding.
        combinedLength?.let { total ->
            headers.remove("Content-Range")
            headers["Content-Length"] = listOf(total.toString())
        }
        return headers
    }

    private fun header(name:String) = source.responseHeaders.entries
        .firstOrNull { it.key.equals(name,true) }?.value?.firstOrNull()
    private fun validator()=header("ETag")?.takeUnless { it.startsWith("W/") } ?: header("Last-Modified")
    // Retry once without Range only when the server does not implement the probe.
    // Authentication and transport failures must reach the regular player policy.
    private fun unsupported(status:Int)=status==400 || status==416 || status==501
    private fun ordinary(spec:DataSpec):Long {
        source.close()
        return source.open(spec)
    }
    override fun open(dataSpec: DataSpec):Long {
        combinedLength = null
        lead=null;used=0;padding=0
        val flac = dataSpec.customData === FlacLead || (dataSpec.customData as? DeliveryStream)?.flac == true
        if(!flac || dataSpec.position!=0L || dataSpec.length!=C.LENGTH_UNSET.toLong() ||
            dataSpec.httpMethod!=DataSpec.HTTP_METHOD_POST ||
            dataSpec.httpRequestHeaders["X-Litz-Gate"].isNullOrBlank() || dataSpec.uri.scheme!="https")
            return source.open(dataSpec)
        val limit=FlacLead.WINDOW
        val size=try {
            source.open(dataSpec.buildUpon().setLength(limit.toLong()).build())
        } catch(e:HttpDataSource.InvalidResponseCodeException) {
            if(!unsupported(e.responseCode))throw e
            return ordinary(dataSpec)
        }
        val total=header("Content-Range")?.removePrefix("bytes 0-"+(limit-1)+"/")?.toLongOrNull()
        val stamp=validator()
        if(size!=limit.toLong() || total==null || total<=limit || stamp.isNullOrBlank() ||
            header("Content-Range")!="bytes 0-"+(limit-1)+"/"+total ||
            !header("Content-Encoding").isNullOrBlank() && header("Content-Encoding")!="identity")
            return ordinary(dataSpec)
        val bytes=ByteArray(limit)
        var cursor=0
        while(cursor<limit) {
            val n=source.read(bytes,cursor,limit-cursor)
            if(n<=0)return ordinary(dataSpec)
            cursor+=n
        }
        val jump=FlacLead.picture(bytes,total)
        val resume=jump?.resume ?: limit
        source.close()
        val remaining=try {
            source.open(dataSpec.subrange(resume.toLong()))
        } catch(e:HttpDataSource.InvalidResponseCodeException) {
            if(!unsupported(e.responseCode))throw e
            return ordinary(dataSpec)
        }
        if (remaining!=total-resume || header("Content-Range")!="bytes "+resume+"-"+(total-1)+"/"+total ||
            stamp!=validator() || !header("Content-Encoding").isNullOrBlank() && header("Content-Encoding")!="identity")
            return ordinary(dataSpec)
        if(jump!=null) {
            val marker=jump.header
            bytes[marker]=((bytes[marker].toInt() and 128) or 1).toByte()
            lead=bytes.copyOf(marker+4)
            padding=resume-marker-4
        } else lead=bytes
        combinedLength = total
        return total
    }

    override fun read(buffer:ByteArray, offset:Int, length:Int):Int {
        if(length==0)return 0
        val prefix=lead
        if(prefix!=null) {
            val n=minOf(prefix.size-used,length)
            prefix.copyInto(buffer,offset,used,used+n)
            used+=n
            if(used==prefix.size)lead=null
            return n
        }
        if(padding>0) {
            val n=minOf(length,padding)
            buffer.fill(0,offset,offset+n)
            padding-=n
            return n
        }
        return source.read(buffer,offset,length)
    }
    override fun close() {
        combinedLength = null
        lead=null;used=0;padding=0
        source.close()
    }
}
