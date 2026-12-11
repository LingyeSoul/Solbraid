package com.galiais.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 零外部原生库依赖的二维码编解码工具（基于纯 Java ZXing Core）：
 * 支持反色二维码（兼容电脑暗色终端输出的黑底白码）与相册截图识别。
 */
object QrCodeUtils {
    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.ALSO_INVERTED to true,
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    fun encodeToImageBitmap(content: String, sizePx: Int = 512): ImageBitmap? {
        val text = content.trim()
        if (text.isEmpty()) return null
        return runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 1,
            )
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
                }
            }
            Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888).asImageBitmap()
        }.getOrNull()
    }

    fun decodeYuvLuminance(yData: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || yData.size < width * height) return null
        val reader = MultiFormatReader().apply { setHints(decodeHints) }
        val source = PlanarYUVLuminanceSource(yData, width, height, 0, 0, width, height, false)
        return runCatching {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        }.getOrNull() ?: runCatching {
            reader.reset()
            reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
        }.getOrNull()
    }

    fun decodeFromUri(context: Context, uri: Uri): String? {
        val rawBitmap = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(stream, null, opts)
                val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
                var sample = 1
                while (maxDim / sample > 1400) sample *= 2
                context.contentResolver.openInputStream(uri)?.use { stream2 ->
                    BitmapFactory.decodeStream(stream2, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }
        }.getOrNull() ?: return null
        return try {
            decodeBitmap(rawBitmap)
        } finally {
            rawBitmap.recycle()
        }
    }

    fun decodeBitmap(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val reader = MultiFormatReader().apply { setHints(decodeHints) }
        return runCatching {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        }.getOrNull() ?: runCatching {
            reader.reset()
            reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
        }.getOrNull()
    }
}

/** Camera2 实时二维码扫描控制器（预览 + YUV 抽帧解析 + 手电筒控制）。 */
private class Camera2QrController(
    private val context: Context,
    private val onDecoded: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private val delivered = AtomicBoolean(false)
    private val lastScanMs = AtomicLong(0L)
    private var torchEnabled = false
    private var active = false
    private var released = false
    private var sessionGen = 0L

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        val bgHandler: Handler
        val surf: Surface
        val reader: ImageReader
        val camId: String
        val gen: Long
        synchronized(lock) {
            if (released) return
            stopLocked()
            val selectedId = selectBackCameraId()
            if (selectedId == null) {
                onError("未检测到可用后置摄像头，可使用下方「从相册选图」或「粘贴链接」")
                return
            }
            camId = selectedId
            active = true
            delivered.set(false)
            gen = ++sessionGen

            val bgThread = HandlerThread("solbraid-qr-cam").apply { start() }
            thread = bgThread
            bgHandler = Handler(bgThread.looper)
            handler = bgHandler

            val size = selectScanSize(camId)
            surfaceTexture.setDefaultBufferSize(size.first, size.second)
            surf = Surface(surfaceTexture)
            previewSurface = surf

            reader = ImageReader.newInstance(size.first, size.second, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val stale = synchronized(lock) { released || !active || gen != sessionGen }
                    if (delivered.get() || stale) return@setOnImageAvailableListener
                    val now = System.currentTimeMillis()
                    if (now - lastScanMs.get() < 180L) return@setOnImageAvailableListener
                    lastScanMs.set(now)
                    val plane = img.planes[0]
                    val w = img.width
                    val h = img.height
                    val rowStride = plane.rowStride
                    val buf = plane.buffer
                    val yBytes = ByteArray(w * h)
                    if (rowStride == w) {
                        buf.get(yBytes, 0, w * h)
                    } else {
                        val row = ByteArray(rowStride)
                        for (rIdx in 0 until h) {
                            val remaining = buf.remaining()
                            val toRead = minOf(rowStride, remaining)
                            if (toRead <= 0) break
                            buf.get(row, 0, toRead)
                            System.arraycopy(row, 0, yBytes, rIdx * w, minOf(w, toRead))
                        }
                    }
                    val text = QrCodeUtils.decodeYuvLuminance(yBytes, w, h)
                    if (!text.isNullOrBlank() && delivered.compareAndSet(false, true)) {
                        onDecoded(text)
                    }
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }, bgHandler)
            imageReader = reader
        }

        try {
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    val keep = synchronized(lock) {
                        if (released || !active || gen != sessionGen) {
                            false
                        } else {
                            cameraDevice = camera
                            true
                        }
                    }
                    if (!keep) {
                        runCatching { camera.close() }
                        return
                    }
                    startPreviewSession(camera, surf, reader.surface, bgHandler, gen)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    synchronized(lock) {
                        if (cameraDevice === camera) cameraDevice = null
                    }
                    runCatching { camera.close() }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    synchronized(lock) {
                        if (cameraDevice === camera) cameraDevice = null
                    }
                    runCatching { camera.close() }
                    onError("摄像头打开失败（错误码 $error），可改用相册选图或粘贴链接")
                }
            }, bgHandler)
        } catch (e: Exception) {
            stop()
            onError("无法访问摄像头：${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun startPreviewSession(
        camera: CameraDevice,
        preview: Surface,
        analysis: Surface,
        bgHandler: Handler,
        gen: Long,
    ) {
        try {
            camera.createCaptureSession(listOf(preview, analysis), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val keep = synchronized(lock) {
                        if (released || !active || gen != sessionGen) {
                            false
                        } else {
                            captureSession = session
                            true
                        }
                    }
                    if (!keep) {
                        runCatching { session.close() }
                        return
                    }
                    applyRepeatingRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onError("摄像头会话配置失败，可改用相册选图或粘贴链接")
                }
            }, bgHandler)
        } catch (e: Exception) {
            onError("摄像头预览初始化失败：${e.message}")
        }
    }

    fun setTorch(enabled: Boolean) {
        synchronized(lock) { torchEnabled = enabled }
        applyRepeatingRequest()
    }

    private fun applyRepeatingRequest() {
        synchronized(lock) {
            if (released || !active) return
            val cam = cameraDevice ?: return
            val session = captureSession ?: return
            val preview = previewSurface ?: return
            val analysis = imageReader?.surface ?: return
            val bgHandler = handler ?: return
            val torch = torchEnabled
            runCatching {
                val builder = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(preview)
                    addTarget(analysis)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                }
                session.setRepeatingRequest(builder.build(), null, bgHandler)
            }
        }
    }

    private fun selectBackCameraId(): String? = runCatching {
        val ids = cameraManager.cameraIdList
        ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }.getOrNull()

    private fun selectScanSize(camId: String): Pair<Int, Int> {
        val map = runCatching {
            cameraManager.getCameraCharacteristics(camId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        }.getOrNull()
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
        val preferred = sizes
            .filter { it.width in 640..1280 && it.height in 480..960 }
            .minByOrNull { kotlin.math.abs(it.width - 960) + kotlin.math.abs(it.height - 720) }
        return if (preferred != null) preferred.width to preferred.height else 960 to 720
    }

    private fun stopLocked() {
        active = false
        sessionGen++
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }

    /** 暂停并释放当前相机会话（可重新 start，用于切换手动输入或退后台）。 */
    fun stop() = synchronized(lock) { stopLocked() }

    /** 彻底销毁控制器（弹窗关闭时调用）。 */
    fun release() = synchronized(lock) {
        released = true
        stopLocked()
    }
}

/**
 * 全屏原生二维码扫描弹窗：
 * - 实时 Camera2 取景框扫码（支持电脑暗色终端反色二维码）
 * - 一键手电筒补光
 * - 从相册选择二维码截图识别
 * - 一键粘贴/手动输入桌面链接、Session ID、ws(s):// 或配对 JSON
 */
@Composable
fun QrScannerDialog(
    title: String = "扫码连接电脑桌面端",
    subtitle: String = "支持扫描 Claude 远控码、Codex WebSocket 码、SSH 链接或配对 JSON",
    onDismiss: () -> Unit,
    onScanned: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }
    var showManual by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPermission = granted
        if (!granted) cameraError = "未获得相机权限，可使用下方「从相册选图」或「粘贴链接」"
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            statusError = null
            val decoded = withContext(Dispatchers.IO) { QrCodeUtils.decodeFromUri(context, uri) }
            if (!decoded.isNullOrBlank()) {
                onScanned(decoded)
            } else {
                statusError = "未在图片中识别到有效二维码，请确保二维码清晰完整"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val controller = remember {
        Camera2QrController(
            context = context,
            onDecoded = { code ->
                scope.launch(Dispatchers.Main) { onScanned(code) }
            },
            onError = { err ->
                scope.launch(Dispatchers.Main) { cameraError = err }
            },
        )
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeSurface by remember { mutableStateOf<SurfaceTexture?>(null) }
    DisposableEffect(lifecycleOwner, controller, hasCameraPermission, cameraError, showManual) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> controller.stop()
                Lifecycle.Event.ON_RESUME -> {
                    val surf = activeSurface
                    if (surf != null && hasCameraPermission && cameraError == null && !showManual) {
                        controller.start(surf)
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    DisposableEffect(controller) {
        onDispose {
            activeSurface = null
            controller.release()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        SyncFullscreenDialogWindow(DarkOverlayTokens.backdrop)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(DarkOverlayTokens.backdrop),
        ) {
            if (hasCameraPermission && cameraError == null && !showManual) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                                    activeSurface = surface
                                    controller.start(surface)
                                }
                                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    if (activeSurface === surface) activeSurface = null
                                    controller.stop()
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
                            }
                        }
                    },
                )
                // 取景框遮罩与四角标线
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(250.dp),
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val c = DarkOverlayTokens.accent
                        val stroke = 4.dp.toPx()
                        val corner = 28.dp.toPx()
                        val w = size.width
                        val h = size.height
                        drawLine(c, Offset(0f, 0f), Offset(corner, 0f), stroke, StrokeCap.Round)
                        drawLine(c, Offset(0f, 0f), Offset(0f, corner), stroke, StrokeCap.Round)
                        drawLine(c, Offset(w, 0f), Offset(w - corner, 0f), stroke, StrokeCap.Round)
                        drawLine(c, Offset(w, 0f), Offset(w, corner), stroke, StrokeCap.Round)
                        drawLine(c, Offset(0f, h), Offset(corner, h), stroke, StrokeCap.Round)
                        drawLine(c, Offset(0f, h), Offset(0f, h - corner), stroke, StrokeCap.Round)
                        drawLine(c, Offset(w, h), Offset(w - corner, h), stroke, StrokeCap.Round)
                        drawLine(c, Offset(w, h), Offset(w, h - corner), stroke, StrokeCap.Round)
                    }
                }
            }

            // 顶部栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(DarkOverlayTokens.scrimSoft)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(GaliaisIcons.Close, contentDescription = "关闭扫码", tint = Color.White, modifier = Modifier.size(20.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text(subtitle, style = MaterialTheme.typography.labelSmall, color = DarkOverlayTokens.inkMuted)
                }
            }

            // 权限缺失 / 手动输入卡片
            if (!hasCameraPermission || cameraError != null || showManual) {
                CrispCard(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    background = G.surface,
                    padding = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!showManual) {
                            Text(
                                cameraError ?: "需要相机权限以实时扫描电脑端二维码",
                                style = MaterialTheme.typography.bodySmall,
                                color = G.ink,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!hasCameraPermission) {
                                    PrimaryPillButton("授予相机权限", onClick = {
                                        cameraError = null
                                        permissionLauncher.launch(Manifest.permission.CAMERA)
                                    })
                                }
                                SecondaryPillButton("从相册选图", onClick = { galleryLauncher.launch("image/*") })
                            }
                        } else {
                            Text("粘贴桌面端链接 / Session ID / 配对 JSON", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            GaliaisTextField(
                                value = manualInput,
                                onValueChange = { manualInput = it; statusError = null },
                                placeholder = { Text("https://claude.ai/code/cse_... 或 ws://192.168.1.5:4500") },
                                minLines = 2,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SecondaryPillButton("从剪贴板粘贴", onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val primary = cm?.primaryClip
                                    val clip = if (primary != null && primary.itemCount > 0) {
                                        primary.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                    } else ""
                                    if (clip.isNotBlank()) manualInput = clip
                                    else statusError = "剪贴板为空"
                                })
                                PrimaryPillButton("识别并连接", enabled = manualInput.isNotBlank(), onClick = {
                                    onScanned(manualInput.trim())
                                })
                            }
                        }
                    }
                }
            }

            // 底部操作栏
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(DarkOverlayTokens.scrim)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                statusError?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = DarkOverlayTokens.dangerSoft)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    if (hasCameraPermission && cameraError == null && !showManual) {
                        CompactActionButton(
                            text = if (torchOn) "关闭补光" else "手电筒",
                            primary = torchOn,
                            onClick = {
                                torchOn = !torchOn
                                controller.setTorch(torchOn)
                            },
                        )
                    }
                    CompactActionButton(
                        text = "从相册选二维码",
                        onClick = { galleryLauncher.launch("image/*") },
                    )
                    CompactActionButton(
                        text = if (showManual) "返回扫码" else "粘贴链接",
                        primary = showManual,
                        onClick = {
                            showManual = !showManual
                            statusError = null
                        },
                    )
                }
            }
        }
    }
}

/** 渲染文本对应的清晰二维码图片卡片（供反向守护等场景扫码使用）。 */
@Composable
fun QrCodeImageCard(
    content: String,
    caption: String = "",
    modifier: Modifier = Modifier,
) {
    val bmp = remember(content) { QrCodeUtils.encodeToImageBitmap(content, 440) }
    if (bmp == null) return
    Column(
        modifier = modifier
            .clip(D.shape(10.dp))
            .background(Color.White)
            .border(1.dp, G.border, D.shape(10.dp))
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Image(
            bitmap = bmp,
            contentDescription = caption.ifBlank { "二维码" },
            modifier = Modifier
                .size(168.dp)
                .aspectRatio(1f),
        )
        if (caption.isNotBlank()) {
            Text(caption, style = MaterialTheme.typography.labelSmall, color = DarkOverlayTokens.qrCaptionOnWhite)
        }
    }
}
