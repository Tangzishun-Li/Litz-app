package site.litzs.pulse.data

import java.io.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.*
import javax.crypto.*
import javax.crypto.spec.*
import kotlinx.coroutines.*

/**
 * Litz archive v1. The outer ZIP contains one opaque stream. Protect each bounded segment
 * with an independent AES-GCM invocation, binding its position and length. An authenticated
 * empty segment is mandatory at EOF. No cleartext is exposed to importers before all tags pass.
 * The random 128-bit salt derives a fresh key per file. The 96-bit nonce is prefix + counter.
 */
internal object ArchiveCipher {
    private const val CHUNK=256*1024
    private const val MAX=16L*1024*1024*1024
    private const val MAGIC="LITZBAK1"
    private const val NAME="litz-v1.enc"
    private fun derive(password:CharArray,header:ByteArray):SecretKey {
        require(password.size in 10..256)
        val spec=PBEKeySpec(password,header.copyOfRange(8,24),600000,256)
        try{
            val raw=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try{SecretKeySpec(raw,"AES")}finally{raw.fill(0)}
        }finally{spec.clearPassword()}
    }
    // The library index wraps one random 256-bit key using the password KDF above.
    // Derive a separate AES key per immutable book, including a fresh salt and domain.
    private fun choose(password: CharArray, header: ByteArray, master: ByteArray?): SecretKey {
        if (master == null) return derive(password, header)
        require(master.size == 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(master, "HmacSHA256"))
        mac.update("litz-book-v1".toByteArray())
        val raw = mac.doFinal(header)
        return try { SecretKeySpec(raw, "AES") } finally { raw.fill(0) }
    }

    private fun cipher(key:SecretKey,header:ByteArray,i:Int,n:Int,mode:Int):Cipher {
        val nonce=ByteBuffer.allocate(12).put(header,24,8).putInt(i).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply{
            init(mode,key,GCMParameterSpec(128,nonce))
            updateAAD(header)
            updateAAD(ByteBuffer.allocate(8).putInt(i).putInt(n).array())
        }
    }
    private class Sink(val stream:DataOutputStream,val key:SecretKey,val header:ByteArray,val job:Job):OutputStream() {
        private var index=0
        private var total=0L
        override fun write(b:Int){write(byteArrayOf(b.toByte()))}
        override fun write(b:ByteArray,off:Int,len:Int){
            var p=off
            val end=off+len
            while(p<end){
                val n=minOf(CHUNK,end-p)
                emit(b,p,n)
                p+=n
            }
        }
        private fun emit(data:ByteArray,start:Int,n:Int){
            job.ensureActive()
            total+=n
            require(total<=MAX && index<Int.MAX_VALUE)
            val b=cipher(key,header,index++,n,Cipher.ENCRYPT_MODE).doFinal(data,start,n)
            stream.writeInt(n)
            stream.write(b)
        }
        fun finish(){emit(byteArrayOf(0),0,0);stream.flush()}
    }

    suspend fun seal(out:OutputStream,password:CharArray,master:ByteArray?=null,content:suspend (ZipOutputStream)->Unit)=withContext(Dispatchers.IO){
        val header=ByteArray(32).also{SecureRandom().nextBytes(it);MAGIC.toByteArray().copyInto(it)}
        val key=choose(password,header,master)
        ZipOutputStream(out.buffered()).use { envelope->
            envelope.setLevel(Deflater.NO_COMPRESSION)
            envelope.putNextEntry(ZipEntry(NAME))
            envelope.write(header)
            val sink=Sink(DataOutputStream(envelope),key,header,coroutineContext.job)
            ZipOutputStream(sink.buffered(CHUNK)).use { clear->
                clear.setLevel(Deflater.BEST_SPEED)
                content(clear)
            }
            sink.finish()
            envelope.closeEntry()
        }
    }

    /** target is always a disposable private file. Do not parse until this method returns. */
    suspend fun open(src:InputStream,target:File,password:CharArray,master:ByteArray?=null,limit:Long=MAX)=withContext(Dispatchers.IO){
        try{
            ZipInputStream(src.buffered()).use { envelope->
                require(envelope.nextEntry?.name==NAME)
                authenticate(DataInputStream(envelope), target, password, master, limit, Int.MAX_VALUE)
                require(envelope.nextEntry==null)
            }
        } catch(t:Throwable) {target.delete();throw t}
    }

    // The single-book flow validates the ZIP directory before opening its entry.
    // Reuse restore's tag checks and key selection. Never export the index key.
    suspend fun openApprovalEntry(entry: InputStream, target: File, password: CharArray,
                                  master: ByteArray?, limit: Long): ByteArray? =
        withContext(Dispatchers.IO) {
            try {
                val key = authenticate(DataInputStream(entry), target, password, master, limit, 4096)
                if (master != null) key.encoded else null
            } catch (t: Throwable) {
                target.delete()
                throw t
            }
        }

    private suspend fun authenticate(
        stream: DataInputStream, target: File, password: CharArray, master: ByteArray?,
        limit: Long, maxSegments: Int,
    ): SecretKey {
        val context = currentCoroutineContext()
        val header=ByteArray(32).also{stream.readFully(it)}
        require(header.copyOf(8).contentEquals(MAGIC.toByteArray()))
        val key=choose(password,header,master)
        var seq=0
        var total=0L
        target.outputStream().buffered().use { dst->
            while(true){
                context.ensureActive()
                val n=stream.readInt()
                require(n in 0..CHUNK && seq<maxSegments)
                total+=n
                require(total<=limit && total<=MAX)
                val data=ByteArray(n+16).also{stream.readFully(it)}
                val chunk=cipher(key,header,seq++,n,Cipher.DECRYPT_MODE).doFinal(data)
                if(n==0)break
                try{dst.write(chunk)}finally{chunk.fill(0)}
            }
        }
        require(stream.read() == -1)
        return key
    }
}
