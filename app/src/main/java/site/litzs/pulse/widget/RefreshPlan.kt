package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import site.litzs.pulse.ui.*
import kotlin.math.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

    fun save(ctx: Context, rule: Schedule, background: Boolean, grab: Boolean = false) {
        require(!rule.live || this == DEVICES || this == RSS)
        val fetch = this == RSS && !rule.manual && grab
        val e = ctx.getSharedPreferences("refresh", 0).edit().putInt(name, rule.minutes)
            .putString("clock-" + name, rule.encode())
        if (this == RSS) e.putBoolean("rss_background", !rule.manual && (background || fetch))
            .putBoolean("rss_grab", fetch)
        else e.putBoolean("background-" + name, !rule.manual && background)
        e.apply()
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
        val changed=MutableStateFlow(0L)
        val choices = listOf(0, 15, 30, 60, 120, 360, 720, 1440)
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
    val ctx = LocalContext.current
    var choosing by remember { mutableStateOf<RefreshPlan?>(null) }
    val revision by RefreshPlan.changed.collectAsState()
    Surface(color = site.litzs.pulse.ui.Panel, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("自动刷新", style = MaterialTheme.typography.titleMedium)
            RefreshPlan.entries
                .filter { it.part in LocalParts.current }
                .forEach { plan ->
                    val current = remember(plan, revision) { plan.clock(ctx) }
                    TextButton(
                        onClick = { choosing = plan },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text(plan.title, maxLines = 1)
                        Spacer(Modifier.width(12.dp))
                        Text(current.caption(), Modifier.weight(1f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.End)
                        Spacer(Modifier.width(6.dp))
                        Glyph(Mark.NEXT, Quiet, 15.dp)
                    }
                }
            Text(
                "支持自定间隔、每周定时和仅手动。RSS 可为单个订阅设置优先级，节点到期提醒可另选时刻。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    choosing?.let { plan -> PlanEditor(plan) { choosing = null } }
}
// Separate reading the service status from asking the server to fetch the feeds.
@Composable
internal fun RssPlanRow(){
    val c=LocalContext.current
    val revision by RefreshPlan.changed.collectAsState()
    val p=RefreshPlan.RSS
    val rule=remember(revision){p.clock(c)}
    var open by remember {mutableStateOf(false)}
    val explain=if(rule.manual)"仅手动 · 单源计划单独生效" else if(p.rssOption(c,"grab"))"含抓取全部订阅" else "读取状态与未读统计"
    if (rule.fixed || rule.caption().length > 9)
        Shortcut(Mark.CLOCK,"刷新计划",rule.caption() + "  ·  " + explain,Tide,SoftSea){open=true}
    else Shortcut(Mark.CLOCK,"刷新计划",explain,Tide,SoftSea,rule.caption()){open=true}
    if(open)PlanEditor(p){open=false}
}
