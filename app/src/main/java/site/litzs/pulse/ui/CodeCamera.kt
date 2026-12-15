package site.litzs.pulse.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/** Decode only the Y plane. Camera rows often have padding and the final row
 * need not include that padding. The camera buffer is never retained. */
internal class ScanLuma {
    private var square = ByteArray(0)
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8", DecodeHintType.TRY_HARDER to true)

    fun read(plane: ByteBuffer, row: Int, step: Int, x: Int, y: Int, side: Int): String? {
        if (side !in 64..2048 || step !in 1..4 || row < side*step || x<0 || y<0) return null
        val input = plane.duplicate()
        val base = input.position().toLong()+y.toLong()*row+x.toLong()*step
        if (base+(side-1L)*row+(side-1L)*step>=input.limit()) return null
        if (square.size != side*side) square = ByteArray(side*side)
        for (i in 0 until side) {
            val start = base.toInt()+i*row
            if (step==1) {
                input.position(start)
                input.get(square, i*side, side)
            } else {
                for (j in 0 until side) square[i*side+j] = input.get(start+j*step)
            }
        }
        val source = PlanarYUVLuminanceSource(square,side,side,0,0,side,side,false)
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: com.google.zxing.ReaderException) { null }
        finally { reader.reset() }
    }

    fun release() { square.fill(0) }
}

@Composable
private fun CameraFeed(
    onCode: (String) -> Boolean,
    problem: () -> Unit,
) {
    val c = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val result by rememberUpdatedState(onCode)
    val error by rememberUpdatedState(problem)
    val preview = remember(c) {
        PreviewView(c).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var streaming by remember { mutableStateOf(false) }
    AndroidView(factory={ preview }, modifier=Modifier.fillMaxSize().testTag("camera-surface"))
    DisposableEffect(preview,owner) {
        val worker = Executors.newSingleThreadExecutor()
        val active = AtomicBoolean(true)
        val delivered = AtomicBoolean(false)
        val main = ContextCompat.getMainExecutor(c)
        val gray = ScanLuma()
        var last = -1000L
        val camera = runCatching { LifecycleCameraController(c) }.getOrNull()
        val observer = androidx.lifecycle.Observer<PreviewView.StreamState> {
            streaming = it == PreviewView.StreamState.STREAMING
        }
        try {
            checkNotNull(camera)
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            camera.setImageAnalysisBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            camera.setImageAnalysisResolutionSelector(ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(1280,960),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
            camera.setImageAnalysisAnalyzer(worker, ImageAnalysis.Analyzer { frame: ImageProxy ->
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (active.get() && !delivered.get() && now-last>=135) {
                        last = now
                        val plane = frame.planes[0]
                        val crop = frame.cropRect
                        val side = min(1536,min(crop.width(),crop.height()))
                        val text = gray.read(plane.buffer,plane.rowStride,plane.pixelStride,
                            crop.left+(crop.width()-side)/2,crop.top+(crop.height()-side)/2,side)
                        if (text!=null && delivered.compareAndSet(false,true)) {
                            main.execute {
                                if (active.get() && !result(text)) delivered.set(false)
                            }
                        }
                    }
                } catch (_: Exception) {
                    // A frame may be withdrawn as the activity leaves the foreground.
                } finally { frame.close() }
            })
            preview.previewStreamState.observe(owner,observer)
            val init = camera.initializationFuture
            init.addListener({
                if (active.get()) {
                    try {
                        init.get()
                        camera.cameraSelector=when {
                            camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                            camera.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                            else -> throw IllegalStateException("No camera")
                        }
                        preview.controller=camera
                        camera.bindToLifecycle(owner)
                    } catch (_:Exception) { error() }
                }
            }, main)
        } catch (_: Exception) { error() }
        onDispose {
            active.set(false)
            preview.previewStreamState.removeObserver(observer)
            camera?.clearImageAnalysisAnalyzer()
            preview.controller = null
            camera?.unbind()
            worker.execute { gray.release() }
            worker.shutdown()
        }
    }
    LaunchedEffect(preview,streaming) {
        if (!streaming) {
            kotlinx.coroutines.delay(15000)
            if(!streaming)error()
        }
    }
    if (!streaming) {
        Box(Modifier.fillMaxSize().testTag("camera-waiting"),contentAlignment=Alignment.Center) {
            CircularProgressIndicator(color=Foam)
        }
        LaunchedEffect(preview) {
            kotlinx.coroutines.delay(10000L)
            if (!streaming) error()
        }
    }
}

@Composable
internal fun CodeCamera(
    title: String,
    help: String,
    invalid: String,
    close: () -> Unit,
    onCode: (String) -> Boolean,
) {
    val c = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val stage by lifecycle.currentStateFlow.collectAsState()
    fun allowed() = ContextCompat.checkSelfPermission(c,Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }
    var denied by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var rejected by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted=ok
        denied=!ok
    }
    LaunchedEffect(Unit) {
        if (!granted) runCatching { ask.launch(Manifest.permission.CAMERA) }.onFailure { denied=true }
    }
    LaunchedEffect(stage) {
        if (stage==Lifecycle.State.RESUMED) {
            granted=allowed()
            if (granted) denied=false
        }
    }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false,
        securePolicy=SecureFlagPolicy.SecureOn)) {
        BoxWithConstraints(Modifier.fillMaxSize().background(Navy).safeDrawingPadding(),
            contentAlignment=Alignment.Center) {
            val side = minOf(maxWidth-48.dp, (maxHeight-226.dp).coerceAtLeast(156.dp), 430.dp)
            Column(Modifier.widthIn(max=494.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(18.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Strong(title,22,Color.White,lines=2)
                        Small("仅在手机识别，不保存画面",Cloud)
                    }
                    IconButton(onClick=close) { Glyph(Mark.CLOSE,Color.White,24.dp,"关闭扫码") }
                }
                Box(Modifier.size(side).clip(RoundedCornerShape(28.dp)).background(Color.Black.copy(alpha=.32f)),
                    contentAlignment=Alignment.Center) {
                    if(granted && !failed && stage==Lifecycle.State.RESUMED) {
                        CameraFeed({ code ->
                            val accepted = onCode(code)
                            rejected = !accepted
                            accepted
                        },{failed=true})
                    } else Glyph(Mark.SCAN,Foam,64.dp)
                    Canvas(Modifier.fillMaxSize().padding(18.dp)) {
                        val span=size.minDimension*.105f
                        for (x in listOf(0f,size.width)) for (y in listOf(0f,size.height)) {
                            val corner=Offset(x,y)
                            val ink=if(rejected) Apricot else Foam
                            drawLine(ink,corner,Offset(x+if(x==0f)span else -span,y),3.dp.toPx(),StrokeCap.Round)
                            drawLine(ink,corner,Offset(x,y+if(y==0f)span else -span),3.dp.toPx(),StrokeCap.Round)
                        }
                    }
                }
                val text=when {
                    failed -> "相机暂时不可用。请检查相机是否被其他应用占用，或返回手动填写。"
                    denied -> "相机权限未开启。可在应用设置中允许使用相机，或返回手动填写。"
                    rejected -> invalid
                    else -> help
                }
                Strong(text,15,if(rejected || failed || denied) Apricot else Color.White,lines=5)
                Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    if (failed) FilledTonalButton({failed=false;rejected=false}) { Text("重试") }
                    if (denied) FilledTonalButton({
                        runCatching { c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package",c.packageName,null))) }
                    }) { Text("应用设置") }
                    TextButton(onClick=close) { Text("返回",color=Foam) }
                }
            }
        }
    }
}
