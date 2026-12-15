package site.litzs.pulse.ui

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.*
import kotlinx.coroutines.*
import site.litzs.pulse.data.*
import site.litzs.pulse.reader.*

@Composable
internal fun CatalogLogin(site: ReadingSource, close: () -> Unit) {
    if(site.mode=="legado") { SourceLogin(site,close);return }
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val stored = remember(site) { CatalogAccess.saved(c, site) }
    val allowed = CatalogAccess.allowed(site, site.url)
    var username by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf("") }
    fun finish() {
        secret = ""
        username = ""
        close()
    }
    fun change(delete: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (delete) CatalogAccess.clear(c, site)
                    else CatalogAccess.save(c, site, username.trim(), secret)
                }
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                warning = "未能保存，请检查账号格式和本机密钥存储。"
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) finish() },
        properties =
            androidx.compose.ui.window.DialogProperties(
                securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn
            ),
        title = { Text("私人书库账号") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Strong(site.name, 17)
                Small(site.host, Tide)
                if (allowed) {
                    Small(
                        "适用于使用 HTTP Basic 的 OPDS 服务。登录信息在本机加密保存，仅用于该 HTTPS 书库同域名、同端口的请求，不随书源导出。",
                        lines = 7,
                    )
                    if (stored) Small("已保存。填写新账号后会替换原记录。", Tide, lines = 2)
                    OutlinedTextField(
                        username,
                        { username = it.take(255) },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("用户名") },
                    )
                    OutlinedTextField(
                        secret,
                        { secret = it.take(2048) },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("书库密码") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                } else Notice("此书库没有使用 HTTPS。请先编辑地址以使用账号。")
                if (stored)
                    TextButton(onClick = { change(true) }, enabled = !busy) {
                        Text("清除本机账号", color = Copper)
                    }
                if (warning.isNotBlank()) Small(warning, Copper, lines = 3)
            }
        },
        confirmButton = {
            if (allowed)
                Button(
                    onClick = { change(false) },
                    enabled =
                        !busy && username.isNotBlank() && ':' !in username && secret.isNotEmpty(),
                ) {
                    Text("保存")
                }
        },
        dismissButton = { TextButton(onClick = { finish() }, enabled = !busy) { Text("关闭") } },
    )
}
