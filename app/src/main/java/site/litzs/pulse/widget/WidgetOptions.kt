package site.litzs.pulse.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.*
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import site.litzs.pulse.data.NodeOptions
import site.litzs.pulse.data.ServiceProfile
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.data.SettingsState
import site.litzs.pulse.ui.theme.ChajianTheme

internal data class Device(
    val name: String,
    val title: String,
    val short: String,
    val node: String,
    val group: String = "云主机",
) {
    companion object {
        val PC = Device("PC", "主电脑", "主电脑", "pc", "个人设备")
        val LINUX = Device("LINUX", "Linux 主机", "Linux", "linux")
        val WINDOWS = Device("WINDOWS", "Windows 主机", "Windows", "windows")
        val SEOUL = Device("SEOUL", "服务器", "服务器", "seoul")
        val entries = listOf(PC, LINUX, WINDOWS, SEOUL)

        fun all(s: SettingsState): List<Device> {
            val extra =
                s.fleet?.linked.orEmpty().map { (k, n) ->
                    Device(k, n.name, n.name.take(10), k, "新设备")
                }
            val classic=if(ServiceProfile.migrated || !s.loaded)entries else entries.filter { d->
                d==SEOUL || s.fleet?.nodes?.get(d.node)!=null || d==PC && s.fleet?.desktop!=null || d.node in s.nodeOptions
            }
            return (classic + extra)
                .map { d ->
                    val opt = s.nodeOptions[d.node] ?: NodeOptions()
                    val title = opt.label.ifBlank { s.serverLabels[d.node].orEmpty() }
                    d.copy(
                        title = title.ifBlank { d.title },
                        short = title.take(10).ifBlank { d.short },
                        group = opt.group.ifBlank { d.group },
                    )
                }
                .sortedByDescending { s.nodeOptions[it.node]?.pinned == true }
        }

        fun visible(s: SettingsState) = all(s).filter { s.nodeOptions[it.node]?.hidden != true }
    }
}

internal enum class Face(
    val title: String,
    val subtitle: String,
    val bg: Color,
    val ink: Color,
    val accent: Color,
    val surface: Color,
) {
    ORBIT(
        "海岸电台",
        "水色仪表 · 双圈读数",
        Color(0xffe1f2ec),
        Color(0xff143c36),
        Color(0xff157462),
        Color(0xffc5ddd3),
    ),
    PAPER(
        "山野手记",
        "等高线 · 横向分段",
        Color(0xfffaf1de),
        Color(0xff363c32),
        Color(0xff527151),
        Color(0xffe4dcc9),
    ),
    TERMINAL(
        "月面观测",
        "深空紫 · 纵向刻度",
        Color(0xff272443),
        Color(0xfffaf7ff),
        Color(0xffb9b8ff),
        Color(0xff474365),
    ),
    GRAPH(
        "负载曲线",
        "墨蓝 · 多机趋势",
        Color(0xff15273e),
        Color(0xfff0f5ff),
        Color(0xff89dfc2),
        Color(0xff314461),
    ),
    BLOCKS(
        "彩色分区",
        "拼色矩阵 · 设备分栏",
        Color(0xfff5f6f9),
        Color(0xff19283d),
        Color(0xff385797),
        Color(0xffdbe2ef),
    ),
    TABLE(
        "精简列表",
        "黑白 · 数值对照",
        Color(0xfff9fafc),
        Color(0xff142331),
        Color(0xff41556a),
        Color(0xffdee5ec),
    ),
}

internal val faceKey = stringPreferencesKey("face")
internal val devicesKey = stringSetPreferencesKey("devices")

internal fun faceOf(p: Preferences) =
    Face.entries.firstOrNull { it.name == p[faceKey] } ?: Face.ORBIT

internal fun devicesOf(p: Preferences, settings: SettingsState = SettingsState()): List<Device> {
    val desired = p[devicesKey]
    val available = Device.visible(settings)
    // Decode an existing card even when no fresh fleet has arrived after an upgrade.
    val visible = if(settings.fleet==null && !desired.isNullOrEmpty())
        (available+Device.entries.filter{it.name in desired && settings.nodeOptions[it.node]?.hidden!=true}).distinctBy{it.name}
    else available
    if (
        desired == null ||
            desired.none {
                it in Device.entries.map { d -> d.name } || it.matches(Regex("n[a-f0-9]{16}"))
            }
    )
        return visible.take(4)
    return visible.filter { it.name in desired }.take(6)
}

class WidgetOptions : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val widgetId =
            intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID,
            )
        val owner = AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)?.provider
        if (
            owner?.packageName != packageName ||
                owner.className != RemoteWidgetReceiver::class.java.name
        ) {
            finish()
            return
        }
        val previewBox = widgetPreviewBox(AppWidgetManager.getInstance(this).getAppWidgetOptions(widgetId))
        lifecycleScope.launch {
            val id = GlanceAppWidgetManager(this@WidgetOptions).getGlanceIdBy(widgetId)
            if (!SettingsRepository(this@WidgetOptions).canEnter()) {
                startActivity(
                    android.content.Intent(
                        this@WidgetOptions,
                        site.litzs.pulse.MainActivity::class.java,
                    )
                )
                finish()
                return@launch
            }
            val saved = widgetPreferences(this@WidgetOptions, id, widgetId)
            val repo = SettingsRepository(this@WidgetOptions)
            val initial = repo.current()
            setContent {
                ChajianTheme {
                    var face by rememberSaveable { mutableStateOf(faceOf(saved).name) }
                    var devices by rememberSaveable {
                        mutableStateOf<List<String>>(
                            ArrayList(devicesOf(saved, initial).map { it.name })
                        )
                    }
                    var style by
                        rememberSaveable(stateSaver = PlateStyle.saver) {
                            mutableStateOf(PlateStyle.read(saved))
                        }
                    var saving by remember { mutableStateOf(false) }
                    var message by rememberSaveable { mutableStateOf("") }
                    val settings by repo.settings.collectAsState(initial = initial)
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize()
                                .systemBarsPadding()
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                        ) {
                            Column(
                                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("这张小组件", style = MaterialTheme.typography.headlineMedium)
                                if (devices.isNotEmpty())
                                    PlatePreview(
                                        Face.valueOf(face),
                                        widgetReadings(
                                            settings,
                                            Device.visible(settings).filter { it.name in devices },
                                        ),
                                        Modifier.fillMaxWidth()
                                            .aspectRatio(previewBox.aspectRatio)
                                            .clip(RoundedCornerShape(14.dp))
                                            .testTag("widget-options-preview"),
                                        style,
                                    )
                                StyleControls(
                                    style,
                                    Face.valueOf(face) in
                                        listOf(Face.ORBIT, Face.PAPER, Face.TERMINAL),
                                ) {
                                    style = it
                                }
                                Text(
                                    "显示设备 · 已选 ${devices.size} / 6",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Device.visible(settings).forEach { device ->
                                    FilterChip(
                                        selected = device.name in devices,
                                        enabled = device.name in devices || devices.size < 6,
                                        onClick = {
                                            devices =
                                                ArrayList(
                                                    if (device.name in devices)
                                                        devices - device.name
                                                    else devices + device.name
                                                )
                                        },
                                        label = { Text(device.title) },
                                        leadingIcon =
                                            if (device.name in devices) {
                                                { Text("✓") }
                                            } else null,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                Text("卡片样式", style = MaterialTheme.typography.titleMedium)
                                Face.entries.forEach { choice ->
                                    Surface(
                                        onClick = { face = choice.name },
                                        color = choice.bg,
                                        shape =
                                            RoundedCornerShape(
                                                if (choice == Face.ORBIT) 18.dp else 7.dp
                                            ),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.padding(14.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Column {
                                                Text(
                                                    choice.title,
                                                    color = choice.ink,
                                                    fontSize = 19.sp,
                                                )
                                                Text(
                                                    choice.subtitle,
                                                    color = choice.accent,
                                                    fontSize = 13.sp,
                                                )
                                            }
                                            RadioButton(
                                                selected = face == choice.name,
                                                onClick = null,
                                                colors =
                                                    RadioButtonDefaults.colors(
                                                        selectedColor = choice.accent,
                                                        unselectedColor = choice.accent,
                                                    ),
                                            )
                                        }
                                    }
                                }
                                if (message.isNotBlank())
                                    Text(
                                        message,
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                            }
                            Button(
                                enabled = devices.isNotEmpty() && !saving,
                                onClick = {
                                    saving = true
                                    message = ""
                                    lifecycleScope.launch {
                                        try {
                                            updateAppWidgetState(this@WidgetOptions, id) { p ->
                                                style.save(p)
                                                p[faceKey] = face
                                                p[devicesKey] = devices.toSet()
                                                p[manuallyConfigured] = true
                                            }
                                            RemoteWidget().update(this@WidgetOptions, id)
                                            WidgetListChanges.invalidate()
                                            setResult(
                                                RESULT_OK,
                                                Intent()
                                                    .putExtra(
                                                        AppWidgetManager.EXTRA_APPWIDGET_ID,
                                                        widgetId,
                                                    ),
                                            )
                                            finish()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            message = "无法保存这张卡片的样式，请重试。"
                                            saving = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text("应用到这张小组件")
                            }
                        }
                    }
                }
            }
        }
    }
}
