package site.litzs.pulse.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import site.litzs.pulse.reader.cast.ReadingAddress

private val types = setOf("epub", "txt", "cbz", "pdf", "mp3", "flac", "wav", "m4a", "ogg", "aac", "opus")
private const val LIMIT = 4L * 1024 * 1024 * 1024

// Keep the physical LAN selected by readingLinks even on API 26–27. Never
// switch to the default route if the link disappears during file selection.
internal fun lanNetwork(context: Context, handle: Long): Network {
    require(handle != 0L)
    if (Build.VERSION.SDK_INT >= 28) return Network.fromNetworkHandle(handle)
    val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    @Suppress("DEPRECATION") // Only used below API 28.
    return manager.allNetworks.first { it.networkHandle == handle }
}

/** Capabilities never go in a URL, saved state, log or remote control request. */
internal class LanPeer private constructor(
    val ip: Inet4Address, val port: Int, val receiving: Boolean, val ext: String,
    val token: ByteArray, val certificate: X509Certificate
) {
    fun accepts(local: ReadingAddress) = local.networkHandle != 0L && local.accepts(ip) &&
        local.ip.address.take(3) == ip.address.take(3)

    companion object {
        fun parse(code: String): LanPeer? = runCatching {
            require(code.length in 64..2048)
            val f = code.split('|')
            require(f.size == 7 && f[0] == "LZ1" && f[3] in setOf("S", "R") && f[4] in types)
            val octets = f[1].split('.')
            require(octets.size == 4)
            val bytes = octets.map {
                val v = it.toInt()
                require(v in 0..255 && v.toString() == it)
                v.toByte()
            }.toByteArray()
            val ip = InetAddress.getByAddress(bytes) as Inet4Address
            val port = f[2].toInt()
            require(ip.isSiteLocalAddress && port in 1024..65535 && port.toString() == f[2])
            val token = Base64.getUrlDecoder().decode(f[5])
            require(token.size == 32)
            val der = Base64.getUrlDecoder().decode(f[6])
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(der.inputStream()) as X509Certificate
            require(cert.encoded.contentEquals(der))
            cert.checkValidity()
            cert.verify(cert.publicKey)
            require(cert.subjectAlternativeNames?.any { it.size == 2 && it[0] == 7 && it[1] == f[1] } == true)
            LanPeer(ip, port, f[3] == "S", f[4], token, cert)
        }.getOrNull()
    }
}

/** Each chunk has a big-endian u32 length. Zero terminates the file before SHA-256. */
internal object LanFrames {
    fun send(source: InputStream, out: DataOutputStream, expected: Long? = null, progress: (Long) -> Unit) {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var bytes = 0L
        while (true) {
            val size = source.read(buffer)
            if (size < 0) break
            bytes += size
            require(size > 0 && bytes <= LIMIT)
            progress(bytes)
            out.writeInt(size)
            out.write(buffer, 0, size)
            hash.update(buffer, 0, size)
        }
        require(bytes > 0 && (expected == null || expected == bytes))
        out.writeInt(0)
        out.write(hash.digest())
        out.flush()
    }

    fun receive(input: DataInputStream, output: OutputStream, progress: (Long) -> Unit) {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var bytes = 0L
        while (true) {
            val size = input.readInt()
            if (size == 0) break
            require(size in 1..buffer.size)
            bytes += size
            require(bytes <= LIMIT)
            input.readFully(buffer, 0, size)
            progress(bytes)
            hash.update(buffer, 0, size)
            output.write(buffer, 0, size)
        }
        val expected = ByteArray(32)
        input.readFully(expected)
        require(bytes > 0 && MessageDigest.isEqual(expected, hash.digest()))
        output.flush()
    }
}

internal class LanTransfer : Closeable {
    private val stopped = AtomicBoolean()
    @Volatile private var socket: Socket? = null
    @Volatile private var received: RandomAccessFile? = null
    @Volatile var bytes = 0L
        private set

    private fun checkProgress(count: Long) {
        check(!stopped.get())
        bytes = count
    }

    fun exchange(context: Context, local: ReadingAddress, peer: LanPeer, source: Uri?) {
        require(peer.accepts(local) && peer.receiving == (source == null))
        var expected: Long? = null
        if (source != null) {
            require(source.scheme == "content")
            context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { row ->
                require(row.moveToFirst() && row.getString(0).substringAfterLast('.', "").lowercase() == peer.ext)
                if (!row.isNull(1)) expected = row.getLong(1).also { require(it in 1L..LIMIT) }
            } ?: error("文件无法读取")
        }
        val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("transfer", peer.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        lanNetwork(context, local.networkHandle).socketFactory.createSocket().use { raw ->
            socket = raw
            checkProgress(0)
            raw.soTimeout = 12000
            raw.connect(InetSocketAddress(peer.ip, peer.port), 6000)
            require(raw.localAddress == local.ip)
            val ssl = tls.socketFactory.createSocket(raw, requireNotNull(peer.ip.hostAddress), peer.port, true) as SSLSocket
            ssl.use {
                it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.enabledProtocols = it.supportedProtocols.filter { v -> v == "TLSv1.2" || v == "TLSv1.3" }.toTypedArray()
                it.startHandshake()
                require(MessageDigest.isEqual(it.session.peerCertificates.first().encoded, peer.certificate.encoded))
                val out = DataOutputStream(it.outputStream.buffered())
                val input = DataInputStream(it.inputStream.buffered())
                out.write(peer.token)
                out.flush()
                require(input.readUnsignedByte() == 1)
                if (source == null) {
                    val tmp = File.createTempFile("lan-", ".tmp", context.cacheDir)
                    // Android keeps the open descriptor valid after unlink. A killed
                    // process cannot strand a partly downloaded book in the cache.
                    val file = RandomAccessFile(tmp, "rw")
                    received = file
                    try {
                        check(tmp.delete())
                        checkProgress(0)
                        LanFrames.receive(input, object : OutputStream() {
                            override fun write(b: Int) = file.write(b)
                            override fun write(b: ByteArray, off: Int, len: Int) = file.write(b, off, len)
                        }, ::checkProgress)
                        file.fd.sync()
                        checkProgress(bytes)
                        out.writeByte(1)
                        out.flush()
                    } catch (e: Exception) {
                        file.close()
                        if (tmp.exists()) tmp.delete()
                        throw e
                    }
                } else {
                    requireNotNull(context.contentResolver.openInputStream(source)).use { file ->
                        LanFrames.send(file, out, expected, ::checkProgress)
                    }
                    require(input.readUnsignedByte() == 1)
                }
            }
        }
    }

    fun save(context: Context, uri: Uri) {
        require(uri.scheme == "content")
        val file = requireNotNull(received)
        file.seek(0)
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
            val buffer = ByteArray(65536)
            var copied = 0L
            while (copied < bytes) {
                check(!stopped.get())
                val n = file.read(buffer)
                require(n > 0)
                output.write(buffer, 0, n)
                copied += n
            }
            check(copied == bytes)
        }
        close()
    }

    override fun close() {
        stopped.set(true)
        runCatching { socket?.close() }
        runCatching { received?.close() }
    }
}
