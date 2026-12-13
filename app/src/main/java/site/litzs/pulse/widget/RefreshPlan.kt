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
import site.litzs.pulse.data.*

internal enum class RefreshPlan(val title: String, val work: String, val part: Part) {
    DEVICES("设备监控", "devices_widget_refresh", Part.DEVICES),
    QUOTA("AI 订阅", "quota_widget_periodic_refresh", Part.AI),
    RSS("订阅维护", "rss_status_refresh", Part.RSS),
    MUSIC("音乐队列", "music_status_refresh", Part.MUSIC),
    TRAFFIC("节点流量", "traffic_usage_refresh", Part.TRAFFIC);

    fun minutes(ctx: Context) =
        ctx.getSharedPreferences("refresh", 0).getInt(name, if (this == TRAFFIC) 360 else 30)

    fun set(ctx: Context, value: Int) {
        require(value in choices || this == RSS && value in 15..10080)
        if (minutes(ctx) == value && this!=RSS) return
        ctx.getSharedPreferences("refresh", 0).edit().putInt(name, value).apply()
        schedule(ctx, true)
        changed.update{it+1}
    }

    fun setRss(ctx:Context,value:Int,background:Boolean,grab:Boolean){
        require(this==RSS && (value==0 || value in 15..10080))
        ctx.getSharedPreferences("refresh",0).edit()
            .putBoolean("rss_background",background && value!=0)
            .putBoolean("rss_grab",grab && value!=0).apply()
        set(ctx,value)
    }

    fun rssOption(ctx:Context,key:String)=ctx.getSharedPreferences("refresh",0).getBoolean("rss_"+key,false)
    fun installed(ctx: Context): Boolean {
        if (this == TRAFFIC) return TrafficStore.installed(ctx)
        if (this==RSS && (rssOption(ctx,"background") || rssOption(ctx,"grab")))return true
        if (this == RSS || this == MUSIC) return ShelfCards.installed(ctx, part)
        if (this == DEVICES && ctx.getSharedPreferences("refresh", 0).getBoolean("history", false))
            return true
        val component =
            if (this == DEVICES) ComponentName(ctx, RemoteWidgetReceiver::class.java)
            else QuotaWidgetProvider.component(ctx)
        return AppWidgetManager.getInstance(ctx).getAppWidgetIds(component).isNotEmpty()
    }

    fun schedule(ctx: Context, replace: Boolean = false) {
        val wm = WorkManager.getInstance(ctx)
        val delay = minutes(ctx).toLong()
        if (!part.enabled(ctx) || delay == 0L || !installed(ctx)) {
            wm.cancelUniqueWork(work)
            return
        }
        val type =
            when (this) {
                DEVICES -> FleetRefreshWorker::class.java
                QUOTA -> QuotaRefreshWorker::class.java
                else -> ShelfWorker::class.java
            }
        val request =
            PeriodicWorkRequest.Builder(type, delay, TimeUnit.MINUTES)
                .addTag("part-" + part.name)
                .setInputData(workDataOf("part" to part.name))
                .setInitialDelay(delay, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
        wm.enqueueUniquePeriodicWork(
            work,
            if (replace) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    companion object {
        val changed=MutableStateFlow(0L)
        val choices = listOf(0, 15, 30, 60, 120, 360, 720, 1440)
    }
}

class FleetRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (
            !Part.DEVICES.enabled(ctx) ||
                !RefreshPlan.DEVICES.installed(ctx) ||
                RefreshPlan.DEVICES.minutes(ctx) == 0
        )
            return Result.success()
        val repo = SettingsRepository(ctx)
        val p = repo.current().pairing ?: return Result.success()
        return try {
            val raw = PulseService.nodes(p)
            if (!Part.DEVICES.enabled(ctx)) return Result.success()
            Fleet.parse(raw)
            repo.saveFleet(p, raw)
            RemoteWidget().updateAll(ctx)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.failure()
        }
    }
}

class ShelfWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val plan =
            RefreshPlan.entries.find { it.part.name == inputData.getString("part") }
                ?: return Result.success()
        val part = plan.part
        if (
            !part.enabled(ctx) ||
                !plan.installed(ctx) ||
                (plan.minutes(ctx) == 0 && !inputData.getBoolean("manual", false))
        )
            return Result.success()
        return try {
            if (part == Part.TRAFFIC) {
                TrafficStore.poll(ctx)
                return Result.success()
            }
            val p = SettingsRepository(ctx).current().pairing ?: return Result.success()
            if(part==Part.RSS){
                val requested=inputData.getBoolean("manual",false)
                var index=PulseService.feeds(p,ctx)
                if(!requested && index.supports("refresh") && !index.busy && !index.feedUnavailable && part.enabled(ctx) &&
                    plan.minutes(ctx)>0 && plan.rssOption(ctx,"grab") && SettingsRepository(ctx).current().pairing==p){
                    PulseService.refresh(p,"all")
                    for(i in 0..4){
                        kotlinx.coroutines.delay(2400L)
                        if(!part.enabled(ctx) || !plan.rssOption(ctx,"grab"))return Result.success()
                        index=PulseService.feeds(p,ctx)
                        if(!index.busy)break
                    }
                }
                Highlights.rss(ctx,index)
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
                    val current = remember(plan, revision) { plan.minutes(ctx) }
                    TextButton(
                        onClick = { choosing = plan },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text(plan.title)
                        Spacer(Modifier.weight(1f))
                        Text(interval(current) + "  ›")
                    }
                }
            Text(
                "系统可能延后执行。节点流量在保存后生效，其他模块按桌面卡或后台开关执行。RSS 可单独选择是否触发抓取。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    choosing?.let { plan ->
        if(plan==RefreshPlan.RSS)RssPlanEditor{choosing=null}
        else AlertDialog(
            onDismissRequest = { choosing = null },
            title = { Text(plan.title + "刷新间隔") },
            text = {
                Column {
                    RefreshPlan.choices.forEach { n ->
                        TextButton(
                            onClick = {
                                plan.set(ctx, n)
                                choosing = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(interval(n))
                            Spacer(Modifier.weight(1f))
                            if (plan.minutes(ctx) == n) Text("✓")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = null }) { Text("取消") } },
        )
    }
}
// Separate reading the service status from asking the server to fetch the feeds.
@Composable
internal fun RssPlanRow(){
    val c=LocalContext.current
    val revision by RefreshPlan.changed.collectAsState()
    val p=RefreshPlan.RSS
    val n=remember(revision){p.minutes(c)}
    var open by remember {mutableStateOf(false)}
    val explain=if(n==0)"只在手动刷新时读取" else if(p.rssOption(c,"grab"))"含抓取全部订阅" else "读取状态与未读统计"
    Shortcut(Mark.CLOCK,"刷新计划",explain,Tide,SoftSea,interval(n)){open=true}
    if(open)RssPlanEditor{open=false}
}

@Composable
internal fun RssPlanEditor(close:()->Unit){
    val c=LocalContext.current
    val plan=RefreshPlan.RSS
    var entry by remember{mutableStateOf(plan.minutes(c).toString())}
    val value=entry.toIntOrNull()?:-1
    var background by remember{mutableStateOf(plan.rssOption(c,"background"))}
    val canGrab = remember { PulseService.cachedFeeds(c)?.supports("refresh") != false }
    var grab by remember{mutableStateOf(canGrab && plan.rssOption(c,"grab"))}
    val valid=value==0||value in 15..10080
    var scale by remember{mutableIntStateOf(if(value>1440)2 else if(value>180)1 else 0)}
    val limits=listOf(15..180,180..1440,1440..10080)
    val range=limits[scale]
    LibrarySheet("RSS 刷新计划",close,if(valid)interval(value) else "请填写 15 至 10080 分钟"){
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding(),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Section("推荐")
            val presets=listOf(15,30,60,120,360,720,1440,0)
            for(items in presets.chunked(4))Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                for(n in items){
                    val chosen=value==n
                    Box(Modifier.weight(1f).height(43.dp).clip(RoundedCornerShape(15.dp))
                        .background(if(chosen)Navy else Paper).clickable{
                            entry=n.toString()
                            scale=if(n>180)1 else 0
                        },contentAlignment=Alignment.Center){
                        Strong(if(n==0)"手动" else interval(n).removePrefix("每 ").trim(),13,if(chosen)Color.White else Print)
                    }
                }
            }
            Section("自定间隔")
            ChoiceRow(listOf("15 分钟–3 小时","3–24 小时","1–7 天"),scale){scale=it;entry=value.coerceIn(limits[it]).toString()}
            Slider(value.coerceIn(range).toFloat(),{
                val step=listOf(1,5,15)[scale]
                entry=((it/step).roundToInt()*step).coerceIn(range).toString()
            },valueRange=range.first.toFloat()..range.last.toFloat(),steps=if(scale==0)32 else if(scale==1)20 else 11)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                for(v in listOf(range.first,(range.first+range.last)/2,range.last)) Small(interval(v).removePrefix("每 "))
            }
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                FilledTonalButton({entry=(value-1).coerceIn(15,10080).toString()},enabled=value>15){Text("−")}
                OutlinedTextField(if(value==0)"" else entry,{entry=it.filter(Char::isDigit).take(5)},Modifier.weight(1f),
                    singleLine=true,placeholder={Text("手动")},label={Text("间隔")},suffix={Text("分钟")},isError=!valid,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),shape=RoundedCornerShape(16.dp))
                FilledTonalButton({entry=(value+1).coerceIn(15,10080).toString()},enabled=value<10080){Text("+")}
            }
            if(!valid) Small("可精确到一分钟，范围是 15 分钟到 7 天。",Copper)
            if(value>0){
                BookSwitch("没有桌面卡也刷新",background||grab,"读取分类、未读和服务健康"){background=it;if(!it)grab=false}
                if(canGrab) BookSwitch("同时请求抓取全部订阅",grab,"开启后每次后台刷新会给 FreshRSS 派发一次抓取任务，可能增加服务器负载。"){grab=it}
            }
            Small(if(value==0)"停止自动查询和手机发起的定时抓取，保留手动操作。服务器本身的独立计划不变。"
                else "Android 后台任务最快每 15 分钟一次。省电、网络和系统调度可能延后执行。",lines=4)
            Button({plan.setRss(c,value,background,grab);close()},Modifier.fillMaxWidth(),enabled=valid){
                Text(if(valid)"保存 · "+interval(value) else "保存")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
