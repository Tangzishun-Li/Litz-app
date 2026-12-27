package site.litzs.pulse.interests

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import site.litzs.pulse.data.LocalParts
import site.litzs.pulse.data.Part
import site.litzs.pulse.data.RssRequests
import site.litzs.pulse.data.SettingsRepository
import site.litzs.pulse.rss.*
import site.litzs.pulse.ui.*
import site.litzs.pulse.widget.SourceSchedule

@Composable
internal fun BriefFigure(
    session: ReaderSession?,
    pictures: ReaderImageCache,
    account: String,
    accountCurrent: () -> Boolean,
    url: String,
    caption: String,
    index: Int,
    style: ReadingStyle,
) {
    val c = LocalContext.current
    val parts = LocalParts.current
    if (!style.showImage || Part.INTERESTS !in parts || Part.READ_YOU !in parts) return
    val revision by Part.revision.collectAsStateWithLifecycle()
    if (!remember(c, revision) { Part.INTERESTS.enabled(c) && Part.READ_YOU.enabled(c) }) return
    if (url.isNotBlank()) {
        val ticket by RssRequests.reading.generation.collectAsStateWithLifecycle()
        val owner by ReaderSchedule.accountsChanged.collectAsStateWithLifecycle()
        val active = readerVisible()
        val current by rememberUpdatedState(accountCurrent)
        val visible by rememberUpdatedState(active)
        if (!current() || session != null && session.account != account) {
            BriefPlaceholder(null, style.autoImages, index)
            return
        }
        key(c, session, pictures, account, url, ticket, owner, style.autoImages) {
            val media = remember {
                BriefMedia(c, account, session, pictures, url, ticket, owner) { visible && current() }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val width = constraints.maxWidth
                if (width <= 0 || !constraints.hasBoundedWidth) return@BoxWithConstraints
                val density = LocalDensity.current
                val limit = with(density) { 540.dp.roundToPx() }
                val size = remember(width, limit) { ReaderImageSize.Brief.preview(width, limit) }
                val photo = briefPicture(media, size, active, style.autoImages)
                val bitmap = photo.bitmap
                if (bitmap == null) {
                    BriefPlaceholder(photo, style.autoImages, index)
                } else {
                    var opened by remember { mutableStateOf(false) }
                    val description = caption.ifBlank { "简报插图" }
                    val height = (width.toDouble() * bitmap.height / bitmap.width).roundToInt().coerceAtMost(limit)
                    Column(Modifier.fillMaxWidth().testTag("brief-image-$index")
                        .clickable(role = Role.Button, onClickLabel = "查看大图") { opened = true }) {
                        Image(bitmap, description, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .height(with(density) { height.toDp() }), contentScale = ContentScale.Fit)
                        Small("轻点查看大图", Tide, Modifier.align(Alignment.End).padding(top = 4.dp))
                    }
                    if (opened) {
                        val detail = briefPicture(media, ReaderImageSize.Brief.Detail, active, automatic = false)
                        BriefImageViewer(bitmap, detail, description, index) { opened = false }
                    }
                }
            }
        }
    }
    if (caption.isNotBlank()) {
        Small("图注  ·  $caption", Quiet, lines = Int.MAX_VALUE,
            modifier = Modifier.padding(top = 5.dp).testTag("brief-caption-$index"))
    }
}

@Composable
private fun BriefPlaceholder(photo: ReaderPicture?, automatic: Boolean, index: Int) {
    val busy = photo?.busy == true
    val error = photo == null || photo.error
    PanelBox(color = SoftSea, pad = 12, modifier = Modifier.testTag("brief-placeholder-$index")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = Tide, strokeWidth = 2.dp)
            else Glyph(Mark.GRID, Tide, 24.dp, "插图占位")
            Column(Modifier.weight(1f)) {
                Strong(when {
                    busy -> "正在载入插图"
                    error -> "图片暂时不可用"
                    else -> "插图未载入"
                }, 14, Tide, lines = 2)
                Small(when {
                    photo == null -> "阅读账号已变化，请重新打开简报"
                    busy -> "正在从本机缓存或已连接来源读取"
                    error -> "可稍后重试，图注仍保留"
                    !automatic -> "自动载入已关闭，可按需载入"
                    else -> "还没有可显示的缓存图片"
                }, lines = 3)
            }
            if (!busy && photo != null) {
                TextButton(photo::load, Modifier.heightIn(min = 48.dp).testTag("brief-load-$index")) {
                    Text(if (error) "重试" else "载入图片")
                }
            }
        }
    }
}

/** Only the composed card may request a preview. A detail request always follows an explicit tap. */
@Composable
private fun briefPicture(
    media: BriefMedia, size: ReaderImageSize.Brief, active: Boolean, automatic: Boolean,
): ReaderPicture {
    val detail = size === ReaderImageSize.Brief.Detail
    val photo = remember(media, size) { ReaderPicture(null, automatic || detail) }
    val request = photo.request
    LaunchedEffect(photo, active, request) {
        if (!active || photo.bitmap != null || !detail && !automatic && request == 0) return@LaunchedEffect
        InterestSessions.register(currentCoroutineContext().job)
        photo.busy = true
        photo.error = false
        try {
            val auto = automatic && request == 0
            if (auto) delay(90) // Skip cards crossed during a fling, as in the reader.
            photo.bitmap = withContext(Dispatchers.IO) { media.load(size, auto) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            photo.error = true
        } finally {
            photo.busy = false
        }
    }
    return photo
}

private class BriefMedia(
    private val c: Context, private val account: String, private val session: ReaderSession?,
    private val pictures: ReaderImageCache, private val url: String, private val ticket: Long,
    private val ownerRevision: Long, private val current: () -> Boolean,
) {
    suspend fun load(size: ReaderImageSize.Brief, automatic: Boolean): ImageBitmap {
        val job = currentCoroutineContext().job
        fun checkImage() {
            job.ensureActive()
            if (!current() || ownerRevision != ReaderSchedule.accountsChanged.value ||
                !RssRequests.reading.active(c, ticket) || !Part.INTERESTS.enabled(c))
                throw CancellationException("阅读账号或插图设置已变化")
        }
        checkImage()
        if (session != null) return session.briefImage(url, size, automatic, ::checkImage).asImageBitmap()
        val gateway = BriefSource.isGatewayAccount(c, account)
        val gatewayId = GatewayImages.id(url)
        val target = if (gatewayId != null) {
            check(gateway) { "网关图片不可用" }
            url
        } else {
            GatewayImages.image(url, gateway) ?: error("图片地址无效")
        }
        val bitmap = pictures.get(target, size, automatic, fetch = {
            checkImage()
            if (gatewayId != null) {
                val owner = SourceSchedule.account(c) ?: error("网关账号尚未绑定")
                val pairing = SettingsRepository(c).current().pairing ?: error("请先验证手机")
                RssRequests.gatewayImage(c, pairing, ticket, owner, gatewayId, null, ::checkImage)
            } else {
                RssRequests.articleResource(c, ticket, target, image = true, transport = null, source = null)
            }
        }) { commit ->
            synchronized(RssRequests) {
                checkImage()
                commit()
            }
        }
        checkImage()
        return bitmap.asImageBitmap()
    }
}
