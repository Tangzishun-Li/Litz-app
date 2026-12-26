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

private val beeWidgetModes = listOf("隐藏", "收支", "预算", "净值", "今日", "打卡", "消费", "常用", "最近", "计划")

/** The launcher only receives the selected summary. No notes, book names, IDs or cloud access. */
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
        const val TARGET = "site.litzs.pulse.BEE_WIDGET_TARGET"
        const val OPEN = "site.litzs.pulse.OPEN_BEE_LOCAL"
        const val NEW = "site.litzs.pulse.NEW_BEE_LOCAL"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lock = Mutex()
        private val publication = BeeWidgetPublication()
        private fun component(c: Context) = ComponentName(c, BeeWidget::class.java)
        private fun prefs(c: Context) = c.getSharedPreferences("bee_widget_visibility", 0)
        fun ids(c: Context) = AppWidgetManager.getInstance(c).getAppWidgetIds(component(c)).sorted()
        fun pin(c: Context) = AppWidgetManager.getInstance(c).requestPinAppWidget(component(c), null, null)
        fun mode(c: Context, id: Int) = if (BeePrivacy.enabled(c)) 0 else prefs(c).getInt("mode-$id", 0)
        fun select(c: Context, id: Int, mode: Int) {
            synchronized(publication) {
                if (!Part.BEECOUNT.enabled(c) || BeePrivacy.enabled(c) || id !in ids(c)) return
                prefs(c).edit().putInt("mode-$id", mode.coerceIn(0, beeWidgetModes.lastIndex)).apply()
            }
            refresh(c)
        }

        // Replace already published RemoteViews immediately. An older refresh may
        // still be reading the vault, so recheck the setting at publication too.
        internal fun privacyChanged(c: Context) {
            val app = c.applicationContext
            synchronized(publication) {
                if (BeePrivacy.enabled(app)) {
                    runCatching { prefs(app).edit().clear().commit() }
                    runCatching {
                        val manager = AppWidgetManager.getInstance(app)
                        val hidden = coveredViews(app)
                        ids(app).forEach { id -> runCatching { manager.updateAppWidget(id, hidden) } }
                    }
                }
            }
            WidgetListChanges.invalidate()
            refresh(app)
        }

        internal fun invalidate(before: BeeLibrary?, saved: BeeLibrary) = publication.invalidate(
            hidden = saved.hidden, switched = before?.activeId != saved.activeId,
        )

        // IO only, after releasing the vault. Serialize with any send already in progress.
        internal fun afterSave(c: Context, ticket: BeeWidgetPublication.Ticket, saved: BeeLibrary) {
            runCatching {
                publication.coverIfNeeded {
                    AppWidgetManager.getInstance(c).updateAppWidget(component(c), coveredViews(c))
                }
            }
            if (ticket !== publication.current) return
            val book = if (!saved.hidden && Part.BEECOUNT.enabled(c) && !BeePrivacy.enabled(c)) saved.active else null
            scope.launch { refreshNow(c, ticket) { book } }
        }

        fun refresh(c: Context) {
            val app = c.applicationContext
            scope.launch { refreshNow(app) }
        }
        suspend fun changed(c: Context, enabled: Boolean) = withContext(Dispatchers.IO) {
            if (!enabled) prefs(c).edit().clear().commit()
            refreshNow(c)
        }

        private fun link(c: Context, action: String, target: Int = 0) = PendingIntent.getActivity(
            c, target, Intent(c, MainActivity::class.java).setAction(action).putExtra(TARGET, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        private fun coveredViews(c: Context) = RemoteViews(c.packageName, R.layout.widget_bee).apply {
            val on = Part.BEECOUNT.enabled(c)
            val locked = on && BeePrivacy.enabled(c)
            setTextViewText(R.id.bee_period, "蜜蜂记账")
            setTextViewText(R.id.bee_headline, when {
                !on -> "模块已停用"
                locked -> "记账锁已开启"
                else -> "本期收支  ••••"
            })
            setTextViewText(R.id.bee_detail, when {
                !on -> "前往设置重新启用"
                locked -> "验证身份后打开账本"
                else -> "打开本机账本"
            })
            setTextViewText(R.id.bee_quick, if (on) "＋ 记一笔" else "设置")
            setOnClickPendingIntent(R.id.bee_panel, link(c, OPEN))
            setOnClickPendingIntent(R.id.bee_quick, link(c, NEW))
        }

        private suspend fun refreshNow(
            c: Context, ticket: BeeWidgetPublication.Ticket = publication.current,
            read: suspend () -> BeeBookData? = { BeeLocalVault.read(c)?.takeUnless { it.hidden }?.active },
        ) = lock.withLock {
            if (ticket !== publication.current) return@withLock
            val manager = AppWidgetManager.getInstance(c)
            val cards = ids(c)
            if (cards.isEmpty()) return@withLock
            val book = if (Part.BEECOUNT.enabled(c) && !BeePrivacy.enabled(c) && cards.any { mode(c, it) != 0 }) {
                runCatching { read() }.getOrNull()
            } else null
            if (ticket !== publication.current) return@withLock
            val today = LocalDate.now()
            val totals = runCatching { book?.totals(today) }.getOrNull()
            val summary by lazy { book?.let { BeeActivitySummary(it, today) } }
            fun n(v: Long) = BigDecimal.valueOf(v, 4).stripTrailingZeros().toPlainString()
            for (id in cards) {
                val on = Part.BEECOUNT.enabled(c)
                val display = if (on && book != null && totals != null) mode(c, id) else 0
                var quick = if (on) "＋ 记一笔" else "设置"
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
                    4 -> summary?.let {
                        heading = "今日支出 " + n(it.spending.last())
                        detail = "收入 " + n(it.incomeToday) + "   共 ${it.counts.last()} 笔"
                    }
                    5 -> summary?.let {
                        heading = "连续记账 ${it.streak} 天"
                        detail = "近 28 天记录 ${it.recorded} 天 · " + if (it.counts.last() > 0) "今天已记" else "今天还没记"
                    }
                    6 -> summary?.let {
                        heading = "近 30 天支出 " + n(it.spending.sum())
                        detail = it.rhythm + " " + n(kotlin.math.abs(it.recent - it.prior))
                    }
                    7 -> {
                        val top = summary?.frequent.orEmpty()
                        heading = if (top.isEmpty()) "快速记账" else "常用 · " + top.take(3).joinToString(" / ")
                        detail = "按近 90 天支出笔数排列"
                        if (top.isNotEmpty()) quick = "＋ " + top.first().take(6)
                    }
                    8 -> {
                        val last = book.entries.filter { it.counted && it.day <= today }.maxByOrNull { it.date }
                        heading = if (last == null) "暂无记录" else (if (last.expense) "最近支出 " else "最近收入 ") + n(last.baseAmount)
                        detail = last?.let { beeStamp.format(it.date) + " · 查看流水" } ?: "记下第一笔"
                    }
                    9 -> {
                        val soon = book.schedules.filter { it.active }.sortedBy { it.next }
                        heading = soon.firstOrNull()?.let { "下次入账 ${it.next}" } ?: "暂无待办"
                        detail = "已启用 ${soon.size} 项周期计划"
                    }
                }
                val views = RemoteViews(c.packageName, R.layout.widget_bee).apply {
                    setTextViewText(R.id.bee_period, if (display > 0) "本机 · " + book?.currency else "蜜蜂记账")
                    setTextViewText(R.id.bee_headline, heading)
                    setTextViewText(R.id.bee_detail, detail)
                    setTextViewText(R.id.bee_quick, quick)
                    setOnClickPendingIntent(R.id.bee_panel, link(c, OPEN, display))
                    setOnClickPendingIntent(R.id.bee_quick, link(c, NEW, if (display == 7) 7 else 0))
                }
                publication.publish(ticket) {
                    runCatching {
                        if (BeePrivacy.enabled(c) && Part.BEECOUNT.enabled(c)) {
                            manager.updateAppWidget(id, coveredViews(c))
                        } else if (display == 0 || Part.BEECOUNT.enabled(c) && mode(c, id) == display) {
                            manager.updateAppWidget(id, views)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BeeWidgetSample(ids: List<Int>, manage: Boolean, add: () -> Unit) {
    val c = LocalContext.current
    val lockEnabled = rememberBeeLockEnabled()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("蜜蜂记账 · 快速记一笔", style = MaterialTheme.typography.titleMedium)
            if (lockEnabled) Text("已添加 ${ids.size} 张。记账锁已开启，桌面不显示任何账本摘要。验证身份后才能记账。")
            else Text("已添加 ${ids.size} 张。默认隐藏金额，可在「已在桌面」选择显示内容。")
            if (manage && !lockEnabled) {
                Text("桌面可见当前本机账本的选定内容。常用会显示分类名，最近会显示交易时间和金额。切换账本时同步切换，关闭模块会恢复隐藏。")
                ids.forEachIndexed { i, id ->
                    key(id) {
                        var mode by remember { mutableIntStateOf(BeeWidget.mode(c, id)) }
                        Text("卡片 ${i + 1} · #$id")
                        LocalGrid(beeWidgetModes.indices.toList(), columns = 4) { index, modifier ->
                            LocalChip(beeWidgetModes[index], mode == index, modifier) {
                                BeeWidget.select(c, id, index)
                                mode = BeeWidget.mode(c, id)
                            }
                        }
                    }
                }
            }
            TextButton(onClick = add) { Text("添加到桌面") }
        }
    }
}
