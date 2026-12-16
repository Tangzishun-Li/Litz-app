package site.litzs.pulse.reader.cast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.edit
import java.net.BindException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.data.Part

/** Only the preferred port is persisted. Addresses, codes, sessions and connections stay in memory. */
internal object WebLibrary {
    const val DEFAULT_PORT = 8787
    private const val PREFS = "web_books"
    private const val PORT = "preferred_port"
    const val STOP = "site.litzs.pulse.END_WEB_BOOKS"

    data class Status(
        val opening: Boolean = false, val url: String = "", val code: String? = null,
        val paired: Boolean = false, val temporary: Boolean = false, val message: String = ""
    ) {
        val running get() = url.isNotEmpty()
    }
    data class Request(val serial: Long, val address: ReadingAddress, val port: Int)

    val status = MutableStateFlow(Status())
    private var serial = 0L
    var request: Request? = null
        private set
    private var server: PageLink? = null

    fun preferred(c: Context): Int = c.getSharedPreferences(PREFS, 0).getInt(PORT, DEFAULT_PORT)
        .takeIf(::validPort) ?: DEFAULT_PORT

    fun validPort(port: Int) = port in 1024..65535 &&
        port !in 6665..6669 && port !in setOf(1719, 1720, 1723, 2049, 3659, 4045, 5060, 5061, 6000, 6566, 6697, 10080)

    // All controller calls run on the main thread. A stale stop action may not kill a later session.
    fun start(c: Context, address: ReadingAddress, port: Int) {
        if (request != null || !Part.READER.enabled(c) || port != 0 && !validPort(port)) return
        val next = Request(++serial, address, port)
        request = next
        status.value = Status(opening = true)
        try {
            c.startForegroundService(Intent(c, WebLibraryService::class.java).putExtra("serial", next.serial))
        } catch (_: Exception) {
            release(next, "请回到应用前台，再开启网页书架")
        }
    }

    fun attach(c: Context, owner: Request, link: PageLink) {
        if (owner != request) { link.close(); return }
        server = link
        if (owner.port != 0 && owner.port == link.boundPort)
            c.getSharedPreferences(PREFS, 0).edit { putInt(PORT, owner.port) }
        update(link)
    }

    fun update(link: PageLink) {
        if (link !== server) return
        val preferred = request?.port ?: return
        status.value = Status(url = link.url, code = link.pairingCode(),
            paired = link.state() == PageLink.State.VIEWING,
            temporary = preferred > 0 && preferred != link.boundPort)
    }

    fun handoff() {
        server?.let { it.offerHandoff(); update(it) }
    }

    fun cancelHandoff() {
        server?.let { it.cancelHandoff(); update(it) }
    }

    fun release(owner: Request, reason: String = "") {
        if (request != owner) return
        server?.close()
        server = null
        request = null
        status.value = Status(message = reason)
    }

    fun stop(c: Context) {
        val owner = request ?: return
        release(owner)
        c.stopService(Intent(c, WebLibraryService::class.java))
    }
}

/** Only a foreground, user-initiated shelf session can outlive the visible reading page. */
class WebLibraryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: WebLibrary.Request? = null
    private var connection: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = WebLibrary.request
        if (owner == null || intent == null || intent.getLongExtra("serial", 0) != owner.serial) {
            if (owner == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent.action == WebLibrary.STOP || !Part.READER.enabled(this)) {
            end(owner, "")
            return START_NOT_STICKY
        }
        if (owner == active) return START_NOT_STICKY
        active = owner
        connection?.cancel()
        try {
            announce(owner)
        } catch (_: RuntimeException) {
            end(owner, "无法显示运行通知，请在前台重新开启")
            return START_NOT_STICKY
        }
        connection = scope.launch {
            launch {
                Part.revision.collect {
                    if (!Part.READER.enabled(this@WebLibraryService)) end(owner, "阅读模块已关闭")
                }
            }
            launch {
                delay(12_000)
                if (WebLibrary.status.value.opening) end(owner, "请重新连接可信的局域网")
            }
            var started = false
            readingLinks(this@WebLibraryService).collect { network ->
                if (network != owner.address) end(owner, "网络已变更，网页书架已关闭")
                else if (!started) {
                    started = true
                    launch { serve(owner) }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun announce(owner: WebLibrary.Request) {
        val channel = "reader-local-web"
        val id = 8729
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(channel, "网页书架", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, owner.serial.toInt(),
            Intent(this, WebLibraryService::class.java).setAction(WebLibrary.STOP)
                .putExtra("serial", owner.serial), flags)
        val back = PendingIntent.getActivity(this, id, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val note = NotificationCompat.Builder(this, channel)
            .setContentTitle("网页书架已开启").setContentText("书房 → 书架菜单 → 网页书架")
            .setSmallIcon(R.drawable.ic_notice).setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).setContentIntent(back)
            .addAction(R.drawable.ic_notice, "关闭书架", stop).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, id, note, type)
    }

    private suspend fun serve(owner: WebLibrary.Request) {
        var made: PageLink? = null
        try {
            val link = withContext(Dispatchers.IO) {
                val html = assets.open("web-library.html").bufferedReader().use { it.readText() }
                fun bind(port: Int) = PageLink(owner.address, html, SystemClock::elapsedRealtime,
                    port, WebShelf(applicationContext)) { false }
                val opened = try { bind(owner.port) } catch (busy: BindException) {
                    if (owner.port != WebLibrary.DEFAULT_PORT) throw busy
                    bind(0)
                }
                made = opened
                opened
            }
            if (WebLibrary.request != owner) return
            WebLibrary.attach(this, owner, link)
            while (currentCoroutineContext().isActive && WebLibrary.request == owner) {
                if (link.state() == PageLink.State.CLOSED) {
                    end(owner, "连接已结束或过期，请重新开启")
                    break
                }
                WebLibrary.update(link)
                delay(if (WebLibrary.status.value.paired) 1800L else 500L)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: BindException) { end(owner, "此端口已被占用，请换一个端口或使用随机端口") }
        catch (_: Exception) { end(owner, "无法开启书架，请检查局域网后重试") }
        finally { made?.close() }
    }

    private fun end(owner: WebLibrary.Request, reason: String) {
        if (owner != WebLibrary.request) return
        WebLibrary.release(owner, reason)
        connection?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        active?.let { WebLibrary.release(it) }
        super.onDestroy()
    }
}
