package site.litzs.pulse.data

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.database.sqlite.*
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.ui.Destination
import site.litzs.pulse.widget.Device

data class Reading(
    val at: Long,
    val cpu: Float,
    val ram: Float,
    val disk: Float,
    val rx: Float,
    val tx: Float,
)

internal class Trends private constructor(c: Context) : SQLiteOpenHelper(c, "trends.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE points (id TEXT NOT NULL, at INTEGER NOT NULL, cpu REAL, ram REAL, disk REAL, rx REAL, tx REAL, PRIMARY KEY(id,at)) WITHOUT ROWID"
        )
        db.execSQL("CREATE INDEX by_time ON points(at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun save(settings: SettingsState, f: Fleet) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            f.nodes.forEach { (key, node) ->
                if (
                    node != null &&
                        settings.nodeOptions[key]?.hidden != true &&
                        node.seen > 0L &&
                        f.now > 0L &&
                        node.seen in (f.now - 604800)..f.now &&
                        !f.sourceMissing(key) &&
                        node.cpuKnown && node.memoryKnown && node.diskKnown &&
                        node.rxKnown && node.txKnown
                ) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO points VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any>(
                            key,
                            node.seen,
                            node.cpu,
                            node.memory,
                            node.disk,
                            node.rx,
                            node.tx,
                        ),
                    )
                }
            }
            settings.savedPcMetrics
                ?.takeIf { !f.hubMissing && it.at in (f.now - 604800)..f.now &&
                    settings.nodeOptions["pc"]?.hidden != true }
                ?.let {
                    db.execSQL(
                        "INSERT OR IGNORE INTO points VALUES('pc',?,?,?,0,0,0)",
                        arrayOf<Any>(it.at, it.cpu, it.memoryPercent),
                    )
                }
            db.execSQL("DELETE FROM points WHERE at < ?", arrayOf(f.now - 604800))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun history(id: String, seconds: Int, now: Long) =
        withContext(Dispatchers.IO) {
            val step = (seconds / 170).coerceAtLeast(1)
            readableDatabase
                .rawQuery(
                    "SELECT MAX(at), AVG(cpu), AVG(ram), AVG(disk), AVG(rx), AVG(tx) FROM points WHERE id=? AND at>=? AND at<=? GROUP BY at / ? ORDER BY 1",
                    arrayOf(id, (now - seconds).toString(), now.toString(), step.toString()),
                )
                .use { r ->
                    buildList {
                        while (r.moveToNext()) add(
                            Reading(
                                r.getLong(0),
                                r.getFloat(1),
                                r.getFloat(2),
                                r.getFloat(3),
                                r.getFloat(4),
                                r.getFloat(5),
                            )
                        )
                    }
                }
        }

    suspend fun clear(id: String) =
        withContext(Dispatchers.IO) { writableDatabase.delete("points", "id=?", arrayOf(id)) }

    companion object {
        @Volatile private var store: Trends? = null

        fun get(c: Context) =
            store
                ?: synchronized(this) { store ?: Trends(c.applicationContext).also { store = it } }
    }
}

internal fun NodeSample.issues(opts: NodeOptions) = buildList {
    if (cpuKnown && cpu >= opts.cpuLimit) add("CPU " + cpu.toInt() + "%")
    if (memoryKnown && memory >= opts.memoryLimit) add("内存 " + memory.toInt() + "%")
    if (diskKnown && disk >= opts.diskLimit) add("磁盘 " + disk.toInt() + "%")
}

/**
 * All repository instances use this order: coroutine gate, then a local
 * DataStore edit OR final trend/notification effects. Never enter from an
 * edit, a thread monitor or a SQLite transaction. Never fetch under the gate.
 */
internal object FleetWrites {
    private val gate = Mutex()
    val failedReceipt = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, Long>?>(null)

    suspend fun <T> serialized(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        gate.withLock { action() }
    }
}

internal class FleetEffects(
    val beforeCommit: suspend () -> Unit = {},
    val trend: (Context, SettingsState, Fleet) -> Unit = { c, settings, fleet ->
        try {
            Trends.get(c).save(settings, fleet)
        } catch (_: SQLiteException) {
            /* Keep showing the live sample. */
        }
    },
    val alerts: (Context, SettingsState, Fleet) -> Unit = ::notifySamples,
)

private fun notifySamples(c: Context, settings: SettingsState, f: Fleet) {
    val prefs = c.getSharedPreferences("refresh", 0)
    if (!prefs.getBoolean("alerts", false) || !Part.DEVICES.enabled(c)) return
    if (
        Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
    )
        return
    val nm = c.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
        NotificationChannel("load", "设备负载", NotificationManager.IMPORTANCE_DEFAULT)
    )
    val tap =
        PendingIntent.getActivity(
            c,
            43,
            Intent(c, MainActivity::class.java).setAction(Destination.DEVICES.action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    Device.visible(settings).forEach { d ->
        if (d.node == "pc" || f.sourceMissing(d.node)) return@forEach
        val node = f.nodes[d.node] ?: return@forEach
        val options = settings.nodeOptions[d.node] ?: NodeOptions()
        val problem =
            if (f.now - node.seen > 90) "超过 90 秒没有上报"
            else node.issues(options).joinToString("   ")
        val key = "warning_" + d.node
        if (problem.isBlank()) {
            nm.cancel(key, 3)
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
        } else if (f.now - prefs.getLong(key, 0) > 3600) {
            val notification =
                Notification.Builder(c, "load")
                    .setSmallIcon(site.litzs.pulse.R.drawable.ic_notice)
                    .setContentTitle(d.short)
                    .setContentText(problem)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setTimeoutAfter(3600000)
                    .build()
            try {
                nm.notify(key, 3, notification)
                prefs.edit().putLong(key, f.now).apply()
            } catch (_: SecurityException) {}
        }
    }
}
