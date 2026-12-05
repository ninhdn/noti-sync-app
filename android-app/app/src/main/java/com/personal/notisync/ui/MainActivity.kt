package com.personal.notisync.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.core.OutboundOutcome
import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.data.SyncLogEntity
import com.personal.notisync.model.DeviceStatusDto
import com.personal.notisync.network.WsConnectionState
import com.personal.notisync.service.NotiCatcherService
import com.personal.notisync.service.SyncKeepAliveService
import com.personal.notisync.ui.theme.NotiSyncTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as NotiSyncApp

        if (app.prefs.isPaired() && app.prefs.syncEnabled) {
            SyncKeepAliveService.startOrUpdate(this)
        }

        setContent {
            NotiSyncTheme {
                NotiSyncRootScreen(app)
            }
        }
    }
}

@Composable
private fun NotiSyncRootScreen(app: NotiSyncApp) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var pairingRefreshKey by remember { mutableIntStateOf(0) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Trang chủ") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.QrCode2, contentDescription = null) },
                    label = { Text("Ghép đôi") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.FilterList, contentDescription = null) },
                    label = { Text("Lọc App") },
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Security, contentDescription = null) },
                    label = { Text("HyperOS") },
                )
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding)) {
            when (selectedTab) {
                0 -> DashboardScreen(
                    app = app,
                    refreshTrigger = pairingRefreshKey,
                    onOpenPairing = { selectedTab = 1 },
                    onOpenPermissions = { selectedTab = 3 },
                )
                1 -> PairingScreen(
                    app = app,
                    onPairedChanged = { pairingRefreshKey++ },
                )
                2 -> AppFilterScreen(app = app)
                3 -> OnboardingScreen(app = app)
            }
        }
    }
}

@Composable
private fun DashboardScreen(
    app: NotiSyncApp,
    refreshTrigger: Int,
    onOpenPairing: () -> Unit,
    onOpenPermissions: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val dao = app.database.syncDao()
    val lifecycleOwner = LocalLifecycleOwner.current

    val logs by dao.observeRecentLogs(50).collectAsState(initial = emptyList())
    val outboxCount by dao.observeOutboxCount().collectAsState(initial = 0)
    val wsState by app.webSocketClient.state.collectAsState()
    val listenerConnected by NotiCatcherService.isListenerConnected.collectAsState()

    var syncEnabled by remember { mutableStateOf(app.prefs.syncEnabled) }
    var peers by remember { mutableStateOf<List<DeviceStatusDto>>(emptyList()) }
    var actionFeedback by remember { mutableStateOf<String?>(null) }
    var listenerPermEnabled by remember {
        mutableStateOf(NotiCatcherService.isNotificationListenerEnabled(app))
    }
    var resumeRefreshKey by remember { mutableIntStateOf(0) }

    val isPaired = app.prefs.isPaired()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerPermEnabled = NotiCatcherService.isNotificationListenerEnabled(app)
                resumeRefreshKey++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(refreshTrigger, resumeRefreshKey, isPaired) {
        if (isPaired) {
            val authToken = AesCipher.deriveRoomAuthToken(
                app.prefs.roomId,
                app.prefs.aesKeyBase64,
            )
            app.apiClient.getStatus(app.prefs.serverUrl, app.prefs.roomId, authToken)
                .onSuccess { status ->
                    peers = status.devices.filter { it.deviceId != app.prefs.deviceId }
                }
        } else {
            peers = emptyList()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "NotiSync Dual",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "${app.prefs.deviceName} ${if (app.prefs.isChinaRomMode) "• ROM CN" else "• Global"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = syncEnabled,
                onCheckedChange = { enabled ->
                    syncEnabled = enabled
                    app.prefs.syncEnabled = enabled
                    if (enabled && app.prefs.isPaired()) {
                        SyncKeepAliveService.startOrUpdate(app)
                    } else {
                        SyncKeepAliveService.stop(app)
                    }
                },
            )
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusLine(
                    label = "WebSocket Keep-Alive",
                    value = when (wsState) {
                        WsConnectionState.CONNECTED -> "Đang kết nối (Realtime)"
                        WsConnectionState.CONNECTING -> "Đang kết nối lại..."
                        WsConnectionState.DISCONNECTED -> "Ngắt kết nối"
                    },
                    ok = wsState == WsConnectionState.CONNECTED,
                )
                StatusLine(
                    label = "NotificationListener",
                    value = when {
                        listenerConnected -> "Đang lắng nghe"
                        listenerPermEnabled -> "Đã cấp quyền (Chờ rebind)"
                        else -> "Chưa cấp quyền"
                    },
                    ok = listenerPermEnabled,
                )
                StatusLine(
                    label = "Kênh dự phòng FCM",
                    value = if (app.isFirebaseConfigured()) "Đã cấu hình" else "Chưa gắn google-services.json (Dùng WS)",
                    ok = app.isFirebaseConfigured(),
                )
                StatusLine(
                    label = "Hàng đợi Offline (Outbox)",
                    value = "$outboxCount tin chờ gửi",
                    ok = outboxCount == 0,
                )
                if (peers.isNotEmpty()) {
                    peers.forEach { p ->
                        StatusLine(
                            label = "Máy ghép đôi: ${p.deviceName}",
                            value = if (p.wsOnline) "Online" else "Offline / Sleep",
                            ok = p.wsOnline,
                        )
                    }
                }
            }
        }

        if (!isPaired || !listenerPermEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isPaired) {
                    Button(onClick = onOpenPairing, modifier = Modifier.weight(1f)) {
                        Text("Ghép đôi 2 máy")
                    }
                }
                if (!listenerPermEnabled) {
                    OutlinedButton(onClick = onOpenPermissions, modifier = Modifier.weight(1f)) {
                        Text("Bật quyền HyperOS")
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            val res = app.coordinator.sendTestNotification()
                            actionFeedback = when (res) {
                                is OutboundOutcome.Sent -> "Đã gửi thông báo test sang máy kia!"
                                is OutboundOutcome.QueuedOffline -> "Đang mất mạng — đã lưu Outbox chờ gửi."
                                is OutboundOutcome.DedupSkipped -> "Bỏ qua trùng lặp: ${res.reason}"
                                is OutboundOutcome.Skipped -> "Đã bỏ qua: ${res.reason}"
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Gửi test")
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val flushed = app.coordinator.flushOutbox()
                            val pulled = app.coordinator.pullPendingAndAck()
                            app.webSocketClient.reconnectNow()
                            val authToken = AesCipher.deriveRoomAuthToken(
                                app.prefs.roomId,
                                app.prefs.aesKeyBase64,
                            )
                            val statusRes = app.apiClient.getStatus(
                                app.prefs.serverUrl,
                                app.prefs.roomId,
                                authToken,
                            )
                            statusRes.onSuccess { status ->
                                peers = status.devices.filter { it.deviceId != app.prefs.deviceId }
                            }
                            actionFeedback = if (statusRes.isSuccess) {
                                "Đồng bộ xong: đẩy $flushed tin Outbox, kéo $pulled tin mới."
                            } else {
                                "Đẩy $flushed tin Outbox, kéo $pulled tin mới (không cập nhật được trạng thái server: ${statusRes.exceptionOrNull()?.message})."
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Đồng bộ ngay")
                }
            }
        }

        if (!actionFeedback.isNullOrBlank()) {
            Text(
                text = actionFeedback!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Text(
            text = "Lịch sử đồng bộ gần nhất (${logs.size}/50)",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (logs.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ) {
                        Text(
                            text = "Chưa có thông báo nào được đồng bộ.",
                            modifier = Modifier.padding(14.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            } else {
                items(logs, key = { it.id }) { log ->
                    SyncLogCard(log)
                }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = if (ok) Color(0xFF198038) else Color(0xFFB25E09),
        )
    }
}

@Composable
private fun SyncLogCard(log: SyncLogEntity) {
    val timeStr = remember(log.timestamp) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestamp))
    }
    val dirLabel = if (log.direction == "INBOUND") "NHẬN" else "GỬI"
    val latencyLabel = if (log.latencyMs > 0) " • ${log.latencyMs}ms" else ""

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "[$dirLabel • ${log.viaChannel}] ${log.appName}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (log.direction == "INBOUND") MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = "$timeStr • ${log.status}$latencyLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (log.title.isNotBlank()) {
                Text(log.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            }
            if (log.body.isNotBlank()) {
                Text(
                    text = log.body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                )
            }
        }
    }
}
