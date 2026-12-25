package site.litzs.pulse.beecount

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import site.litzs.pulse.ui.*
import java.io.ByteArrayOutputStream

// Never retain the source URI, external permissions, original metadata, or a plaintext temp file.
private fun receipt(context: Context, uri: Uri): BeeReceipt {
    require(uri.scheme == "content")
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
    while (longest / scale > 1600) scale *= 2
    opts.inSampleSize = scale
    opts.inJustDecodeBounds = false
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
    val jpeg = ByteArrayOutputStream()
    try {
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, jpeg))
    } finally { bitmap.recycle() }
    require(jpeg.size() <= 1_200_000)
    return BeeReceipt("image/jpeg", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
}

@Composable
internal fun LocalReceiptPreview(receipt: BeeReceipt, cover: Boolean = false) {
    val image by produceState<Bitmap?>(null, receipt) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(receipt.data, Base64.NO_WRAP)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                require(opts.outWidth in 1..1600 && opts.outHeight in 1..1600 && opts.outMimeType == "image/jpeg")
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
    }
    val bitmap = image
    if (bitmap == null) Small("无法显示附件时，请重新选择原图。")
    else Image(bitmap.asImageBitmap(), if (cover) "账本封面" else "本笔小票",
        if (cover) Modifier.fillMaxWidth().height(112.dp) else Modifier.fillMaxWidth().heightIn(max = 600.dp),
        contentScale = if (cover) androidx.compose.ui.layout.ContentScale.Crop else androidx.compose.ui.layout.ContentScale.Fit)
}

@Composable
internal fun LocalReceiptPicker(
    current: BeeReceipt?, busy: (Boolean) -> Unit, cover: Boolean = false, set: (BeeReceipt?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            reading = true
            busy(true)
            error = false
            scope.launch {
                try {
                    set(withContext(Dispatchers.IO) { receipt(context, uri) })
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { error = true }
                  finally { reading = false; busy(false) }
            }
        }
    }
    if (current != null) LocalReceiptPreview(current, cover)
    if (error) Notice("无法添加附件。请选用 12 MB 以内的图片，压缩后应不超过 1.2 MB。", true)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val label = if (cover) "封面图" else "小票"
        BeeAction(if (reading) "读取中" else if (current == null) "添加$label" else "更换$label",
            Modifier.weight(1f), Panel, Print, !reading) {
            runCatching { picker.launch("image/*") }.onFailure { error = true }
        }
        if (current != null) BeeAction("移除附件", color = SoftOrange, ink = Copper, enabled = !reading) { set(null) }
    }
}
