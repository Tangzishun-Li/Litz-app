package site.litzs.pulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import site.litzs.pulse.data.*

// Each QR request or manual invitation has its own unsaved, initially empty choice.
internal class DeviceGrantChoice {
    var grants by mutableStateOf(emptySet<MacGrant>())
        private set
    var booksOnly by mutableStateOf(false)
        private set
    var music by mutableStateOf(false)
        private set

    fun retain(available: Set<MacGrant>, books: Boolean, allowMusic: Boolean) {
        val kept = grants.intersect(available)
        grants = if (MacGrant.MONITOR in kept) kept else kept.filterNotTo(mutableSetOf()) { it.requiresMonitor }
        if (!books) booksOnly = false
        if (!allowMusic || MacGrant.NETEASE !in grants) music = false
    }

    fun choose(grant: MacGrant, checked: Boolean) {
        if (booksOnly || grant.requiresMonitor && MacGrant.MONITOR !in grants) return
        grants = when {
            checked -> grants + grant
            grant == MacGrant.MONITOR -> grants.filterNotTo(mutableSetOf()) { it == grant || it.requiresMonitor }
            else -> grants - grant
        }
        if (MacGrant.NETEASE !in grants) music = false
    }

    fun books(value: Boolean) {
        if (grants.isEmpty()) booksOnly = value
    }

    fun allowMusic(value: Boolean) {
        music = value && !booksOnly && MacGrant.NETEASE in grants
    }

    fun replaceReadScope(scope: Set<MacGrant>) {
        grants = scope.toSet()
        booksOnly = false
        music = false
    }

    fun valid(available: Set<MacGrant>, books: Boolean, allowMusic: Boolean = false): Boolean =
        if (booksOnly) books && grants.isEmpty() && !music
        else grants.isNotEmpty() && grants.hasGrantDependencies() && available.containsAll(grants) &&
            (!music || allowMusic && MacGrant.NETEASE in grants)
}

@Composable
private fun GrantToggle(
    label: String, checked: Boolean, enabled: Boolean, nested: Boolean = false, change: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change)
        .heightIn(min = 50.dp).padding(start = if (nested) 34.dp else 15.dp, end = 14.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 16.sp, lineHeight = 23.sp,
            color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeviceGrants(
    choice: DeviceGrantChoice, available: Set<MacGrant>, books: Boolean, enabled: Boolean,
    suggestions: Set<MacGrant> = emptySet(), allowMusic: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val hasChoice = choice.grants.isNotEmpty() || choice.booksOnly
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("选择权限", Modifier.padding(vertical = 12.dp), color = colors.onSurface, fontSize = 17.sp,
            lineHeight = 24.sp, fontWeight = FontWeight.Bold)
        if (hasChoice) {
            TextButton({ choice.replaceReadScope(emptySet()) }, enabled = enabled) { Text("清空选择") }
        } else if (suggestions.isNotEmpty() && suggestions.hasGrantDependencies() && available.containsAll(suggestions)) {
            TextButton({ choice.replaceReadScope(suggestions) }, enabled = enabled) { Text("采用建议范围") }
        }
    }
    Surface(shape = RoundedCornerShape(18.dp), color = colors.surfaceContainer) {
        Column {
            for (grant in MacGrant.entries) {
                if (grant !in available || grant.requiresMonitor) continue
                GrantToggle(grant.title, grant in choice.grants, enabled && !choice.booksOnly) {
                    choice.choose(grant, it)
                }
                if (grant == MacGrant.MONITOR && grant in choice.grants) {
                    Column(Modifier.background(colors.primary.copy(alpha = .045f))) {
                        for (detail in MacGrant.entries.filter { it.requiresMonitor && it in available }) {
                            GrantToggle(detail.title.substringBefore("（"), detail in choice.grants, enabled, nested = true) {
                                choice.choose(detail, it)
                            }
                        }
                    }
                }
                if (grant == MacGrant.NETEASE && allowMusic) {
                    GrantToggle("网易云播放、搜歌和飞牛入库", choice.music,
                        enabled && !choice.booksOnly && grant in choice.grants, nested = true, change = choice::allowMusic)
                    if (choice.music) Text("此设备可提交飞牛入库任务，手机换绑后失效。", Modifier.padding(
                        start = 34.dp, end = 16.dp, bottom = 12.dp), color = colors.error, fontSize = 15.sp)
                }
            }
            if (books) {
                if (available.isNotEmpty()) HorizontalDivider(color = colors.outlineVariant)
                GrantToggle("只申请书籍", choice.booksOnly, enabled && choice.grants.isEmpty(), change = choice::books)
                if (choice.booksOnly) Text("无读取权限，原书须在书房逐本批准。", Modifier.padding(
                    start = 15.dp, end = 16.dp, bottom = 12.dp), color = colors.onSurfaceVariant, fontSize = 15.sp)
            }
        }
    }
}
