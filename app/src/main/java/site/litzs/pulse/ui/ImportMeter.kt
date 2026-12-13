package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import site.litzs.pulse.reader.RuleDocument
import java.util.Locale

@Composable
internal fun ImportMeter(doc: RuleDocument, visible: Int, selected: Int) {
    val fraction = doc.fraction(selected)
    val percent = String.format(Locale.ROOT, "%.1f", fraction * 100).removeSuffix(".0")
    Column(Modifier.fillMaxWidth().padding(top = 7.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Small("已选 " + selected + " / " + doc.items.size + "  ·  " + percent + "%",
                Tide, Modifier.weight(1f))
            Small("当前显示 " + visible)
        }
        Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(4.dp).background(Line, CircleShape)) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Tide, CircleShape))
        }
        Small("原始 " + doc.rawCount + "  ·  重复 " + doc.duplicates + "  ·  格式或类型不符 " + doc.excluded)
    }
}
