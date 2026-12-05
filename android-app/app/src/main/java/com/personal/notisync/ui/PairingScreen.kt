package com.personal.notisync.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.model.DevicePreset
import com.personal.notisync.model.PairingPayload
import com.personal.notisync.service.SyncKeepAliveService
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Composable
fun PairingScreen(
    app: NotiSyncApp,
    onPairedChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var deviceName by remember { mutableStateOf(app.prefs.deviceName) }
    var isChinaRom by remember { mutableStateOf(app.prefs.isChinaRomMode) }
    var serverUrl by remember { mutableStateOf(app.prefs.serverUrl) }
    var roomId by remember { mutableStateOf(app.prefs.roomId) }
    var aesKey by remember { mutableStateOf(app.prefs.aesKeyBase64) }
    var manualUri by remember { mutableStateOf("") }
    var showScanner by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showScanner = true
        } else {
            statusBanner = "Cần quyền Camera để quét mã QR (hoặc dán mã ghép đôi bên dưới)."
        }
    }

    val pairingUri = remember(roomId, aesKey, serverUrl, deviceName) {
        if (roomId.isNotBlank() && aesKey.isNotBlank() && serverUrl.isNotBlank()) {
            PairingPayload(
                roomId = roomId,
                aesKeyBase64 = aesKey,
                serverUrl = serverUrl,
                creatorName = deviceName,
            ).toPairingUri()
        } else {
            ""
        }
    }

    val qrBitmap = remember(pairingUri) {
        if (pairingUri.isNotBlank()) generateQrBitmap(pairingUri, 560) else null
    }

    fun applyAndConnect(newRoomId: String, newAesKey: String, newServerUrl: String) {
        app.prefs.deviceName = deviceName
        app.prefs.isChinaRomMode = isChinaRom
        app.prefs.savePairing(newRoomId, newAesKey, newServerUrl)
        roomId = newRoomId
        aesKey = newAesKey
        serverUrl = newServerUrl
        SyncKeepAliveService.startOrUpdate(context)
        scope.launch {
            val reg = app.coordinator.registerSelfWithServer()
            statusBanner = if (reg.isSuccess) {
                "Đã ghép đôi và đăng ký phòng $newRoomId thành công!"
            } else {
                "Đã lưu khóa E2EE. Đang chờ kết nối server: ${reg.exceptionOrNull()?.message}"
            }
            onPairedChanged()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Ghép đôi E2EE (AES-256-GCM)",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("1. Cấu hình thiết bị & Server Relay", fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DevicePreset.entries.take(2).forEach { preset ->
                        FilterChip(
                            selected = deviceName.contains(
                                if (preset == DevicePreset.POCO_X4_GT) "POCO" else "15 Pro",
                                ignoreCase = true,
                            ),
                            onClick = {
                                app.prefs.applyDevicePreset(preset)
                                deviceName = app.prefs.deviceName
                                isChinaRom = app.prefs.isChinaRomMode
                            },
                            label = {
                                Text(
                                    if (preset == DevicePreset.POCO_X4_GT) "POCO X4 GT"
                                    else "Mi 15 Pro CN",
                                )
                            },
                        )
                    }
                }

                OutlinedTextField(
                    value = deviceName,
                    onValueChange = {
                        deviceName = it
                        app.prefs.deviceName = it
                    },
                    label = { Text("Tên hiển thị máy này") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = {
                        serverUrl = it
                        app.prefs.serverUrl = it
                    },
                    label = { Text("URL Cloudflare Worker") },
                    placeholder = { Text("https://noti-sync-worker.yourname.workers.dev") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Chế độ ROM Nội địa (HyperOS CN)", fontWeight = FontWeight.Medium)
                        Text(
                            "Ưu tiên WebSocket Keep-Alive liên tục khi FCM bị chặn",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = isChinaRom,
                        onCheckedChange = {
                            isChinaRom = it
                            app.prefs.isChinaRomMode = it
                        },
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("2. Tạo hoặc Quét mã QR (Không cần GMS)", fontWeight = FontWeight.SemiBold)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val err = validateServerUrl(serverUrl)
                            if (err != null) {
                                statusBanner = err
                                return@Button
                            }
                            val newRoom = AesCipher.generateRoomId()
                            val newKey = AesCipher.generateAesKeyBase64()
                            showScanner = false
                            applyAndConnect(newRoom, newKey, serverUrl.trim().trimEnd('/'))
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.QrCode2, contentDescription = null)
                        Spacer(Modifier.size(6.dp))
                        Text("Tạo QR mới")
                    }

                    OutlinedButton(
                        onClick = {
                            if (showScanner) {
                                showScanner = false
                            } else {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.CAMERA,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    showScanner = true
                                } else {
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                        Spacer(Modifier.size(6.dp))
                        Text(if (showScanner) "Đóng Camera" else "Quét QR")
                    }
                }

                if (roomId.isNotBlank() && aesKey.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val err = validateServerUrl(serverUrl)
                                if (err != null) {
                                    statusBanner = err
                                    return@OutlinedButton
                                }
                                applyAndConnect(roomId, aesKey, serverUrl.trim().trimEnd('/'))
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Lưu & Kết nối lại")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    app.coordinator.unregisterSelfFromServer()
                                    SyncKeepAliveService.stop(context)
                                    app.prefs.clearPairing()
                                    roomId = ""
                                    aesKey = ""
                                    showScanner = false
                                    statusBanner = "Đã ngắt ghép đôi thiết bị."
                                    onPairedChanged()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Ngắt ghép đôi")
                        }
                    }
                }

                if (showScanner) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(androidx.compose.ui.graphics.Color.Black),
                    ) {
                        OfflineQrScannerView(
                            onQrDetected = { raw ->
                                runCatching { PairingPayload.fromPairingUri(raw) }
                                    .onSuccess { parsed ->
                                        showScanner = false
                                        applyAndConnect(
                                            parsed.roomId,
                                            parsed.aesKeyBase64,
                                            parsed.serverUrl,
                                        )
                                    }
                                    .onFailure {
                                        statusBanner = "Mã QR không hợp lệ: ${it.message}"
                                    }
                                    .isSuccess
                            },
                        )
                    }
                }

                if (qrBitmap != null && !showScanner) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "QR Pairing Code",
                            modifier = Modifier
                                .size(220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(androidx.compose.ui.graphics.Color.White)
                                .padding(8.dp),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Room: $roomId",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("NotiSync Pairing", pairingUri))
                                statusBanner = "Đã sao chép chuỗi ghép đôi E2EE!"
                            },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Spacer(Modifier.size(6.dp))
                            Text("Sao chép mã ghép đôi")
                        }
                    }
                }

                OutlinedTextField(
                    value = manualUri,
                    onValueChange = { manualUri = it },
                    label = { Text("Hoặc dán mã ghép đôi (notisync://pair?...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        runCatching { PairingPayload.fromPairingUri(manualUri) }
                            .onSuccess { parsed ->
                                applyAndConnect(
                                    parsed.roomId,
                                    parsed.aesKeyBase64,
                                    parsed.serverUrl,
                                )
                                manualUri = ""
                            }
                            .onFailure {
                                statusBanner = "Chuỗi ghép đôi không hợp lệ: ${it.message}"
                            }
                    },
                    enabled = manualUri.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Kết nối từ mã đã dán")
                }
            }
        }

        if (!statusBanner.isNullOrBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
            ) {
                Text(
                    text = statusBanner!!,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

private fun validateServerUrl(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (!trimmed.startsWith("https://", ignoreCase = true) &&
        !trimmed.startsWith("http://", ignoreCase = true)
    ) {
        return "URL Cloudflare Worker phải bắt đầu bằng https:// hoặc http://"
    }
    if (trimmed.contains("example.workers.dev", ignoreCase = true)) {
        return "Vui lòng thay URL mẫu example.workers.dev bằng URL Worker thực tế của bạn."
    }
    return null
}

@Composable
private fun OfflineQrScannerView(
    onQrDetected: (String) -> Boolean,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val reader = remember {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                ),
            )
        }
    }
    val detectedOnce = remember { AtomicBoolean(false) }
    val lastRejectedAtMs = remember { AtomicLong(0L) }
    val cameraProviderRef = remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cameraProviderRef.value?.unbindAll() }
            cameraExecutor.shutdown()
        }
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
            cameraProviderFuture.addListener({
                val provider = runCatching { cameraProviderFuture.get() }.getOrNull()
                    ?: return@addListener
                cameraProviderRef.value = provider

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }

                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(960, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    try {
                        if (detectedOnce.get()) return@setAnalyzer
                        val now = System.currentTimeMillis()
                        if (now - lastRejectedAtMs.get() < 1500L) return@setAnalyzer

                        val plane = imageProxy.planes.firstOrNull() ?: return@setAnalyzer
                        val width = imageProxy.width
                        val height = imageProxy.height
                        val rowStride = plane.rowStride
                        val pixelStride = plane.pixelStride
                        val buffer = plane.buffer
                        val data = ByteArray(width * height)

                        if (pixelStride == 1 && rowStride == width) {
                            buffer.get(data, 0, minOf(data.size, buffer.remaining()))
                        } else {
                            val rowBuffer = ByteArray(rowStride)
                            for (row in 0 until height) {
                                val remaining = buffer.remaining()
                                if (remaining <= 0) break
                                val toRead = minOf(rowStride, remaining)
                                buffer.get(rowBuffer, 0, toRead)
                                val dstOffset = row * width
                                if (pixelStride == 1) {
                                    System.arraycopy(rowBuffer, 0, data, dstOffset, minOf(width, toRead))
                                } else {
                                    for (col in 0 until width) {
                                        val srcIdx = col * pixelStride
                                        if (srcIdx < toRead) {
                                            data[dstOffset + col] = rowBuffer[srcIdx]
                                        }
                                    }
                                }
                            }
                        }

                        val source = PlanarYUVLuminanceSource(
                            data,
                            width,
                            height,
                            0,
                            0,
                            width,
                            height,
                            false,
                        )
                        val bitmap = BinaryBitmap(HybridBinarizer(source))
                        val result = runCatching { reader.decodeWithState(bitmap) }.getOrNull()
                        if (result != null && result.text.isNotBlank()) {
                            val text = result.text
                            lastRejectedAtMs.set(now)
                            ContextCompat.getMainExecutor(context).execute {
                                if (!detectedOnce.get() && onQrDetected(text)) {
                                    detectedOnce.set(true)
                                }
                            }
                        }
                    } finally {
                        reader.reset()
                        imageProxy.close()
                    }
                }

                runCatching {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                }
            }, ContextCompat.getMainExecutor(ctx))

            previewView
        },
    )
}

private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
    return runCatching {
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }.getOrNull()
}
