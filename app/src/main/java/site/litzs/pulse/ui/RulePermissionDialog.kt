package site.litzs.pulse.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import site.litzs.pulse.reader.ReadingSource
import site.litzs.pulse.reader.RuleAccess

@Composable
internal fun RulePermissionDialog(site: ReadingSource, requested: String, close: () -> Unit, saved: (Boolean) -> Unit) {
    val c=LocalContext.current
    var script by remember(site) { mutableStateOf(RuleAccess.granted(c,site)) }
    var origins by remember(site) { mutableStateOf(RuleAccess.extras(c,site)) }
    var extra by remember(site,requested) { mutableStateOf(requested) }
    val address = RuleAccess.address(extra)
    val valid = extra.isBlank() || (address!=null && (address in origins || origins.size < 24))
    AlertDialog(
        onDismissRequest = close, title = { Text(if (requested.isEmpty()) "书源访问权限" else "允许访问其他地址？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Strong(site.name,18)
                Small(site.host+"  ·  规则 "+site.ruleVersion.take(8),Tide)
                if (site.scriptedSteps.isNotEmpty()) Small("含脚本的步骤  "+site.scriptedSteps.joinToString("、") { it.label })
                if (site.needsScript) {
                    BookSwitch("允许隔离脚本", script, "对这份规则生效，脚本或地址改变后需重新授权") { script=it }
                    Small("脚本能处理搜索词、页面地址和内容。它无法直接联网，也不能访问手机文件、登录凭据、剪贴板和 Android 接口。",lines=6)
                    Small("解析结果可用于请求本书源或已批准的地址。网页交互、外部脚本库和 Java 接口暂不支持。", lines=5)
                }
                HorizontalDivider(color=Line)
                Strong("额外允许的地址")
                origins.forEach { origin ->
                    Row(Modifier.fillMaxWidth()) {
                        Small(origin,modifier=Modifier.weight(1f).padding(vertical=12.dp),lines=3)
                        TextButton({origins=origins-origin}) { Text("撤销") }
                    }
                }
                OutlinedTextField(extra,{extra=it.take(320)},Modifier.fillMaxWidth(),singleLine=true,
                    label={Text("协议、域名和端口")},placeholder={Text("https://books.example")},
                    readOnly=requested.isNotEmpty(),isError=!valid,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri))
                if (!valid) Small("请仅填入 http 或 https 地址，不含路径、参数和账号，最多 24 个。",Copper,lines=4)
                if (extra.startsWith("http://",true) || site.url.startsWith("http://",true) ||
                    origins.any { it.startsWith("http://") }) {
                    Small("HTTP 未加密，搜索词和正文可能被读取或篡改。只允许你信任的地址。",Copper,lines=4)
                }
                Small("额外地址仅支持公网。登录凭据不会随书源跳转到其他站点。",lines=4)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val list=if(address!=null) origins + address else origins
                RuleAccess.save(c,site,script,list)
                saved(requested.isNotEmpty() && requested in list)
            },enabled=valid) { Text(if(requested.isBlank()) "保存权限" else "允许并重试") }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
    )
}
