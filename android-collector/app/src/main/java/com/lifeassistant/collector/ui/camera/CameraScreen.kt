package com.lifeassistant.collector.ui.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lifeassistant.collector.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

@Composable
fun CameraScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val container = (context.applicationContext as App).container
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var requestedOnce by remember { mutableStateOf(false) }
    var permanentlyDenied by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        requestedOnce = true
        if (!granted) {
            val activity = context.findActivity()
            permanentlyDenied = activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
        } else {
            permanentlyDenied = false
        }
    }

    // 返回前景时自动重检权限（例如用户从系统设置页开启相机权限后回来）
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                hasPermission = granted
                if (granted) permanentlyDenied = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (!hasPermission && !requestedOnce) {
            requestedOnce = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    var capturedFile by remember { mutableStateOf<File?>(null) }
    var note by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }

    // 退出相机页时若存在未提交的原图临时文件，主动清理防止残留含 EXIF 原图
    DisposableEffect(Unit) {
        onDispose {
            if (!submitted) {
                runCatching { capturedFile?.delete() }
            }
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                !hasPermission -> PermissionHint(
                    permanentlyDenied = permanentlyDenied,
                    onRequest = {
                        if (permanentlyDenied) {
                            val opened = runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null)
                                    )
                                )
                            }.isSuccess
                            if (!opened) {
                                scope.launch {
                                    snackbarHostState.showSnackbar("无法打开系统设置，请手动为本应用开启相机权限")
                                }
                            }
                        } else {
                            permissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    }
                )

                capturedFile != null -> PreviewConfirm(
                    file = capturedFile!!,
                    note = note,
                    onNoteChange = { if (it.length <= 100) note = it },
                    uploading = uploading,
                    onRetake = {
                        if (!uploading) {
                            runCatching { capturedFile?.delete() }
                            capturedFile = null
                        }
                    },
                    onConfirm = {
                        if (uploading) return@PreviewConfirm
                        val file = capturedFile ?: return@PreviewConfirm
                        uploading = true
                        scope.launch {
                            try {
                                val photoId = container.photoProcessor.process(
                                    sourceUri = null,
                                    sourceFile = file,
                                    note = note,
                                    deleteSourceOnSuccess = true,
                                    deleteSourceOnFailure = false
                                )
                                if (photoId != null) {
                                    submitted = true
                                    Toast.makeText(
                                        context,
                                        "已加入上传队列，识别结果将发至 QQ",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    onDone()
                                } else {
                                    snackbarHostState.showSnackbar("照片处理失败，请重试")
                                }
                            } finally {
                                uploading = false
                            }
                        }
                    }
                )

                else -> CameraCapture(
                    onCaptured = { capturedFile = it },
                    onErrorMessage = { msg ->
                        scope.launch { snackbarHostState.showSnackbar(msg) }
                    }
                )
            }
        }
    }
}

// ---------- 相机预览 ----------

@Composable
private fun CameraCapture(
    onCaptured: (File) -> Unit,
    onErrorMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var flashOn by remember { mutableStateOf(false) }
    var capturing by remember { mutableStateOf(false) }
    var cameraInitError by remember { mutableStateOf<String?>(null) }
    var retryEpoch by remember { mutableIntStateOf(0) }
    val executor = remember { ContextCompat.getMainExecutor(context) }

    // 切后台自动关闭手电筒，防止常亮耗电
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && flashOn) {
                flashOn = false
                runCatching { camera?.cameraControl?.enableTorch(false) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 离开拍照预览（切换确认页或退出）立即关闭手电筒并解绑 CameraX，释放相机句柄
    DisposableEffect(Unit) {
        onDispose {
            runCatching { camera?.cameraControl?.enableTorch(false) }
            runCatching { cameraProvider?.unbindAll() }
            camera = null
            imageCapture = null
        }
    }

    LaunchedEffect(retryEpoch) {
        cameraInitError = null
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val providerResult = suspendCancellableCoroutine<Result<ProcessCameraProvider>> { continuation ->
            providerFuture.addListener({
                val res = runCatching { providerFuture.get() }
                if (continuation.isActive) continuation.resume(res)
            }, executor)
        }
        val provider = providerResult.getOrElse {
            cameraInitError = "相机初始化失败，请确认未被其他应用占用"
            return@LaunchedEffect
        }
        cameraProvider = provider
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
        val bindResult = runCatching {
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                capture
            )
            imageCapture = capture
        }
        if (bindResult.isFailure) {
            cameraInitError = "无法启动后置相机，请稍后重试"
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        if (cameraInitError != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Text(cameraInitError.orEmpty(), color = Color.White)
                    Button(onClick = { retryEpoch++ }) { Text("重新打开相机") }
                }
            }
            return@Box
        }

        // 取景引导
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 24.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.Black.copy(alpha = 0.45f)
            ) {
                Text(
                    "把整张纸放进框内，光线充足效果更好",
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        // 取景框
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth(0.85f)
                .height(420.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Transparent)
        )

        // 底部操作
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    val target = !flashOn
                    val ok = runCatching { camera?.cameraControl?.enableTorch(target) }.isSuccess
                    if (ok) flashOn = target
                }
            ) {
                Icon(
                    if (flashOn) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                    contentDescription = "闪光灯",
                    tint = Color.White
                )
            }

            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .alpha(if (capturing) 0.5f else 1f)
                    .background(Color.White)
                    .clickable(enabled = !capturing && imageCapture != null) {
                        val capture = imageCapture ?: return@clickable
                        if (capturing) return@clickable
                        capturing = true
                        val file = File(context.cacheDir, "todo_${UUID.randomUUID()}.jpg")
                        val options = ImageCapture.OutputFileOptions.Builder(file).build()
                        capture.takePicture(
                            options,
                            executor,
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onImageSaved(
                                    outputFileResults: ImageCapture.OutputFileResults
                                ) {
                                    capturing = false
                                    if (flashOn) {
                                        flashOn = false
                                        runCatching { camera?.cameraControl?.enableTorch(false) }
                                    }
                                    onCaptured(file)
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    capturing = false
                                    runCatching { file.delete() }
                                    onErrorMessage("拍照失败，请重试")
                                }
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                if (capturing) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                }
            }

            Spacer(Modifier.size(48.dp))
        }
    }
}

// ---------- 预览确认 ----------

@Composable
private fun PreviewConfirm(
    file: File,
    note: String,
    onNoteChange: (String) -> Unit,
    uploading: Boolean,
    onRetake: () -> Unit,
    onConfirm: () -> Unit
) {
    // IO 线程异步解码 + EXIF 方向校正，避免主线程卡顿与竖拍横倒 90°
    var previewState by remember(file) { mutableStateOf<PreviewLoadState>(PreviewLoadState.Loading) }
    LaunchedEffect(file) {
        val loaded = withContext(Dispatchers.IO) { decodeOrientedPreview(file) }
        previewState = if (loaded != null) PreviewLoadState.Ready(loaded) else PreviewLoadState.Failed
    }

    val rawBitmap = (previewState as? PreviewLoadState.Ready)?.bitmap
    val imageBitmap = remember(rawBitmap) { rawBitmap?.asImageBitmap() }

    DisposableEffect(rawBitmap) {
        onDispose {
            runCatching { if (rawBitmap?.isRecycled == false) rawBitmap.recycle() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when {
            imageBitmap != null -> {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = "待上传照片",
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentScale = ContentScale.Fit
                )
            }

            previewState is PreviewLoadState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }

            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text("无法预览照片，请重拍")
                }
            }
        }

        OutlinedTextField(
            value = note,
            onValueChange = onNoteChange,
            label = { Text("简短备注（可选，如：待办 / 车位 / 演出票）") },
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = onRetake,
                modifier = Modifier.weight(1f),
                enabled = !uploading
            ) { Text("重拍") }
            Button(
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                enabled = !uploading && previewState !is PreviewLoadState.Failed
            ) {
                if (uploading) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text("确认上传")
                }
            }
        }
    }
}

private sealed class PreviewLoadState {
    data object Loading : PreviewLoadState()
    data class Ready(val bitmap: Bitmap) : PreviewLoadState()
    data object Failed : PreviewLoadState()
}

private fun decodeOrientedPreview(file: File, maxEdge: Int = 1600): Bitmap? = runCatching {
    if (!file.exists() || file.length() <= 0L) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0) return null

    var sample = 1
    val longEdge = maxOf(w, h)
    while (longEdge / sample > maxEdge) sample *= 2

    val decoded = BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sample }
    ) ?: return null

    val orientation = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        else -> return decoded
    }
    val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    if (rotated !== decoded) decoded.recycle()
    rotated
}.getOrNull()

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun PermissionHint(
    permanentlyDenied: Boolean,
    onRequest: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("需要相机权限才能使用拍照速记", style = MaterialTheme.typography.titleMedium)
        if (permanentlyDenied) {
            Spacer(Modifier.height(8.dp))
            Text(
                "相机权限已被拒绝，请在系统应用设置中手动开启后返回。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRequest) {
            Text(if (permanentlyDenied) "前往系统设置" else "授予相机权限")
        }
    }
}
