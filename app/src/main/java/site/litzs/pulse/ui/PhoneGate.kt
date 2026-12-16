package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.*
import site.litzs.pulse.R
import site.litzs.pulse.data.*
import site.litzs.pulse.widget.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer

@Composable
internal fun PhoneGate(content: @Composable () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val repo = remember { SettingsRepository(ctx) }
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf(false) }

    var initializing by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        initializing = true
        problem = false
        try {
            withContext(Dispatchers.IO) {
                locked = repo.hasBinding()
                access = repo.canEnter()
            }
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { problem = true }
        finally { initializing = false }
        if (access) launch(Dispatchers.IO) {
            try {
                RemoteWidget().updateAll(ctx)
                QuotaWidgetProvider.update(ctx)
                ShelfCards.parts.forEach { ShelfCards.redraw(ctx, it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {}
        }
    }
    if (initializing) { StartingPanel(); return }
    if (access) { content(); return }
    Column(
        Modifier.fillMaxSize().background(Paper).systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.ic_launcher_foreground),null,
                Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(ColorLitz))
            Strong("Litz",32)
        }
        Image(painterResource(R.drawable.art_coast),null,
            Modifier.fillMaxWidth().height(144.dp).clip(RoundedCornerShape(24.dp)),contentScale=ContentScale.Crop)
        if (problem) {
            Strong("暂时无法读取本机密钥",22)
            Small("请解锁手机后重试。已有资料会保留。")
            Button(onClick={attempt++}) {Text("重试")}
            return@Column
        }
        Strong(if(locked) "重新绑定这台手机" else "从这里开始",25)
        if (!locked) {
            Small("书房、摘录、订阅管理与桌面卡片可以独立使用。想要监控设备时，再从连接设置配对。",lines=4)
            FilledTonalButton(onClick={scope.launch{repo.useLocally();attempt++}},modifier=Modifier.fillMaxWidth().height(50.dp)) {Text("仅本机使用")}
            HorizontalDivider(color=Line)
        }
        PanelBox {
            Strong("连接自己的服务器",18)
            Spacer(Modifier.height(8.dp))
            ServicePairing(locked || ServiceProfile.migrated){ attempt++ }
        }
        ProjectGuideLink()
    }
}

internal val ColorLitz = androidx.compose.ui.graphics.Color(0xFF112940)
@Composable
internal fun StartingPanel() {
    // Draw only while local state is opening. No artificial minimum launch duration.
    val sun = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(sun) { sun.animateTo(1f, androidx.compose.animation.core.tween(630)) }
    Box(Modifier.fillMaxSize().background(Paper), contentAlignment = androidx.compose.ui.Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val light = sun.value
            drawRect(Brush.verticalGradient(listOf(Paper, Color(0xfff6f3eb),Color(0xffe1efed)),
                startY = h*.40f, endY = h))
            fun ridge(ink: Color, start: Float, sink: Float, peak: Float, far: Float, finish: Float) {
                val path = Path().apply {
                    moveTo(0f,h*start)
                    cubicTo(w*.22f,h*sink,w*.37f,h*peak,w*.57f,h*far)
                    cubicTo(w*.74f,h*(far+.08f),w*.82f,h*(finish-.02f),w,h*finish)
                    lineTo(w,h)
                    lineTo(0f,h)
                    close()
                }
                drawPath(path, ink)
            }
            drawCircle(Color(0xffffce91), size.minDimension*.087f, Offset(w*.72f,h*(.83f-.055f*light)))
            ridge(Color(0xffdce9e4),.84f,.85f,.697f,.775f,.80f)
            ridge(Color(0xffbacfcf),.91f,.793f,.903f,.842f,.77f)
            ridge(Color(0xff7eaba9),.81f,.81f,.841f,.90f,.86f)
            ridge(Color(0xff326d70),.91f,.90f,.96f,.936f,.88f)
            repeat(3) { i ->
                val x = w * (.21f + i*.059f + .02f*light)
                val y = h * (.722f - (i%2)*.02f - i*.011f)
                val arm = size.minDimension * (.012f + .002f*i)
                for (sign in listOf(-1,1)) drawLine(Tide,Offset(x,y),Offset(x+arm*sign,y-arm*.52f),
                    strokeWidth=1.4.dp.toPx(),cap=StrokeCap.Round)
            }
        }
        Column(Modifier.systemBarsPadding().offset(y=(-28).dp),
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.ic_launcher_foreground),null,
                Modifier.size(100.dp).clip(CircleShape).background(ColorLitz))
            Spacer(Modifier.height(14.dp))
            Box(Modifier.graphicsLayer { alpha=.50f+.50f*sun.value; translationY=(1f-sun.value)*7.dp.toPx() }) {
                Strong("Litz", 30, Navy)
            }
        }
    }
}
