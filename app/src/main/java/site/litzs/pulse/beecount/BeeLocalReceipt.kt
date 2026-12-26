package site.litzs.pulse.beecount

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import site.litzs.pulse.data.Part
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.ui.*
import java.io.ByteArrayOutputStream

internal const val BEE_RECEIPT_MAX_EDGE = 1_600
private const val IMAGE_LIMIT = 1_600_000L
private const val LIBRARY_IMAGE_LIMIT = 8_000_000L

/** The old images of the row being edited will be replaced as a group. A copy gets no credit. */
internal fun BeeLibrary.receiptCapacity(replacing: BeeReceipt? = null): Long {
    val used = books.sumOf { book ->
        (book.coverImage?.encodedSize ?: 0L) + book.entries.sumOf { it.receipt?.encodedSize ?: 0L }
    }
    return (LIBRARY_IMAGE_LIMIT - used + (replacing?.encodedSize ?: 0L)).coerceIn(0, LIBRARY_IMAGE_LIMIT)
}

internal val BeeReceipt?.imageCount: Int get() = if (this == null) 0 else 1 + extra.size

// Never retain the source URI, external permissions, original metadata, or a plaintext temp file.
private fun receipt(context: Context, uri: Uri, capacity: Long): BeeReceipt {
    val jpegLimit = (capacity.coerceAtMost(IMAGE_LIMIT) / 4 * 3).toInt()
    require(uri.scheme == "content" && Part.BEECOUNT.enabled(context))
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size <= 0) break
            require(result.size() + size <= 12 * 1024 * 1024)
            result.write(buffer, 0, size)
        }
        result.toByteArray()
    } ?: throw IllegalArgumentException()
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    val longest = maxOf(opts.outWidth, opts.outHeight)
    require(longest in 1..16_384 && minOf(opts.outWidth, opts.outHeight) > 0)
    var scale = 1
    while (longest > BEE_RECEIPT_MAX_EDGE * scale) scale *= 2
    opts.inSampleSize = scale
    opts.inJustDecodeBounds = false
    val orientation = runCatching {
        bytes.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    }.getOrDefault(1)
    val rotation = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            else -> Unit
        }
    }
    val raw = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
    val jpeg = ByteArrayOutputStream()
    try {
        val bitmap = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, rotation, true)
        try {
            require(bitmap.height in 1..BEE_RECEIPT_MAX_EDGE && bitmap.width in 1..BEE_RECEIPT_MAX_EDGE)
            for (quality in listOf(92, 83, 72, 60, 48)) {
                jpeg.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, jpeg))
                if (jpeg.size() <= jpegLimit) break
            }
        } finally { if (bitmap !== raw) bitmap.recycle() }
    } finally { raw.recycle(); bytes.fill(0) }
    require(jpeg.size() <= jpegLimit) { "压缩后图片仍然过大。请先裁剪图片，或减少所选图片数量。" }
    return BeeReceipt("image/jpeg", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
}

@Composable
internal fun LocalReceiptPreview(
    receipt: BeeReceipt, cover: Boolean = false, exportable: Boolean = false,
    position: Int = 0, onPosition: ((Int) -> Unit)? = null,
) {
    // A retained editor must keep its picker registration while a result is
    // parked behind the lock. Hide the image and release its secondary window.
    val allowed = LocalBeePrivacy.current?.allowed != false
    val images = remember(receipt) { receipt.images() }
    var localIndex by remember(receipt) { mutableIntStateOf(0) }
    val index = (if (onPosition == null) localIndex else position).coerceIn(images.indices)
    fun select(next: Int) {
        if (onPosition == null) localIndex = next else onPosition(next)
    }
    if (allowed && images.size > 1) ImageSteps(index, images.size, ::select)
    var enlarged by remember { mutableStateOf(false) }
    LaunchedEffect(allowed) { if (!allowed) enlarged = false }
    key(images[index], index) {
        ReceiptImage(images[index], index, images.size, cover, exportable, enlarged,
            { enlarged = it }, ::select)
    }
}

@Composable
private fun ImageSteps(index: Int, size: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        LocalChip("上一张") { select((index + size - 1) % size) }
        Strong("${index + 1} / $size", 15, Tide, Modifier.weight(1f))
        LocalChip("下一张") { select((index + 1) % size) }
    }
}

// Previously imported desktop JPEGs could be slightly larger than our local
// limit. Sample them for display without rewriting the stored original.
internal fun BeeReceipt.previewBitmap(): Bitmap {
    val bytes = Base64.decode(data, Base64.NO_WRAP)
    try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        require(opts.outWidth in 1..16_384 && opts.outHeight in 1..16_384 && opts.outMimeType == "image/jpeg")
        var scale = 1
        while (maxOf(opts.outWidth, opts.outHeight) > BEE_RECEIPT_MAX_EDGE * scale) scale *= 2
        opts.inJustDecodeBounds = false
        opts.inSampleSize = scale
        val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
        if (maxOf(image.width, image.height) > BEE_RECEIPT_MAX_EDGE) {
            image.recycle()
            throw IllegalArgumentException()
        }
        return image
    } finally { bytes.fill(0) }
}

@Composable
private fun ReceiptImage(
    receipt: BeeReceipt, index: Int, count: Int, cover: Boolean, exportable: Boolean,
    enlarged: Boolean, enlarge: (Boolean) -> Unit, select: (Int) -> Unit,
) {
    var complete by remember { mutableStateOf(false) }
    val image by produceState<Bitmap?>(null, receipt) {
        value = withContext(Dispatchers.Default) {
            runCatching { receipt.previewBitmap() }.getOrNull()
        }
        complete = true
    }
    val bitmap = image
    val allowed = LocalBeePrivacy.current?.allowed != false
    if (bitmap == null) {
        if (allowed) Small(if (complete) "附件无法显示，请重新选择原图。" else "正在读取图片…")
        if (complete && enlarged) LaunchedEffect(Unit) { enlarge(false) }
    }
    else {
        if (allowed) {
            val size = if (cover) Modifier.fillMaxWidth().height(112.dp)
                else Modifier.fillMaxWidth().heightIn(max = 360.dp)
            Image(bitmap.asImageBitmap(), if (cover) "账本封面" else "本笔小票",
                size.clickable(onClickLabel = "放大图片") { enlarge(true) },
                contentScale = if (cover) ContentScale.Crop else ContentScale.Fit)
            if (!cover) LocalPair("本机图片 · ${bitmap.width} × ${bitmap.height}", "放大查看") { enlarge(true) }
        }
        if (!cover && exportable) ReceiptSaveAs(receipt, index)
        if (allowed && enlarged) FullReceipt(bitmap, index, count, select) { enlarge(false) }
    }
}

@Composable
private fun FullReceipt(bitmap: Bitmap, index: Int, count: Int, select: (Int) -> Unit, dismiss: () -> Unit) {
    val privacy = LocalBeePrivacy.current
    if (privacy?.allowed == false) return
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.fillMaxSize().beeProtected(privacy).background(Color.Black).systemBarsPadding().padding(12.dp)) {
            var zoom by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Strong("${bitmap.width} × ${bitmap.height}", 14, Color.White, Modifier.weight(1f))
                LocalChip("复位") { zoom = 1f; offset = Offset.Zero }
                LocalChip("关闭", click = dismiss)
            }
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()
                .pointerInput(bitmap) {
                    detectTapGestures(onDoubleTap = { at ->
                        zoom = if (zoom > 1f) 1f else 2.5f
                        offset = (Offset(size.width / 2f, size.height / 2f) - at) * (zoom - 1f)
                    })
                }
                .pointerInput(bitmap) {
                    detectTransformGestures { center, pan, factor, _ ->
                        val old = zoom
                        zoom = (old * factor).coerceIn(1f, 8f)
                        val focus = center - Offset(size.width / 2f, size.height / 2f)
                        val moved = (offset - focus) * (zoom / old) + focus + pan
                        val x = size.width * (zoom - 1f) / 2f
                        val y = size.height * (zoom - 1f) / 2f
                        offset = Offset(moved.x.coerceIn(-x, x), moved.y.coerceIn(-y, y))
                    }
                }) {
                Image(bitmap.asImageBitmap(), "放大的本机图片",
                    Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offset.x
                        translationY = offset.y
                    }, contentScale = ContentScale.Fit)
            }
            if (count > 1) ImageSteps(index, count, select)
            Small("双击切换缩放，双指缩放，拖动查看细节。", Color.White)
        }
    }
}

@Composable
private fun ReceiptSaveAs(receipt: BeeReceipt, index: Int) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        if (uri != null && !working && Part.BEECOUNT.enabled(app)) {
            working = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        require(uri.scheme == "content" && Part.BEECOUNT.enabled(app))
                        val raw = Base64.decode(receipt.data, Base64.NO_WRAP)
                        try {
                            requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                                check(Part.BEECOUNT.enabled(app))
                                it.write(raw)
                            }
                        } finally { raw.fill(0) }
                    }
                    status = "已导出本机保存的小票。"
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { status = "导出失败，请检查目标文件或重新选择保存位置。" }
                  finally { working = false }
            }
        }
    }
    if (LocalBeePrivacy.current?.allowed == false) return
    Small("导出的是本机保存的 JPEG 副本，文件不加密。请留意目标位置的访问权限。", lines = 4)
    BeeAction("另存当前小票", Modifier.fillMaxWidth(), SoftSea, Tide, !working) {
        runCatching { picker.launch("receipt-${index + 1}.jpg") }.onFailure { status = "无法打开文件选择器。" }
    }
    if (status.isNotBlank()) Small(status, lines = 3)
}

@Composable
internal fun LocalReceiptPicker(
    current: BeeReceipt?, busy: (Boolean) -> Unit, cover: Boolean = false,
    capacity: Long = LIBRARY_IMAGE_LIMIT, set: (BeeReceipt?) -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var position by remember { mutableIntStateOf(0) }
    val images = remember(current) { current?.images().orEmpty() }
    val count = images.size
    val index = position.coerceIn(0, maxOf(0, count - 1))
    val slots = if (cover) 1 else 9 - count
    val room = if (cover) capacity else capacity - (current?.encodedSize ?: 0L)
    fun add(uris: List<Uri>) {
        if (uris.isEmpty() || reading) return
        error = ""
        if (uris.size > slots) {
            error = "还能选择 $slots 张，请重新选择。原附件保留。"
            return
        }
        if (room < uris.size * 4L) {
            error = "附件空间已满。请先移除部分附件。"
            return
        }
        reading = true
        busy(true)
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    var free = room
                    val selected = uris.mapIndexed { i, uri ->
                        ensureActive()
                        val image = receipt(app, uri, free / (uris.size - i))
                        free -= image.encodedSize
                        image
                    }
                    BeeReceipt.combine(if (cover) selected else images + selected)
                }
                check(Part.BEECOUNT.enabled(app))
                position = if (cover) 0 else count
                set(updated)
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) {
                  error = "未添加图片，原附件保留。请确认每张原图不超过 12 MB，并尝试裁剪或分批添加。"
              } finally { reading = false; busy(false) }
        }
    }
    val single = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) add(listOf(uri))
    }
    val multiple = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { add(it) }
    if (current != null) LocalReceiptPreview(current, cover, exportable = !cover,
        position = index, onPosition = { position = it })
    if (!cover) {
        Small("小票 $count / 9 · 单张压缩后最多 1.2 MB · 所有账本与封面共用约 6 MB，剩余约 ${room.coerceAtLeast(0) * 3 / 4000} KB。", lines = 4)
    }
    if (room < 0) Notice("附件容量不足，请移除部分图片后再保存。", true)
    else if (error.isNotBlank()) Notice(error, true)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val label = when {
            reading -> "读取中…"
            cover -> if (current == null) "添加封面图" else "更换封面图"
            slots == 0 -> "已满 9 张"
            current == null -> "添加小票 · 可多选"
            else -> "继续添加"
        }
        BeeAction(label, Modifier.weight(1f), Panel, Print, !reading && slots > 0 && room > 0) {
            runCatching {
                if (cover || slots == 1) single.launch("image/*") else multiple.launch("image/*")
            }.onFailure { error = "无法打开图片选择器。" }
        }
        if (count > 0) BeeAction(if (cover) "移除封面" else "移除第 ${index + 1} 张",
            color = SoftOrange, ink = Copper, enabled = !reading) {
            error = ""
            position = index.coerceAtMost(maxOf(0, count - 2))
            set(BeeReceipt.combine(images.filterIndexed { i, _ -> i != index }))
        }
    }
}
