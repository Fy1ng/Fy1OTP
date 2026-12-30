package com.fy1ng.fy1otp.ui.scanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.fy1ng.fy1otp.ui.theme.LocalFy1OtpPalette
import com.fy1ng.fy1otp.ui.theme.PrimaryActionButton
import com.fy1ng.fy1otp.ui.theme.SecondaryActionButton
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 100% offline CameraX + ZXing QR code scanner bottom sheet.
 * Non-blocking lifecycle disposal: guards late ProcessCameraProvider callbacks with `isDisposed`
 * and never calls blocking `Future.get()` on the UI thread before completion.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrScannerSheet(
    onDismiss: () -> Unit,
    onQrDetected: (String) -> Unit,
    onSwitchToPaste: () -> Unit,
    title: String = "扫描桌面端配对二维码",
    subtitle: String = "打开电脑端「手机配对与测试」生成 5 分钟一次性二维码",
    pasteButtonText: String = "无法扫码? 直接粘贴配对文本",
    permissionRationale: String = "相机仅在当前扫码窗口开启期间离线识别二维码, 不拍照、不上传任何画面; 您也可以直接粘贴配对文本完成绑定.",
    cameraUnavailableHint: String = "当前设备未检测到可用后置摄像头, 请使用下方粘贴配对文本或局域网发现",
) {
    val context = LocalContext.current
    val p = LocalFy1OtpPalette.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequestedOnce by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        permissionRequestedOnce = true
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.ink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = p.ink,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "关闭扫码窗口",
                        tint = p.inkMuted,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            if (hasCameraPermission) {
                CameraQrPreviewBox(
                    onQrDetected = onQrDetected,
                    cameraUnavailableHint = cameraUnavailableHint,
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(p.surfaceSubtle)
                        .border(1.dp, p.border, RoundedCornerShape(12.dp))
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "需要相机权限用于扫描二维码",
                        style = MaterialTheme.typography.titleSmall,
                        color = p.ink,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = permissionRationale,
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkMuted,
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        PrimaryActionButton(
                            text = if (permissionRequestedOnce) "打开系统权限设置" else "授予相机权限",
                            onClick = {
                                if (permissionRequestedOnce) {
                                    val intent = Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null)
                                    )
                                    context.startActivity(intent)
                                } else {
                                    permLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            SecondaryActionButton(
                text = pasteButtonText,
                icon = Icons.Outlined.ContentPaste,
                onClick = onSwitchToPaste,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CameraQrPreviewBox(
    onQrDetected: (String) -> Unit,
    cameraUnavailableHint: String,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val p = LocalFy1OtpPalette.current

    val hasDelivered = remember { AtomicBoolean(false) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(lifecycleOwner) {
        val isDisposed = AtomicBoolean(false)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        var boundProvider: ProcessCameraProvider? = null
        var boundPreview: Preview? = null
        var boundAnalysis: ImageAnalysis? = null

        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.CHARACTER_SET to "UTF-8",
                )
            )
        }

        val listener = Runnable {
            if (isDisposed.get()) return@Runnable
            try {
                val provider = cameraProviderFuture.get()
                if (isDisposed.get()) return@Runnable

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val resSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        if (!isDisposed.get() && !hasDelivered.get()) {
                            val decoded = decodeQrFromYuvPlane(imageProxy, reader)
                            if (!decoded.isNullOrBlank() &&
                                !isDisposed.get() &&
                                hasDelivered.compareAndSet(false, true)
                            ) {
                                mainExecutor.execute {
                                    if (!isDisposed.get()) {
                                        onQrDetected(decoded)
                                    }
                                }
                            }
                        }
                    } finally {
                        imageProxy.close()
                    }
                }

                provider.unbind(preview, analysis)
                boundCamera = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                boundProvider = provider
                boundPreview = preview
                boundAnalysis = analysis
                cameraError = null
            } catch (_: Exception) {
                if (!isDisposed.get()) {
                    cameraError = cameraUnavailableHint
                }
            }
        }
        cameraProviderFuture.addListener(listener, mainExecutor)

        onDispose {
            isDisposed.set(true)
            boundAnalysis?.clearAnalyzer()
            try {
                val provider = boundProvider
                if (provider != null) {
                    val useCases = listOfNotNull(boundPreview, boundAnalysis).toTypedArray()
                    if (useCases.isNotEmpty()) {
                        provider.unbind(*useCases)
                    }
                }
            } catch (_: Exception) {
            }
            analysisExecutor.shutdown()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1.1f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF090D14))
            .border(1.dp, p.borderStrong, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (cameraError != null) {
            Text(
                text = cameraError!!,
                color = Color(0xFFF1F5F9),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(24.dp),
            )
        } else {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize(0.64f)
                    .border(1.5.dp, Color(0xFF38BDF8).copy(alpha = 0.85f), RoundedCornerShape(14.dp))
            )

            val hasFlash = boundCamera?.cameraInfo?.hasFlashUnit() == true
            if (hasFlash) {
                IconButton(
                    onClick = {
                        val next = !torchOn
                        torchOn = next
                        boundCamera?.cameraControl?.enableTorch(next)
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .size(48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0x990B0E14)),
                ) {
                    Icon(
                        imageVector = if (torchOn) Icons.Outlined.FlashlightOff else Icons.Outlined.FlashlightOn,
                        contentDescription = if (torchOn) "关闭补光灯" else "开启补光灯",
                        tint = Color.White,
                    )
                }
            }
        }
    }
}

private fun decodeQrFromYuvPlane(
    image: ImageProxy,
    reader: MultiFormatReader,
): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    if (width <= 0 || height <= 0) return null

    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val buffer = plane.buffer
    buffer.rewind()

    val tightY = ByteArray(width * height)
    try {
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(tightY, 0, width * height)
        } else if (pixelStride == 1) {
            for (row in 0 until height) {
                buffer.position(row * rowStride)
                buffer.get(tightY, row * width, width)
            }
        } else {
            val rowBuf = ByteArray(rowStride)
            for (row in 0 until height) {
                buffer.position(row * rowStride)
                val toRead = minOf(rowStride, buffer.remaining())
                buffer.get(rowBuf, 0, toRead)
                val dstOffset = row * width
                for (col in 0 until width) {
                    val srcIdx = col * pixelStride
                    if (srcIdx < toRead) {
                        tightY[dstOffset + col] = rowBuf[srcIdx]
                    }
                }
            }
        }

        val source = PlanarYUVLuminanceSource(
            tightY,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return reader.decodeWithState(bitmap).text
    } catch (_: Exception) {
        return null
    } finally {
        reader.reset()
    }
}
