package com.personal.notisync.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.device.XiaomiOptimizationHelper
import com.personal.notisync.service.NotiCatcherService

@Composable
fun OnboardingScreen(app: NotiSyncApp) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val profile = remember { XiaomiOptimizationHelper.detectDeviceProfile() }

    var hasPostPermission by remember { mutableStateOf(checkPostPermission(context)) }
    var hasListenerAccess by remember {
        mutableStateOf(NotiCatcherService.isNotificationListenerEnabled(context))
    }
    var ignoringBattery by remember {
        mutableStateOf(XiaomiOptimizationHelper.isIgnoringBatteryOptimizations(context))
    }

    val postPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPostPermission = granted
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPostPermission = checkPostPermission(context)
                hasListenerAccess = NotiCatcherService.isNotificationListenerEnabled(context)
                ignoringBattery = XiaomiOptimizationHelper.isIgnoringBatteryOptimizations(context)
                if (hasListenerAccess) {
                    NotiCatcherService.requestRebindSafe(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Quyền & Chống giết app (HyperOS)",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
            ),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "Thiết bị phát hiện: ${profile.label}",
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (app.prefs.isChinaRomMode || profile.isLikelyChinaRom) {
                        "Xiaomi ROM Nội địa: Bắt buộc bật Autostart, Không hạn chế pin và Khóa app trong Đa nhiệm để WebSocket Keep-Alive hoạt động 24/7."
                    } else {
                        "HyperOS / Android: Cần bật Đọc thông báo, Bỏ tối ưu hóa pin và Autostart để không trễ thông báo."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        PermissionStepCard(
            title = "1. Quyền hiển thị Thông báo (Android 13+)",
            description = "Cho phép hiển thị thông báo giải mã từ máy còn lại.",
            granted = hasPostPermission,
            actionLabel = "Cấp quyền ngay",
            onAction = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    postPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            },
        )

        PermissionStepCard(
            title = "2. Quyền Truy cập Thông báo (Notification Access)",
            description = "Nếu bị xám trên Android 13/14/15: bấm 'Mở Thông tin App' → dấu 3 chấm góc phải trên → 'Cho phép cài đặt bị hạn chế', rồi quay lại bật.",
            granted = hasListenerAccess,
            actionLabel = "Mở Cài đặt Thông báo",
            onAction = {
                safeStartActivity(context, XiaomiOptimizationHelper.notificationListenerSettingsIntent())
            },
            secondaryLabel = "Mở Thông tin App (Restricted Settings)",
            onSecondary = {
                safeStartActivity(context, XiaomiOptimizationHelper.appInfoSettingsIntent(context))
            },
        )

        PermissionStepCard(
            title = "3. Tắt Tối ưu hóa pin (Ignore Battery Optimizations)",
            description = "Bắt buộc để Android Doze Mode không đóng băng dịch vụ.",
            granted = ignoringBattery,
            actionLabel = "Tắt tối ưu hóa pin",
            onAction = {
                safeStartActivity(
                    context,
                    XiaomiOptimizationHelper.ignoreBatteryOptimizationIntent(context),
                )
            },
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("4. Thiết lập riêng Xiaomi / POCO (HyperOS)", fontWeight = FontWeight.SemiBold)
                Text(
                    "Bật đủ 3 mục sau trên cả POCO X4 GT và Xiaomi 15 Pro nội địa:",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    onClick = {
                        safeStartActivity(context, XiaomiOptimizationHelper.miuiAutostartIntent(context))
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Mở Tự khởi chạy (Autostart)")
                }
                OutlinedButton(
                    onClick = {
                        safeStartActivity(context, XiaomiOptimizationHelper.miuiBatterySaverIntent(context))
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Tiết kiệm pin → Chọn 'Không hạn chế'")
                }
                OutlinedButton(
                    onClick = {
                        safeStartActivity(
                            context,
                            XiaomiOptimizationHelper.miuiOtherPermissionsIntent(context),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Quyền khác → Bật Pop-up nền & Màn hình khóa")
                }
                Text(
                    "5. Khóa đa nhiệm: Vuốt mở Đa nhiệm → Nhấn giữ thẻ NotiSync Dual → Bấm biểu tượng Ổ khóa 🔒.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PermissionStepCard(
    title: String,
    description: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (granted) Color(0xFF198038) else Color(0xFFFF832B),
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.size(8.dp))
                Text(title, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
                Text(if (granted) "$actionLabel (Đã bật)" else actionLabel)
            }
            if (secondaryLabel != null && onSecondary != null) {
                OutlinedButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth()) {
                    Text(secondaryLabel)
                }
            }
        }
    }
}

private fun safeStartActivity(context: android.content.Context, intent: android.content.Intent) {
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        runCatching {
            context.startActivity(XiaomiOptimizationHelper.appInfoSettingsIntent(context))
        }
    }
}

private fun checkPostPermission(context: android.content.Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}
