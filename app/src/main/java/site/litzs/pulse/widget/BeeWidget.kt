package site.litzs.pulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import site.litzs.pulse.MainActivity
import site.litzs.pulse.R
import site.litzs.pulse.beecount.*
import site.litzs.pulse.data.Part
import java.math.BigDecimal
import java.time.LocalDate

/** The launcher receives only the selected totals. No transactions, book names or cloud access. */
class BeeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetListChanges.invalidate()
        val pending = goAsync()
        scope.launch {
            try { refreshNow(context.applicationContext) } finally { pending.finish() }
        }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        prefs(context).edit().apply { ids.forEach { remove("mode-$it") } }.apply()
        WidgetListChanges.invalidate()
    }

    companion object {
        const val OPEN = "site.litzs.pulse.OPEN_BEE_LOCAL"
        const val NEW = "site.litzs.pulse.NEW_BEE_LOCAL"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lock = Mutex()
        private fun component(c: Context) = ComponentName(c, BeeWidget::class.java)
        private fun prefs(c: Context) = c.getSharedPreferences("bee_widget_visibility", 0)
        fun ids(c: Context) = AppWidgetManager.getInstance(c).getAppWidgetIds(component(c)).sorted()
        fun pin(c: Context) = AppWidgetManager.getInstance(c).requestPinAppWidget(component(c), null, null)
        fun mode(c: Context, id: Int) = prefs(c).getInt("mode-$id", 0)
        fun select(c: Context, id: Int, mode: Int) {
            if (!Part.BEECOUNT.enabled(c) || id !in ids(c)) return
            prefs(c).edit().putInt("mode-$id", mode.coerceIn(0, 3)).apply()
            refresh(c)
        }
        fun refresh(c: Context) {
            val app = c.applicationContext
            scope.launch { refreshNow(app) }
        }
        suspend fun changed(c: Context, enabled: Boolean) = withContext(Dispatchers.IO) {
            if (!enabled) prefs(c).edit().clear().commit()
            refreshNow(c)
        }

        private fun link(c: Context, action: String) = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java).setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        private suspend fun refreshNow(c: Context) = lock.withLock {
            val manager = AppWidgetManager.getInstance(c)
            val cards = ids(c)
            if (cards.isEmpty()) return@withLock
            val book = if (Part.BEECOUNT.enabled(c) && cards.any { mode(c, it) != 0 }) {
                runCatching { BeeLocalVault.read(c)?.takeUnless { it.hidden }?.active }.getOrNull()
            } else null
            val today = LocalDate.now()
            val totals = runCatching { book?.totals(today) }.getOrNull()
            fun n(v: Long) = BigDecimal.valueOf(v, 4).stripTrailingZeros().toPlainString()
            for (id in cards) {
                val on = Part.BEECOUNT.enabled(c)
                val display = if (on && book != null && totals != null) mode(c, id) else 0
                var heading = if (on) "本期收支  ••••" else "模块已停用"
                var detail = if (on) "打开本机账本" else "前往设置重新启用"
                if (totals != null && book != null) when (display) {
                    1 -> {
                        heading = "结余 " + n(Math.subtractExact(totals.income, totals.expense))
                        detail = "收入 " + n(totals.income) + "   支出 " + n(totals.expense)
                    }
                    2 -> {
                        heading = if (book.budget > 0) "预算剩余 " + n(book.budget - totals.spent) else "尚未设置预算"
                        detail = "已用 " + n(totals.spent)
                    }
                    3 -> {
                        heading = "净资产 " + n(totals.net)
                        detail = "资产 " + n(totals.assets) + "   负债 " + n(totals.debts)
                    }
                }
                val views = RemoteViews(c.packageName, R.layout.widget_bee).apply {
                    setTextViewText(R.id.bee_period, if (display > 0) "本机 · " + book?.currency else "蜜蜂记账")
                    setTextViewText(R.id.bee_headline, heading)
                    setTextViewText(R.id.bee_detail, detail)
                    setTextViewText(R.id.bee_quick, if (on) "＋ 记一笔" else "设置")
                    setOnClickPendingIntent(R.id.bee_panel, link(c, OPEN))
                    setOnClickPendingIntent(R.id.bee_quick, link(c, NEW))
                }
                runCatching { manager.updateAppWidget(id, views) }
            }
        }
    }
}

@Composable
internal fun BeeWidgetSample(ids: List<Int>, manage: Boolean, add: () -> Unit) {
    val c = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("蜜蜂记账 · 快速记一笔", style = MaterialTheme.typography.titleMedium)
            Text("已添加 ${ids.size} 张。默认隐藏金额，可在「已在桌面」选择显示内容。")
            if (manage) {
                Text("开启后桌面可读取当前本机账本的汇总，切换账本时同步切换。关闭模块会恢复隐藏。")
                ids.forEachIndexed { i, id ->
                    key(id) {
                        var mode by remember { mutableIntStateOf(BeeWidget.mode(c, id)) }
                        Text("卡片 ${i + 1} · #$id")
                        Row(Modifier.fillMaxWidth()) {
                            listOf("隐藏", "收支", "预算", "净值").forEachIndexed { index, title ->
                                TextButton(onClick = {
                                    BeeWidget.select(c, id, index)
                                    mode = BeeWidget.mode(c, id)
                                }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                                    Text(if (index == mode) "✓$title" else title)
                                }
                            }
                        }
                    }
                }
            }
            TextButton(onClick = add) { Text("添加到桌面") }
        }
    }
}
