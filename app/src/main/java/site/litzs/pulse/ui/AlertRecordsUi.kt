package site.litzs.pulse.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.AlertRecord
import site.litzs.pulse.data.alertTimeText
import site.litzs.pulse.data.alertVisibilityText

/**
 * Inline explanation panel used near each existing alert setting. Expanding or pressing back
 * only changes local UI state; it never queues, dismisses, marks or rewrites any alert.
 */
@Composable
internal fun AlertRecordsPanel(
    records: List<AlertRecord>,
    title: String = "提醒记录",
    testTag: String = "alert-records",
    initiallyOpen: Boolean = false,
    showExplanations: Boolean = true,
) {
    var open by rememberSaveable { mutableStateOf(initiallyOpen) }
    BackHandler(enabled = open) { open = false }
    PanelBox(Modifier.testTag(testTag), pad = 14) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Strong(title, 16, Tide)
                if (showExplanations) Small("只记录实际处理结果；未显示的不猜测", lines = 2)
            }
            TextButton(
                { open = !open },
                Modifier.testTag(testTag + "-toggle"),
            ) {
                Text(if (open) "收起" else "查看（${records.size}）")
            }
        }
        if (open) {
            if (showExplanations) {
                Spacer(Modifier.height(6.dp))
                Small(
                    "记录来自实际同步/抓取数据与系统通知调用结果。已提交系统通知只说明系统接受了调用，不代表用户已经看到；是否显示、折叠或出声由系统与用户决定。",
                    lines = 6,
                )
            }
            if (records.isEmpty()) {
                Spacer(Modifier.height(6.dp))
                Small(if (showExplanations) "暂无提醒记录。升级前的提醒不补记，无法确认的内容不会猜测。"
                    else "暂无提醒记录", lines = 4)
            } else {
                records.forEachIndexed { index, record ->
                    Column(
                        Modifier.fillMaxWidth().testTag("$testTag-record-$index"),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Spacer(Modifier.height(8.dp))
                        Strong(record.source, 14, Tide, lines = 2)
                        Small(record.outcome.label, Copper, lines = 2)
                        val timing = buildString {
                            append("数据时间：").append(alertTimeText(record.dataTime))
                            append(" · 处理时间：").append(alertTimeText(record.attemptTime))
                            if (record.scheduledTime > 0L) {
                                append(" · 计划：").append(alertTimeText(record.scheduledTime))
                            }
                        }
                        Small(timing, lines = 3)
                        val reason = if (showExplanations) record.reasonText() else record.detail.trim()
                        if (reason.isNotEmpty()) Small("原因：" + reason, lines = 6)
                        if (showExplanations) Small(alertVisibilityText(), lines = 2)
                    }
                }
                TextButton({ open = false }, Modifier.testTag(testTag + "-close")) {
                    Text("收起提醒记录")
                }
            }
        }
    }
}
