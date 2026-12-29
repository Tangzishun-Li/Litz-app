package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import site.litzs.pulse.ui.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.updateAll
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import site.litzs.pulse.data.*
import site.litzs.pulse.rss.ReaderSchedule

internal enum class RefreshPlan(val title: String, val work: String, val part: Part) {
    DEVICES("设备监控", "devices_widget_refresh", Part.DEVICES),
    QUOTA("AI 订阅", "quota_widget_periodic_refresh", Part.AI),
    RSS("订阅维护", "rss_status_refresh", Part.RSS),
    MUSIC("音乐队列", "music_status_refresh", Part.MUSIC),
    TRAFFIC("节点流量", "traffic_usage_refresh", Part.TRAFFIC);

    fun minutes(ctx: Context) =
        ctx.getSharedPreferences("refresh", 0).getInt(name, if (this == TRAFFIC) 360 else 30)

    fun clock(ctx: Context): Schedule {
        val n = minutes(ctx)
        return Schedule.parse(ctx.getSharedPreferences("refresh", 0).getString("clock-" + name, null))
            ?.takeIf { it.minutes == n }
            ?: if (this == DEVICES && n > 0) Schedule(n, priority = Priority.LIVE, seconds = 10) else Schedule(n)
    }

    fun detached(ctx: Context) = if (this == RSS) rssOption(ctx, "background")
        else ctx.getSharedPreferences("refresh", 0).getBoolean("background-" + name, false)

    // Old releases only wrote a clock on an explicit save. A saved manual choice
    // and a saved value equal to today's default are both deliberate exceptions.
    fun independent(ctx: Context): Boolean {
        val prefs = ctx.getSharedPreferences("refresh", 0)
        if (this == RSS && rssOption(ctx, "grab")) return true
        if (!prefs.contains("own-$name"))
            return prefs.contains(name) || prefs.contains("clock-$name") || detached(ctx)
        if (prefs.getBoolean("own-$name", true)) return true
        // A downgrade can change the effective values without touching our marker.
        return prefs.getString("inherited-clock-$name", null) != clock(ctx).encode() ||
            prefs.getBoolean("inherited-background-$name", false) != detached(ctx)
    }

    private fun write(
        edit: SharedPreferences.Editor, rule: Schedule, background: Boolean, grab: Boolean, own: Boolean,
    ) {
        require(!rule.live || this == DEVICES || this == RSS)
        val fetch = this == RSS && !rule.manual && grab
        edit.putInt(name, rule.minutes).putString("clock-$name", rule.encode()).putBoolean("own-$name", own)
        if (own) edit.remove("inherited-clock-$name").remove("inherited-background-$name")
        else edit.putString("inherited-clock-$name", rule.encode())
            .putBoolean("inherited-background-$name", !rule.manual && background)
        if (this == RSS) edit.putBoolean("rss_background", !rule.manual && (background || fetch))
            .putBoolean("rss_grab", fetch)
        else edit.putBoolean("background-$name", !rule.manual && background)
    }

    fun save(ctx: Context, rule: Schedule, background: Boolean, grab: Boolean = false, own: Boolean = true) {
        val edit = ctx.getSharedPreferences("refresh", 0).edit()
        write(edit, rule, background, grab, own)
        edit.apply()
        schedule(ctx, true)
        changed.update { it + 1 }
    }

    fun followGlobal(ctx: Context) {
        val minutes = globalMinutes(ctx)
        if (minutes != null) {
            save(ctx, Schedule(minutes), globalBackground(ctx), own = false)
            return
        }
        // Before the first global edit restore the original per-module defaults.
        val edit = ctx.getSharedPreferences("refresh", 0).edit()
            .remove(name).remove("clock-$name").remove("own-$name").remove("background-$name")
            .remove("inherited-clock-$name").remove("inherited-background-$name")
        if (this == RSS) edit.remove("rss_background").remove("rss_grab")
        edit.apply()
        schedule(ctx, true)
        changed.update { it + 1 }
    }

    fun set(ctx: Context, value: Int) = save(ctx, Schedule(value), detached(ctx), this == RSS && rssOption(ctx, "grab"))

    fun setRss(ctx: Context, value: Int, background: Boolean, grab: Boolean) {
        require(this == RSS)
        save(ctx, Schedule(value), background, grab)
    }

    fun rssOption(ctx:Context,key:String)=ctx.getSharedPreferences("refresh",0).getBoolean("rss_"+key,false)
    fun installed(ctx: Context): Boolean {
        if (this == TRAFFIC) return TrafficStore.installed(ctx) || OwnedTraffic.installed(ctx)
        if (this == QUOTA && QuotaAlerts.enabled(ctx)) return true
        if (detached(ctx) || (this == RSS && rssOption(ctx, "grab"))) return true
        if (this == RSS || this == MUSIC) return ShelfCards.installed(ctx, part)
        if (this == DEVICES && ctx.getSharedPreferences("refresh", 0).getBoolean("history", false))
            return true
        val component =
            if (this == DEVICES) ComponentName(ctx, RemoteWidgetReceiver::class.java)
            else QuotaWidgetProvider.component(ctx)
        return AppWidgetManager.getInstance(ctx).getAppWidgetIds(component).isNotEmpty()
    }

    private val worker: Class<out ListenableWorker> get() = when (this) {
        DEVICES -> FleetRefreshWorker::class.java
        QUOTA -> QuotaRefreshWorker::class.java
        else -> ShelfWorker::class.java
    }

    private val dailyTag get() = work + "-date"

    fun schedule(ctx: Context, replace: Boolean = false) {
        if (this == DEVICES) site.litzs.pulse.ops.OpsRuntime.onDevicePlanScheduled(ctx)
        val wm = WorkManager.getInstance(ctx)
        val rule = clock(ctx)
        if (this == RSS) SourceSchedule.reconcile(ctx)
        if (replace || !rule.fixed) wm.cancelAllWorkByTag(dailyTag)
        if (!part.enabled(ctx) || rule.manual || !installed(ctx)) {
            wm.cancelUniqueWork(work)
            if (rule.fixed) wm.cancelAllWorkByTag(dailyTag)
            return
        }
        if (rule.fixed) {
            wm.cancelUniqueWork(work)
            scheduleDate(ctx, rule, System.currentTimeMillis() / 1000)
            return
        }
        val delay = rule.minutes.toLong()
        val request = PeriodicWorkRequest.Builder(worker, delay, TimeUnit.MINUTES)
            .addTag("part-" + part.name)
            .setInputData(workDataOf("part" to part.name, "schedule" to rule.encode()))
            .setInitialDelay(delay, TimeUnit.MINUTES)
            .setConstraints(rule.constraints())
            .build()
        wm.enqueueUniquePeriodicWork(work,
            if (replace) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP, request)
    }

    // Dated work is unique per local occurrence. Queue the next one before the network request
    // so a failed read cannot silently disable the following Sunday.
    private fun scheduleDate(ctx: Context, rule: Schedule, after: Long) {
        val tick = rule.next(after) ?: return
        val request = OneTimeWorkRequest.Builder(worker)
            .addTag("part-" + part.name).addTag(dailyTag)
            .setInputData(workDataOf("part" to part.name, "schedule" to rule.encode(), "tick" to tick))
            .setInitialDelay((tick - System.currentTimeMillis() / 1000).coerceAtLeast(0), TimeUnit.SECONDS)
            .setConstraints(rule.constraints())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            dailyTag + "-" + tick, ExistingWorkPolicy.KEEP, request)
    }

    fun accept(ctx: Context, input: Data): Boolean {
        if (!part.enabled(ctx) || !installed(ctx)) return false
        val rule = clock(ctx)
        if (rule.manual) return false
        input.getString("schedule")?.let { if (it != rule.encode()) return false }
        if (!rule.fixed) return true
        val tick = input.getLong("tick", 0)
        if (tick <= 0L) return false
        val now = System.currentTimeMillis() / 1000
        if (now < tick) {
            schedule(ctx, true)
            return false
        }
        scheduleDate(ctx, rule, now)
        // Discard a missed slot if a more recent scheduled slot has already arrived.
        return now < (rule.next(tick) ?: Long.MAX_VALUE)
    }

    companion object {
        val changed = MutableStateFlow(0L)
        val choices = listOf(0, 15, 30, 60, 120, 360, 720, 1440)

        fun globalMinutes(c: Context) = c.getSharedPreferences("refresh", 0)
            .getInt("global-minutes", -1).takeIf { it == 0 || it in 15..10080 }

        fun globalBackground(c: Context) = c.getSharedPreferences("refresh", 0)
            .getBoolean("global-background", false)

        // Keep the old effective values in the same transaction so an older app
        // can still understand every affected clock. This grants no RSS writes.
        fun saveGlobal(
            c: Context, minutes: Int, background: Boolean, readerOwner: String?, readerRevision: Long,
        ) {
            val rule = Schedule(minutes)
            val targets = entries.filterNot { it.independent(c) }
            val edit = c.getSharedPreferences("refresh", 0).edit()
                .putInt("global-minutes", minutes).putBoolean("global-background", background && !rule.manual)
            targets.forEach { it.write(edit, rule, background, grab = false, own = false) }
            edit.apply()
            targets.forEach { it.schedule(c, replace = true) }
            if (readerOwner != null) synchronized(RssRequests) {
                if (readerRevision == ReaderSchedule.accountsChanged.value && Part.READ_YOU.enabled(c))
                    ReaderSchedule.followGlobal(c, minutes, readerOwner)
            }
            changed.update { it + 1 }
        }
    }
}

/** Local status boundaries only. Never invokes monitor IO or changes the poll plan. */
class FleetRedrawWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        if (available(app)) RemoteWidget().updateAll(app)
        return Result.success()
    }

    companion object {
        private const val WORK = "fleet_widget_redraw"

        private fun available(context: Context) = Part.DEVICES.enabled(context) &&
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, RemoteWidgetReceiver::class.java)).isNotEmpty()

        fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(WORK)

        suspend fun schedule(context: Context, delayMillis: Long) = withContext(Dispatchers.IO) {
            if (delayMillis <= 0L || !available(context)) return@withContext
            val request = OneTimeWorkRequestBuilder<FleetRedrawWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .addTag("part-" + Part.DEVICES.name)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
            Unit
        }
    }
}

class FleetRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val revision = Part.revision.value
        if (!RefreshPlan.DEVICES.accept(ctx, inputData)) return Result.success()
        val repo = SettingsRepository(ctx)
        return when (runFleetRefreshWorker(ctx, repo, startedRevision = revision)) {
            FleetWorkerOutcome.SUCCESS,
            FleetWorkerOutcome.SKIPPED -> Result.success()
            FleetWorkerOutcome.FAILURE -> Result.failure()
        }
    }
}

internal enum class FleetWorkerOutcome {
    SUCCESS,
    FAILURE,
    SKIPPED,
}

internal suspend fun runFleetRefreshWorker(
    context: Context,
    repo: SettingsRepository,
    hookBetweenRevisionAndScope: suspend () -> Unit = {},
    fetch: suspend (Pairing) -> String = { PulseService.nodes(it) },
    updateWidget: suspend () -> Unit = { RemoteWidget().updateAll(context) },
    startedRevision: Int = Part.revision.value,
): FleetWorkerOutcome {
    val revision = startedRevision
    fun active() = Part.DEVICES.enabled(context) && Part.revision.value == revision
    return try {
        hookBetweenRevisionAndScope()
        if (!active()) return FleetWorkerOutcome.SKIPPED
        val scope = repo.quotaScope()
        if (scope.moduleRevision != revision || !active()) return FleetWorkerOutcome.SKIPPED
        val p = repo.networkPairing() ?: return FleetWorkerOutcome.SKIPPED
        if (!active()) return FleetWorkerOutcome.SKIPPED
        val raw = repo.readFleet(p, scope, fetch, startedRevision = revision)
        if (!active()) return FleetWorkerOutcome.SKIPPED
        Fleet.parse(raw)
        val saved = repo.saveFleet(p, raw, scope, revision)
        if (!active()) return FleetWorkerOutcome.SKIPPED
        if (saved != FleetSaveResult.Advanced) return FleetWorkerOutcome.FAILURE
        updateWidget()
        FleetWorkerOutcome.SUCCESS
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        if (active()) FleetWorkerOutcome.FAILURE else FleetWorkerOutcome.SKIPPED
    }
}

class ShelfWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val plan =
            RefreshPlan.entries.find { it.part.name == inputData.getString("part") }
                ?: return Result.success()
        val part = plan.part
        if (!part.enabled(ctx) || !plan.installed(ctx) ||
            !inputData.getBoolean("manual", false) && !plan.accept(ctx, inputData)) return Result.success()
        return try {
            if (part == Part.TRAFFIC) {
                coroutineScope {
                    if (!inputData.getBoolean("manual", false) && OwnedTraffic.installed(ctx)) launch {
                        val snapshot = OwnedTraffic.load(ctx)
                        if (snapshot.nodes.isNotEmpty()) OwnedTraffic.refresh(ctx, snapshot.owner)
                    }
                    if (TrafficStore.installed(ctx)) TrafficStore.poll(ctx)
                }
                return Result.success()
            }
            val p = SettingsRepository(ctx).networkPairing() ?: return Result.success()
            if (part == Part.RSS) {
                val automatic = !inputData.getBoolean("manual", false)
                SourceSchedule.update(ctx, p, automatic && plan.rssOption(ctx,"grab"))
            }
            else if (part == Part.MUSIC) Highlights.music(ctx, Station.call(p, "/music/status"))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.failure()
        }
    }
}

internal fun interval(n: Int) =
    when (n) {
        0 -> "仅手动"
        1440 -> "每天"
        else -> if(n%1440==0)"每 ${n/1440} 天" else if(n<60)"每 $n 分钟"
            else "每 ${n/60} 小时"+if(n%60!=0)" ${n%60} 分钟" else ""
    }

@Composable
internal fun RefreshSettings() {
    val c = LocalContext.current
    var choosing by rememberSaveable { mutableStateOf<RefreshPlan?>(null) }
    var showGlobal by rememberSaveable { mutableStateOf(false) }
    val revision by RefreshPlan.changed.collectAsState()
    val active = LocalParts.current
    val plans = RefreshPlan.entries.filter { it.part in active }
    val minutes = remember(revision) { RefreshPlan.globalMinutes(c) }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Section("自动刷新")
        PanelBox(pad = 4) {
            SettingRow(Mark.CLOCK, "全局计划", minutes?.let(::interval) ?: "按模块默认") { showGlobal = true }
            for (plan in plans) {
                val current = remember(plan, revision) { plan.clock(c) }
                val own = remember(plan, revision) { plan.independent(c) }
                HorizontalDivider(Modifier.padding(start = 58.dp, end = 12.dp), color = Line)
                val value = when {
                    !own && minutes != null -> "跟随全局"
                    current.live -> "查看时每 ${current.seconds} 秒"
                    else -> current.caption()
                }
                SettingRow(plan.part.mark, plan.title, value) { choosing = plan }
            }
        }
    }
    if (showGlobal) GlobalPlanEditor { showGlobal = false }
    choosing?.takeIf { it in plans }?.let { plan -> PlanEditor(plan) { choosing = null } }
}

// Separate reading the service status from asking the server to fetch the feeds.
@Composable
internal fun RssPlanRow(){
    val c=LocalContext.current
    val revision by RefreshPlan.changed.collectAsState()
    val p=RefreshPlan.RSS
    val rule=remember(revision){p.clock(c)}
    var open by remember {mutableStateOf(false)}
    val value = if (rule.live) "查看时每 ${rule.seconds} 秒" else rule.caption()
    PanelBox(pad = 4) {
        SettingRow(Mark.CLOCK, "刷新计划", value) { open = true }
    }
    if (open) PlanEditor(p) { open = false }
}
