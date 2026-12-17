package site.litzs.pulse.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.*
import site.litzs.pulse.rss.*

@Composable
internal fun ReaderHubBar(current: Int, compact: Boolean = false, select: (Int) -> Unit) {
    val tabs = listOf("首页" to Mark.READ, "订阅" to Mark.FOLDER, "发现" to Mark.SEARCH, "设置" to Mark.SETTINGS)
    if (compact) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp)
            .clip(CircleShape).background(Panel).padding(3.dp)) {
            tabs.forEachIndexed { i, (title, _) ->
                val on = current == i
                Box(Modifier.weight(1f).testTag("rss-tab-" + i).clip(CircleShape)
                    .background(if (on) Navy else Panel).semantics { selected = on }
                    .clickable { select(i) }.heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                    Strong(title, 15, if (on) Foam else Quiet)
                }
            }
        }
        return
    }
    HorizontalDivider(color = Line)
    Row(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 12.dp, vertical = 5.dp)) {
        tabs.forEachIndexed { i, (title, icon) ->
            val on = current == i
            Column(Modifier.weight(1f).testTag("rss-tab-" + i).clip(Corners).semantics { selected = on }
                .clickable { select(i) }.padding(vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Box(Modifier.size(58.dp, 30.dp).background(if (on) SoftSea else Panel, CircleShape),
                    contentAlignment = Alignment.Center) { Glyph(icon, if (on) Tide else Quiet, 20.dp) }
                Small(title, if (on) Tide else Quiet, lines = 1)
            }
        }
    }
}

@Composable
internal fun ReaderAvatar(profile: ReaderProfile, fallback: String, size: Dp = 46.dp, edit: () -> Unit) {
    val photo = remember(profile.portrait) {
        if (profile.portrait.isBlank()) null else {
            val bytes = Base64.getDecoder().decode(profile.portrait)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
    }
    Box(Modifier.size(size).clip(CircleShape).background(Navy)
        .clickable(onClickLabel = "个人资料", onClick = edit), contentAlignment = Alignment.Center) {
        if (photo != null) Image(photo, "头像", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Strong(profile.nickname.ifBlank { fallback }.take(1).ifEmpty { "阅" }, 18, Panel)
    }
}

@Composable
internal fun ReaderProfileEditor(shelf: ReaderShelf, fallback: String, actions: ReaderActions, close: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(shelf.profile) }
    var error by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            try {
                val encoded = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                    require(options.outHeight in 1..32000 && options.outWidth in 1..32000)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = maxOf(1, maxOf(options.outHeight, options.outWidth) / 320)
                    val bitmap = requireNotNull(c.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, options)
                    })
                    val side = minOf(bitmap.width, bitmap.height)
                    val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2,
                        side, side)
                    val resized = Bitmap.createScaledBitmap(square, 180, 180, true)
                    val output = ByteArrayOutputStream()
                    check(resized.compress(Bitmap.CompressFormat.JPEG, 86, output))
                    listOf(bitmap, square, resized).distinct().forEach { it.recycle() }
                    Base64.getEncoder().encodeToString(output.toByteArray())
                }
                draft = draft.copy(portrait = encoded)
                error = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
        }
    }
    LibrarySheet("个人资料", close, "仅当前阅读账号，不改登录名") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ReaderAvatar(draft, fallback, 82.dp) { picker.launch("image/*") }
            TextButton({ picker.launch("image/*") }) { Text("选择头像") }
            if (draft.portrait.isNotEmpty()) TextButton({ draft = draft.copy(portrait = "") }) { Text("恢复首字头像") }
            if (error) Notice("无法读取这张图片，请换一张本机图片。", true)
            OutlinedTextField(draft.nickname, { draft = draft.copy(nickname = it.take(32)) },
                Modifier.fillMaxWidth(), label = { Text("昵称") }, singleLine = true)
            OutlinedTextField(draft.bio, { draft = draft.copy(bio = it.take(160)) },
                Modifier.fillMaxWidth(), label = { Text("个人简介") }, minLines = 2, maxLines = 5)
            Small("资料和头像保存在本机，不随订阅、设置或匿名诊断导出。")
            Button({
                val profile = draft
                actions.work { this.profile(profile) }
                close()
            }, Modifier.fillMaxWidth()) { Text("保存资料") }
        }
    }
}

@Composable
internal fun ReaderSettingsPage(
    shelf: ReaderShelf, name: String, actions: ReaderActions, profile: () -> Unit, accounts: () -> Unit,
    style: () -> Unit, votes: () -> Unit, sources: () -> Unit, transfer: () -> Unit,
    sync: () -> Unit, cards: () -> Unit, outbox: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = screenPadding, verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item {
            PanelBox(color = Navy, click = profile) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ReaderAvatar(shelf.profile, name, 54.dp, profile)
                    Column(Modifier.weight(1f)) {
                        Strong(shelf.profile.nickname.ifBlank { name }, 21, Panel)
                        Small(shelf.profile.bio.ifBlank { "编辑昵称、头像和个人简介" }, Cloud)
                    }
                    Glyph(Mark.EDIT, Foam, 20.dp)
                }
                Spacer(Modifier.height(15.dp))
                Small(shelf.directory.feeds.size.toString() + " 个来源   ·   " + shelf.rows.count { it.entry.unread } +
                    " 篇未读   ·   " + shelf.rows.count { it.entry.starred } + " 篇星标", Foam)
            }
        }
        item { Shortcut(Mark.DEVICE, "阅读账号", "管理本地、FreshRSS、Google Reader 与 Fever 账号", click = accounts) }
        item { Shortcut(Mark.CLOCK, "同步与提醒", "按订阅设置间隔、网络条件与通知", Tide, SoftSea, click = sync) }
        if (actions.session.writable && !actions.session.localOnly) item {
            Shortcut(Mark.REFRESH, "待同步标记", "查看及选择性重试已读与星标", Copper, SoftOrange, click = outbox)
        }
        item { Shortcut(Mark.READ, "阅读偏好", "字号、纸色、列表、朗读和手势", Tide, SoftSea, click = style) }
        item { Shortcut(Mark.HEART, "阅读喜好与简报", "只保留你主动记录的内容", Plum, SoftPlum, click = votes) }
        item { Shortcut(Mark.FOLDER, "分区与提醒", "为每个来源选择分区和提醒方式", click = sources) }
        item { Shortcut(Mark.WIDGET, "文章桌面卡", "与设置里的「桌面小组件」共用配置", Tide, SoftSea, click = cards) }
        item { Shortcut(Mark.SEND, "数据与隐私", "设置 JSON、订阅 OPML 和匿名诊断", click = transfer) }
        item { Small("Read You · Litz 0.16.2-litz.5 适配版。更新和开源许可在 Litz 的应用设置中查看。", lines = 3) }
    }
}
