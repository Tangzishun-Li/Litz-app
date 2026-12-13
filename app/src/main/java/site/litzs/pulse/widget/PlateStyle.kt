package site.litzs.pulse.widget

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.*

private val titleKey = booleanPreferencesKey("plate.title.visible")
private val captionKey = stringPreferencesKey("plate.title.text")
private val artKey = booleanPreferencesKey("plate.art.visible")

internal data class PlateStyle(
    val showTitle: Boolean = true,
    val caption: String = "",
    val showArt: Boolean = true,
) {
    fun title(face: Face) = if (showTitle) caption.trim().ifEmpty { face.title } else ""

    fun save(p: MutablePreferences) {
        p[titleKey] = showTitle
        p[captionKey] = caption
        p[artKey] = showArt
    }

    fun attach(intent: Intent) {
        intent
            .putExtra(titleKey.name, showTitle)
            .putExtra(captionKey.name, caption)
            .putExtra(artKey.name, showArt)
    }

    companion object {
        fun read(p: Preferences) =
            PlateStyle(p[titleKey] ?: true, p[captionKey].orEmpty(), p[artKey] ?: true)

        fun read(intent: Intent) =
            PlateStyle(
                intent.getBooleanExtra(titleKey.name, true),
                intent.getStringExtra(captionKey.name).orEmpty().take(12),
                intent.getBooleanExtra(artKey.name, true),
            )

        val saver =
            listSaver<PlateStyle, Any>(
                save = { listOf(it.showTitle, it.caption, it.showArt) },
                restore = { PlateStyle(it[0] as Boolean, it[1] as String, it[2] as Boolean) },
            )
    }
}

@Composable
internal fun StyleControls(
    style: PlateStyle,
    illustrations: Boolean,
    change: (PlateStyle) -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(18.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("显示样式名称", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (style.showTitle)
                    TextButton(onClick = { editing = true }) {
                        Text(if (style.caption.isBlank()) "改名" else "编辑名称")
                    }
                Switch(style.showTitle, { change(style.copy(showTitle = it)) })
            }
            if (illustrations) {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("显示装饰纹理", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(style.showArt, { change(style.copy(showArt = it)) })
                }
            }
        }
    }
    if (editing) {
        var draft by rememberSaveable { mutableStateOf(style.caption) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("小组件名称") },
            text = {
                OutlinedTextField(
                    draft,
                    { if (it.length <= 12) draft = it },
                    singleLine = true,
                    placeholder = { Text("留空沿用样式名称") },
                    supportingText = { Text("仅显示在这张卡片上 · ${draft.length}/12") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        change(style.copy(caption = draft.trim()))
                        editing = false
                    }
                ) {
                    Text("确定")
                }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } },
        )
    }
}
