package site.litzs.pulse.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*

@Composable
private fun TermDate(label:String,value:LocalDate,change:(LocalDate)->Unit){
    val ctx=LocalContext.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel).clickable{
        android.app.DatePickerDialog(ctx,{_,y,m,d->change(LocalDate.of(y,m+1,d))},
            value.year,value.monthValue-1,value.dayOfMonth).show()
    }.padding(14.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
        Glyph(Mark.CLOCK,Iris,20.dp)
        Small(label,modifier=Modifier.weight(1f))
        Strong(value.toString(),15)
        Glyph(Mark.EDIT,Quiet,18.dp)
    }
}

private val Cream = Color(0xfff8efd8)
private val Olive = Color(0xff504631)

@Composable
internal fun TrafficEntry(open: () -> Unit) {
    val g = rememberHighlight(Part.TRAFFIC)
    val t = g.traffic.firstOrNull()
    if (t == null) {
        Shortcut(Mark.TRAFFIC, "节点管理", "订阅流量、复制链接与到期提醒", Olive, Cream, click = open)
        return
    }
    PanelBox(color = Cream, pad = 15, click = open) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Badge(Mark.TRAFFIC, Olive, Color.White.copy(alpha = .8f), 36.dp)
            Column(Modifier.weight(1f)) {
                Strong("节点管理", 16, Olive)
                Small(t.label + if (g.a > 1) "  ·  共 " + g.a + " 份" else "", Olive, lines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                Strong(t.left, 17, if (t.failed) Copper else Tide)
                Small(
                    if (t.failed) "上次记录"
                    else expiryLabel(t.expires, System.currentTimeMillis() / 1000),
                    Olive,
                )
            }
            Glyph(Mark.NEXT, Olive, 14.dp)
        }
        t.fraction?.let { fraction ->
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth()
                    .height(5.dp)
                    .background(Olive.copy(alpha = .11f), CircleShape)
            ) {
                Box(
                    Modifier.fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(if (fraction < .15) Copper else Tide, CircleShape)
                )
            }
        }
    }
}

@Composable
private fun Meter(fraction: Float?, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val r = size.minDimension * .477f
            for (i in 0..35) {
                val a = (132.0 + 276.0 * i / 35.0) * PI / 180.0
                val v = Offset((cos(a) * r).toFloat(), (sin(a) * r).toFloat())
                val tint =
                    when {
                        fraction == null || i >= fraction * 36 -> Olive.copy(alpha = .16f)
                        fraction < .15f -> Copper
                        else -> Tide
                    }
                drawLine(
                    tint,
                    center + v * (if (i % 5 == 0) .729f else .797f),
                    center + v,
                    3.dp.toPx(),
                    StrokeCap.Round,
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Strong(fraction?.let { (it * 100).roundToInt().toString() + "%" } ?: "—", 19, Olive)
            Small("剩余", Olive)
        }
    }
}

@Composable
private fun UsageTile(
    v: TrafficLine,
    first: Boolean,
    now: Long,
    waiting: Boolean,
    canPin: Boolean,
    copy: () -> Unit,
    edit: () -> Unit,
    pin: () -> Unit,
    refresh: () -> Unit,
) {
    val u = v.usage
    val expired = v.expires?.let { it in 1..now } == true
    val background = if (first) Cream else Panel
    val ink = if (first) Olive else Print
    val minor = if (first) Color(0xff776b55) else Quiet
    val track = if (first) Color(0xffe4dbc5) else Line
    PanelBox(color = background, pad = 16) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (first) Glyph(Mark.PIN, ink, 16.dp, "桌面首选")
            Strong(v.label, 18, ink, Modifier.weight(1f))
            val tint = if (v.due(now)) Copper else Tide
            Tag(expiryLabel(v.expires, now), tint, if (v.due(now)) Color(0xffffdfce) else SoftSea)
            if (waiting)
                Box(Modifier.size(39.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = tint,
                    )
                }
            else Tool(Mark.REFRESH, "更新" + v.label, ink, background) { refresh() }
        }
        val caption =
            when {
                v.checked <= 0 && !u.provided -> if (waiting) "正在查询" else "暂无读数"
                v.hasError -> "上次剩余"
                u.total == 0L -> "套餐"
                else -> "剩余流量"
            }
        if (!u.provided) {
            Small(
                if (waiting) "正在向服务商查询" else if (v.hasError) "仍可复制和使用此订阅" else "等待查询流量与到期日",
                minor,
            )
        } else if (first) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Small(caption, minor)
                    Strong(if (v.checked == 0L && !u.provided) "—" else u.remainingText, 29, ink)
                    Small(
                        if (u.total == 0L) "已用 " + volume(u.used)
                        else if (u.total == null) "总量未提供" else "共 " + volume(u.total),
                        minor,
                    )
                }
                Meter(u.fraction, Modifier.size(104.dp))
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Strong(if (v.checked == 0L) "—" else u.remainingText, 23, ink, Modifier.weight(1f))
                Small(
                    if (u.total == 0L) "已用 " + volume(u.used)
                    else if (u.total == null) "总量未提供" else "共 " + volume(u.total),
                    minor,
                )
            }
            u.fraction?.let { portion ->
                Box(Modifier.fillMaxWidth().height(6.dp).background(track, CircleShape)) {
                    Box(
                        Modifier.fillMaxWidth(portion)
                            .fillMaxHeight()
                            .background(if (portion < .15) Copper else Tide, CircleShape)
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        if (u.upload != null || u.download != null)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                listOf("已用" to u.used, "上传" to u.upload, "下载" to u.download).forEach { (s, n) ->
                    Column(Modifier.weight(1f)) {
                        Small(s, minor)
                        Strong(volume(n), 14, ink)
                    }
                }
            }
        Spacer(Modifier.height(13.dp))
        HorizontalDivider(color = track)
        Spacer(Modifier.height(12.dp))
        if (u.provided || v.expires!=null)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Glyph(Mark.CLOCK, if (expired) Copper else minor, 16.dp)
                Small(
                    (if(v.manualExpiry!=null)"手动到期  " else "到期  ") + expiryDate(v.expires),
                    if (expired) Copper else ink,
                    Modifier.weight(1f),
                )
                Small(
                    if (v.leadDays == 0) "提醒已关"
                    else if (v.expires == null || v.expires == 0L) "暂无提醒"
                    else "提前 " + v.leadDays + " 天",
                    minor,
                )
            }
        Spacer(Modifier.height(6.dp))
        val source =
            when (v.via) {
                TrafficRoute.SEOUL -> "服务器代查"
                TrafficRoute.PHONE -> "手机直查"
                else -> v.route.label
            }
        Small(
            if (v.hasError)
                source +
                    "  ·  " +
                    v.state.reason +
                    if (v.checked > 0) "，保留 " + minuteTime(v.checked) + " 的读数" else ""
            else if (v.checked > 0) source + "  ·  " + minuteTime(v.checked) + " 更新"
            else source + "  ·  " + v.state.reason,
            if (v.hasError) Copper else minor,
            lines = 4,
        )
        Spacer(Modifier.height(9.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Tool(Mark.EDIT, "编辑" + v.label, ink, background) { edit() }
            if (canPin && !first)
                TextButton(onClick = pin, contentPadding = PaddingValues(horizontal = 5.dp)) {
                    Text("设为首选", color = Lime)
                }
            if (first && canPin) Small("桌面首选", minor)
            Spacer(Modifier.weight(1f))
            Button(
                onClick = copy,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = if (first) Navy else SoftBlue,
                        contentColor = if (first) Color.White else Lime,
                    ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Glyph(Mark.COPY, if (first) Color.White else Lime, 16.dp)
                Spacer(Modifier.width(7.dp))
                Text("复制链接")
            }
        }
    }
}

@Composable
private fun EditTraffic(
    row: TrafficLine?,
    busy: Boolean,
    issue: String,
    close: () -> Unit,
    remove: () -> Unit,
    save: (String, String, TrafficRoute, Int, Long?,TrafficClient) -> Unit,
) {
    var label by remember { mutableStateOf(row?.label.orEmpty()) }
    var link by remember { mutableStateOf("") }
    var route by remember { mutableStateOf(row?.route ?: TrafficRoute.AUTO) }
    var lead by remember { mutableIntStateOf(row?.leadDays ?: 0) }
    val today=remember{LocalDate.now()}
    var client by remember { mutableStateOf(row?.client?:TrafficClient.CLASH) }
    var mode by remember { mutableIntStateOf(if(row?.manualExpiry!=null)1 else 0) }
    var date by remember{ mutableStateOf(row?.expires?.takeIf{it>0}?.let{
        Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDate()
    }?:today.plusDays(29)) }
    var start by remember{ mutableStateOf(today) }
    var count by remember{ mutableStateOf("30") }
    val manual=if(mode==0)null else if(mode==1) endOfTerm(date,1)
        else count.toIntOrNull()?.takeIf{it in 1..36500}?.let{endOfTerm(start,it)}
    val hasServer=ServiceProfile.routes.ready

    val c = LocalContext.current
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (!ok) Toast.makeText(c, "未取得通知权限。到期信息仍会显示在卡片中。", Toast.LENGTH_LONG).show()
        }
    val addr = remember(link) { subscriptionAddress(link.trim()) }
    val invalidLabel = label.contains("://") || '?' in label || label.any { it.isISOControl() }
    val invalidLink = link.isNotBlank() && addr == null
    val unsupported = route == TrafficRoute.SEOUL && addr != null && addr.port !in listOf(443, 8443)
    val canSave =
        !busy &&
            label.isNotBlank() &&
            !invalidLabel && (mode==0||manual!=null) && (route!=TrafficRoute.SEOUL||hasServer) &&
            !invalidLink &&
            !unsupported &&
            (link.isNotBlank() || row != null)
    val choices = listOf(0, 1, 3, 7, 14)
    Dialog(
        onDismissRequest = { if (!busy) close() },
        properties =
            DialogProperties(
                securePolicy = SecureFlagPolicy.SecureOn,
                usePlatformDefaultWidth = false,
            ),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .systemBarsPadding()
                .imePadding()
                .padding(14.dp)
                .clip(Corners)
                .background(Paper)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Strong(if (row == null) "添加节点订阅" else "编辑订阅", 21, modifier = Modifier.weight(1f))
                Tool(Mark.CLOSE, "取消", Quiet, Panel) { if (!busy) close() }
            }
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                OutlinedTextField(
                    label,
                    { label = it.take(36) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    isError = invalidLabel,
                    label = { Text("服务商或套餐名称") },
                    shape = RoundedCornerShape(16.dp),
                )
                if (invalidLabel) Small("名称会显示在桌面上，请不要填写链接。", Copper)
                OutlinedTextField(
                    link,
                    { link = it.trim() },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (row == null) "HTTPS 订阅链接" else "更换链接，留空保留原链接") },
                    isError = invalidLink || unsupported,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                    shape = RoundedCornerShape(16.dp),
                )
                when {
                    invalidLink -> Small("请粘贴服务商提供的完整 HTTPS 订阅地址，不含用户名、密码或锚点。", Copper, lines = 4)
                    unsupported -> Small("这个端口只能用手机直接查询。", Copper)
                    else -> Small("链接加密保存在本机，复制时会写入系统剪贴板。", lines = 3)
                }
                Strong("查询方式", 15)
                Options(TrafficRoute.entries.map { it.label }, route.ordinal) {
                    route = TrafficRoute.entries[it]
                }
                Small(
                    when (route) {
                        TrafficRoute.AUTO -> if(hasServer)"手机优先，必要时将链接发给已配对的服务器代查。" else "本机查询。配对自己的服务器后可使用代查。"
                        TrafficRoute.PHONE -> "手机直接读取服务商的流量信息，链接不发往服务器。"
                        TrafficRoute.SEOUL -> if(hasServer)"每次将链接发给服务器代查，只返回套餐数字和到期时间。" else "请先在连接设置中配对服务器，或选择手机查询。"
                    },
                    lines = 4,
                )
                if(route!=TrafficRoute.SEOUL){
                    Strong("订阅兼容模式",15)
                    ChoiceRow(TrafficClient.entries.map{it.label},client.ordinal){client=TrafficClient.entries[it]}
                    Small("部分服务商按客户端标识返回用量。仅读取响应头，不导入节点，不建立代理。",lines=4)
                }
                HorizontalDivider()
                Strong("套餐到期日",15)
                Options(listOf("服务商","指定日期","按天数"),mode){mode=it}
                if(mode==0){
                    Small("服务商返回  "+expiryDate(row?.usage?.expire)+"。未提供时可以指定日期或天数。",lines=3)
                }else{
                    if(mode==1) TermDate("最后有效日",date){date=it}
                    else{
                        TermDate("开始日期",start){start=it}
                        OutlinedTextField(count,{count=it.filter(Char::isDigit).take(5)},Modifier.fillMaxWidth(),
                            singleLine=true,label={Text("有效天数（含开始日）")},suffix={Text("天")},
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                            isError=manual==null,shape=RoundedCornerShape(16.dp))
                        ChoiceRow(listOf("30 天","90 天","180 天","365 天"),listOf(30,90,180,365).indexOf(count.toIntOrNull()?:0)){
                            count=listOf(30,90,180,365)[it].toString()
                        }
                    }
                    if(manual!=null)Small("有效至  "+expiryDate(manual)+"  ·  手动设置优先，后续刷新不会覆盖。",Iris,lines=3)
                    else Small("请填写 1 至 36500 天。",Copper)
                }
                Strong("到期提醒", 15)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    choices.forEach { value ->
                        val checked = lead == value
                        Box(
                            Modifier.weight(1f)
                                .clip(CircleShape)
                                .background(if (checked) Navy else Panel)
                                .clickable {
                                    lead = value
                                    if (
                                        value > 0 &&
                                            Build.VERSION.SDK_INT >= 33 &&
                                            !TrafficAlerts.allowed(c)
                                    )
                                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                .height(40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Small(
                                if (value == 0) "关" else value.toString() + " 天",
                                if (checked) Color.White else Quiet,
                                lines = 1,
                            )
                        }
                    }
                }
                if (lead > 0) Small("提前 " + lead + " 天和到期时各提醒一次。没有到期日期时不会发送通知。", lines = 3)
                if (issue.isNotBlank()) Notice(issue, true)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (row != null)
                    TextButton(enabled = !busy, onClick = remove) { Text("删除订阅", color = Copper) }
                Spacer(Modifier.weight(1f))
                Button(
                    enabled = canSave,
                    onClick = { save(label.trim(), link.trim(), route, lead,manual,client) },
                ) {
                    Text(if (busy) "保存中" else if (row == null) "添加并查询" else "保存更改")
                }
            }
        }
    }
}

@Composable
internal fun TrafficDesk(active: Boolean) {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val accounts by TrafficStore.rows.collectAsState()
    val inFlight by TrafficStore.checking.collectAsState()
    val entries = accounts.orEmpty()
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TrafficLine?>(null) }
    var removing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var formError by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    var notifications by remember { mutableStateOf(TrafficAlerts.allowed(c)) }
    var plan by remember { mutableStateOf(false) }
    var frequency by remember { mutableIntStateOf(RefreshPlan.TRAFFIC.minutes(c)) }
    fun run(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: DuplicateAddress) {
                formError = "已经添加过这条链接。"
            } catch (_: IllegalArgumentException) {
                formError = "请检查地址和查询方式。"
            } catch (_: Exception) {
                val msg = "无法访问本机订阅记录，请检查设备解锁状态和存储空间。"
                if (open) formError = msg else issue = msg
            } finally {
                saving = false
            }
        }
    }
    fun edit(target: TrafficLine?) {
        editing = target
        open = true
        formError = ""
        removing = false
    }
    LaunchedEffect(owner, active) {
        if (active)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                notifications = TrafficAlerts.allowed(c)
                try {
                    TrafficStore.load(c)
                    issue = ""
                    val delayMinutes = RefreshPlan.TRAFFIC.minutes(c)
                    val whenOpened = System.currentTimeMillis() / 1000
                    if (
                        delayMinutes > 0 &&
                            TrafficStore.rows.value.orEmpty().any {
                                whenOpened - it.attempt > delayMinutes * 60L
                            }
                    ) {
                        launch {
                            try {
                                TrafficStore.poll(c, olderThan = whenOpened - delayMinutes * 60L)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                issue = "上次查询未完成，可以稍后重试。"
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    issue = "订阅记录暂时无法读取，已保留原文件。"
                }
                while (true) {
                    now = System.currentTimeMillis() / 1000
                    delay(30000)
                }
            }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = screenPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Heading(
                "节点管理",
                if (entries.isEmpty()) "服务商订阅"
                else
                    entries.size.toString() +
                        " 份订阅  ·  " +
                        entries.count { it.due(now) } +
                        " 份临近或已到期",
            ) {
                if (entries.isNotEmpty())
                    Tool(Mark.REFRESH, "刷新全部订阅") { run { TrafficStore.poll(c) } }
                Tool(Mark.ADD, "添加节点订阅", Color.White, Navy) { edit(null) }
            }
        }
        if (issue.isNotBlank()) item { Notice(issue, true) }
        if (accounts == null && issue.isBlank())
            item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (accounts != null && entries.isEmpty() && issue.isBlank())
            item {
                PanelBox(color = Cream, pad = 20) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Glyph(Mark.TRAFFIC, Olive, 31.dp)
                            Spacer(Modifier.height(13.dp))
                            Strong("还没有订阅", 21, Olive)
                            Small("按套餐查看剩余流量", Olive)
                        }
                        Meter(null, Modifier.size(101.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { edit(null) },
                        colors = ButtonDefaults.buttonColors(containerColor = Navy),
                    ) {
                        Text("添加第一份订阅")
                    }
                }
            }
        if (entries.any { it.leadDays > 0 } && !notifications)
            item {
                Shortcut(Mark.ALERT, "通知尚未开启", "允许通知后才能收到到期提醒", Copper, SoftOrange) {
                    c.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
                    )
                }
            }
        itemsIndexed(entries, key = { _, t -> t.id }) { index, t ->
            UsageTile(
                t,
                index == 0,
                now,
                t.id in inFlight,
                entries.size > 1,
                copy = {
                    run {
                        TrafficStore.copy(c, t.id)
                        if (Build.VERSION.SDK_INT < 33)
                            Toast.makeText(c, "已复制订阅链接", Toast.LENGTH_SHORT).show()
                    }
                },
                edit = { edit(t) },
                pin = { run { TrafficStore.first(c, t.id) } },
                refresh = { run { TrafficStore.poll(c, t.id) } },
            )
        }
        item {
            Shortcut(Mark.CLOCK, "自动查询", "可独立设置到期提醒", Plum, SoftPlum, interval(frequency)) {
                plan = true
            }
        }
        item { Small("流量来自服务商的订阅响应。服务商未返回的字段会标为「未提供」，仍可以复制链接。不会在手机上建立 VPN 连接。", lines = 5) }
    }
    if (plan)
        AlertDialog(
            onDismissRequest = { plan = false },
            title = { Strong("节点流量刷新间隔", 20) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RefreshPlan.choices.forEach { n ->
                        TextButton(
                            onClick = {
                                RefreshPlan.TRAFFIC.set(c, n)
                                frequency = n
                                plan = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(interval(n))
                            Spacer(Modifier.weight(1f))
                            if (n == frequency) Glyph(Mark.DONE, Lime, 17.dp)
                        }
                    }
                    Small("选择仅手动后，已知到期日的本地提醒仍会保留。", lines = 3)
                }
            },
            confirmButton = { TextButton(onClick = { plan = false }) { Text("取消") } },
        )
    if (open && !removing)
        EditTraffic(editing, saving, formError, { open = false }, { removing = true }) {
            name,
            link,
            route,
            lead,manual,client ->
            saving = true
            val previous = editing
            run {
                val id = TrafficStore.save(c, previous?.id, name, link, route, lead,manual,client)
                open = false
                saving = false
                notifications = TrafficAlerts.allowed(c)
                if (link.isNotBlank() || route != previous?.route || client!=previous.client) TrafficStore.poll(c, id)
            }
        }
    if (open && removing)
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Strong("删除这份订阅？", 19) },
            text = { Text("将从手机移除链接、用量和到期提醒。服务商的套餐不受影响。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        saving = true
                        run {
                            try {
                                editing?.let { TrafficStore.delete(c, it.id) }
                                open = false
                            } finally {
                                removing = false
                            }
                        }
                    },
                    enabled = !saving,
                ) {
                    Text("删除", color = Copper)
                }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("取消") } },
        )
}
