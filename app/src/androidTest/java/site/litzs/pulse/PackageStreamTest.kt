package site.litzs.pulse

import android.content.ContextWrapper
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import site.litzs.pulse.data.*

/** Opt-in local integration. The host supplies a newer signed release to a disposable offline emulator.
 * The hosted debug variant is deliberately older than the unsigned release (both use a disposable key).
 */
class PackageStreamTest {
    @Test fun offlineReleaseSwitchAndVerify() {
        val args = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(args.getString("assetFixture") == "1")
        val driver = InstrumentationRegistry.getInstrumentation()
        val c = driver.targetContext
        check(Build.HARDWARE in setOf("goldfish","ranchu"))
        check(android.provider.Settings.Global.getInt(c.contentResolver,"airplane_mode_on")==1)
        @Suppress("DEPRECATION")
        val installed = c.packageManager.getPackageInfo(c.packageName,0).versionCode
        check(installed in setOf(1,18) && !ServiceProfile.routes.ready)
        repeat(2) {
            val scope = UUID.randomUUID()
            val pending = File(c.cacheDir, "update-parts/$scope")
            val install = File(c.cacheDir, "install/$scope")
            check(pending.mkdirs())
            try {
                check(install.mkdirs())
                try {
                    stream(scope, pending, install)
                } finally {
                    check(install.deleteRecursively())
                }
            } finally {
                check(pending.deleteRecursively())
            }
        }
    }

    private fun stream(scope: UUID, pending: File, install: File) {
        val driver = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val c = driver.targetContext
        val fixture = File(pending, "fixture-for-upgrade.apk")
        val target = checkNotNull(args.getString("targetVersion"))
        val preview = checkNotNull(LitzVersion.read(target)).channel != null
        val sha = MessageDigest.getInstance("SHA-256")
        ParcelFileDescriptor.AutoCloseInputStream(
            driver.uiAutomation.executeShellCommand("cat /data/local/tmp/litz-test-next.apk")
        ).use { input ->
            java.security.DigestInputStream(input,sha).use { stream -> fixture.outputStream().use { stream.copyTo(it) } }
        }
        val digest = sha.digest().joinToString("") { "%02x".format(it) }
        assertEquals(args.getString("targetDigest"), digest)
        val total = fixture.length()
        val prefix = 5L * 1024 * 1024 + 3571
        check(total > prefix * 2)
        // Use a second hosted certificate to distinguish identity validation
        // from a checksum or version error. No private APK or keystore is used.
        if (args.getString("secondSigner") == "1") {
            val wrong = File(pending, "different-signer.apk")
            try {
                ParcelFileDescriptor.AutoCloseInputStream(
                    driver.uiAutomation.executeShellCommand("cat /data/local/tmp/litz-alt-signer.apk")
                ).use { input -> wrong.outputStream().use { input.copyTo(it) } }
                @Suppress("DEPRECATION")
                val alternative = requireNotNull(c.packageManager.getPackageArchiveInfo(wrong.absolutePath,0))
                assertEquals(c.packageName, alternative.packageName)
                assertEquals(target, alternative.versionName)
                val error = assertThrows(IllegalArgumentException::class.java) { Releases.verify(c, wrong, target, previewSelected = preview) }
                assertEquals("安装包签名不一致",error.message)
                assertThrows(IllegalArgumentException::class.java) { Releases.verify(c, fixture, "0.0") }
            } finally {
                wrong.delete()
            }
        }
        val release = Release(target, Releases.PAGE + "/download/v$target/Litz-$target.apk", digest, total, 123)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val problem = AtomicReference<Throwable?>()
        val worker = thread(isDaemon=true) {
            try {
                for (index in 0..2) {
                    server.accept().use { socket ->
                        socket.soTimeout=8000
                        val input = socket.getInputStream().bufferedReader()
                        val headers=generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        val range = headers.firstOrNull { it.startsWith("Range:",ignoreCase=true) }
                        val out = socket.getOutputStream()
                        val start = if(index==2) prefix else 0L
                        assertEquals(if(index==2) "bytes=$prefix-" else null,range?.substringAfter(": ")?.trim())
                        assertEquals(index==0,headers.any { it.startsWith("X-Pulse-Sig:",ignoreCase=true) })
                        val status = if (index==2) "206 Partial Content\r\nContent-Range: bytes "+prefix+"-"+(total-1)+"/"+total else "200 OK"
                        out.write(("HTTP/1.1 "+status+"\r\nConnection: close\r\nContent-Length: "+(total-start)+"\r\n\r\n").toByteArray())
                        out.flush()
                        if(index==0) {
                            // Headers arrive, then the connection stalls until the real client cancels it.
                            assertEquals(-1,input.read())
                        } else fixture.inputStream().use { file ->
                            file.channel.position(start)
                            var left=if(index==1) prefix else total-start
                            val bytes=ByteArray(64*1024)
                            while (left>0) {
                                val n=file.read(bytes,0,minOf(bytes.size.toLong(),left).toInt())
                                check(n>0)
                                out.write(bytes,0,n)
                                left-=n
                            }
                            out.flush()
                        }
                    }
                }
            } catch (error:Throwable) { problem.set(error) }
        }
        try {
            val client = OkHttpClient.Builder().readTimeout(6,TimeUnit.SECONDS).retryOnConnectionFailure(false)
                .addInterceptor { chain ->
                    val req=chain.request()
                    val mock=req.newBuilder().url("http://127.0.0.1:"+server.localPort+"/asset").build()
                    chain.proceed(mock).newBuilder().request(req).build()
                }.build()
            val routes=mutableListOf<UpdateSource>()
            val dl = ReleaseDownload(c.cacheDir,release,client,server={
                Request.Builder().url("https://server.example/only").header("X-Pulse-Sig","fixture").build()
            },onRoute={ route,_,_->routes+=route },firstByteMs=1500,cacheScope=scope)
            assertEquals(0L,dl.present())
            var last=0L
            var steps=0
            val verified=dl.fetch({
                check(it>=last)
                if (it>last) steps++
                last=it
            }) { file ->
                assertEquals(pending, file.parentFile)
                val provider = c.packageName+".install"
                assertTrue(runCatching { FileProvider.getUriForFile(c, provider, file) }.isFailure)
                assertThrows(IllegalArgumentException::class.java) {
                    Releases.verify(c, file, target, previewSelected = preview, expectedCode = 0L)
                }
                Releases.verify(c,file,target,previewSelected = preview)
            }
            worker.join(2000)
            check(!worker.isAlive)
            assertEquals(UpdateSource.entries.toList(),routes)
            assertTrue(steps>50)
            assertEquals(total,last)
            assertEquals(total,dl.present())
            assertEquals(install, verified.parentFile)
            val uri=FileProvider.getUriForFile(c,c.packageName+".install",verified)
            assertEquals(total,c.contentResolver.openFileDescriptor(uri,"r")!!.use { it.statSize })
            // Keep recovery-point retention entirely inside this run as well.
            val isolated = object : ContextWrapper(c) {
                override fun getNoBackupFilesDir(): File = pending
            }
            val point=kotlinx.coroutines.runBlocking { UpdatePoints.save(isolated) }
            assertEquals(File(pending, "litz-versions"), point.parentFile)
            assertTrue(point.isFile)
            val stats=android.os.Bundle()
            stats.putString("stream","routes="+routes.size+" resumedAt="+prefix+" bytes="+last+" uiProgress="+steps)
            driver.sendStatus(2,stats)
        } finally {
            server.close()
            problem.get()?.let { throw it }
        }
    }
}
