package site.litzs.pulse.beecount

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import site.litzs.pulse.data.Part
import site.litzs.pulse.ui.Small

/** Only manual navigation. No account, book, category, value, note or capability is sent. */
private val destinations = listOf(
    "流水" to "open?page=transactions",
    "统计" to "open?page=statistics",
    "资产" to "open?page=assets",
    "预算" to "open?page=budget",
    "记支出" to "new?type=expense",
    "记收入" to "new?type=income",
)

@Composable
internal fun BeeAppLink(enabled: Boolean) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { open = !open }) {
        Text(if (open) "收起原版应用入口" else "已安装蜜蜂记账？打开原版应用")
    }
    if (!open) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Small("仅跳转到本机已安装的蜜蜂记账。两个应用各自保存数据，跳转不传递账单或授权。", lines = 4)
        LocalGrid(destinations) { target, modifier ->
            LocalChip(target.first, modifier = modifier) {
                if (!enabled || !Part.BEECOUNT.enabled(context)) return@LocalChip
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("beecount://${target.second}"))
                    .setPackage("com.tntlikely.beecount")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                unavailable = try {
                    context.startActivity(intent)
                    false
                } catch (_: ActivityNotFoundException) { true } catch (_: SecurityException) { true }
            }
        }
        if (unavailable) Small("未找到支持此入口的蜜蜂记账。也可以从另一台设备导入原版导出文件。", lines = 4)
    }
}
