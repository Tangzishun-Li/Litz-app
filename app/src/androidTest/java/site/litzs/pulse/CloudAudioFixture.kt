package site.litzs.pulse

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import site.litzs.pulse.data.AudioLane
import site.litzs.pulse.data.CloudAudioSource
import site.litzs.pulse.data.OnlineAudio

/** All calls terminate in a local interceptor. No Android credentials, DNS or account data. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CloudAudioFixture(val origin: String = "https://fast.invalid") {
    val id = "a".repeat(24)
    val original = "/edge/music/preview/" + id
    val fast = "/music/accelerated/" + id
    val discovery = "/edge/music/audio-route"
    var advertisement = """{"v":1,"enabled":true,"base":"$origin"}"""
    var status = 200
    var allowed = true
    var paired = true
    var connected = true
    var time = 100L
    var etag = "\"one\""
    var contents = "ID3".encodeToByteArray() + ByteArray(253) { it.toByte() }
    var adjust: (Response.Builder) -> Unit = {}
    var before: (String) -> Unit = {}
    val requests = CopyOnWriteArrayList<Request>()
    val statuses = CopyOnWriteArrayList<Boolean>()
    val paths get() = requests.map { it.url.encodedPath }
    private var signature = 0
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        val path = request.url.encodedPath
        val result = Response.Builder().protocol(Protocol.HTTP_1_1).message("Fixture").request(request)
        before(path)
        if (path == discovery) {
            result.code(status).body(advertisement.toResponseBody()).build()
        } else {
            val range = request.header("Range")?.removePrefix("bytes=")
            val start = range?.substringBefore('-')?.toInt() ?: 0
            val end = range?.substringAfter('-')?.toIntOrNull() ?: contents.lastIndex
            val bytes = contents.copyOfRange(start, end + 1)
            result.code(if (range == null) 200 else 206).header("Content-Type", "audio/mpeg")
                .header("Content-Length", bytes.size.toString()).body(bytes.toResponseBody())
            if (range != null) result.header("Content-Range", "bytes $start-$end/" + contents.size)
            if (etag.isNotEmpty()) result.header("ETag", etag)
            if (path == fast) adjust(result)
            result.build()
        }
    }.build()

    val session = AudioLane(
        sign = { path ->
            Request.Builder().url("https://main.invalid/edge" + path)
                .header("X-Pulse-Key", "fixture").header("X-Pulse-Time", "1")
                .header("X-Pulse-Nonce", (++signature).toString()).header("X-Pulse-Sig", path)
                .header("Cookie", "forbidden").header("Authorization", "forbidden")
                .header("X-Litz-Gate", "forbidden").build()
        },
        checkNetwork = { if (!connected) throw site.litzs.pulse.data.StreamRestricted() },
        enabled = { allowed }, paired = { paired }, report = { _, fast -> statuses.add(fast) },
        client = client, now = { time },
    )

    fun source() = CloudAudioSource(OkHttpDataSource.Factory(client).createDataSource()) { session }
    fun spec(offset: Long = 0, length: Long = C.LENGTH_UNSET.toLong()): DataSpec =
        DataSpec.Builder().setUri("litz://station/" + id).setPosition(offset).setLength(length)
            .setCustomData(OnlineAudio).setHttpRequestHeaders(mapOf("X-Other" to "never")).build()

    fun read(source: CloudAudioSource = this.source(), spec: DataSpec = this.spec()): ByteArray {
        try {
            val size = source.open(spec)
            val result = ByteArray(size.toInt())
            var position = 0
            while (position < size) {
                val n = source.read(result, position, result.size - position)
                check(n > 0)
                position += n
            }
            return result
        } finally {
            source.close()
        }
    }
}
