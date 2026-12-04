package com.personal.notisync.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.data.FilterMode
import com.personal.notisync.data.PrefsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
)

@Composable
fun AppFilterScreen(app: NotiSyncApp) {
    val context = LocalContext.current

    var filterMode by remember { mutableStateOf(app.prefs.filterMode) }
    var selectedPackages by remember { mutableStateOf(app.prefs.selectedPackages) }
    var autoDismiss by remember { mutableStateOf(app.prefs.autoDismissOnNative) }
    var wakeScreen by remember { mutableStateOf(app.prefs.wakeScreenOnReceive) }
    var query by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val mapped = apps
                .filter { it.packageName != context.packageName }
                .filter { info ->
                    val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    !isSystem || info.packageName in PrefsManager.DEFAULT_WHITELIST_PACKAGES
                }
                .map { info ->
                    InstalledAppItem(
                        packageName = info.packageName,
                        label = runCatching { pm.getApplicationLabel(info).toString() }
                            .getOrDefault(info.packageName),
                        isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    )
                }

            // Include popular defaults at top even if not yet installed on current test device
            val existingPkgs = mapped.map { it.packageName }.toSet()
            val extras = PrefsManager.DEFAULT_WHITELIST_PACKAGES
                .filter { it !in existingPkgs }
                .map { pkg ->
                    InstalledAppItem(pkg, friendlyName(pkg), false)
                }

            (mapped + extras).sortedWith(
                compareByDescending<InstalledAppItem> { it.packageName in selectedPackages }
                    .thenBy { it.label.lowercase() },
            )
        }
    }

    val filtered = remember(installedApps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) installedApps
        else installedApps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Lọc ứng dụng & Chống trùng lặp",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = filterMode == FilterMode.WHITELIST,
                        onClick = {
                            filterMode = FilterMode.WHITELIST
                            app.prefs.filterMode = FilterMode.WHITELIST
                        },
                        label = { Text("Whitelist (Chỉ app bật)") },
                    )
                    FilterChip(
                        selected = filterMode == FilterMode.BLACKLIST,
                        onClick = {
                            filterMode = FilterMode.BLACKLIST
                            app.prefs.filterMode = FilterMode.BLACKLIST
                        },
                        label = { Text("Blacklist (Chặn app bật)") },
                    )
                }

                OutlinedButton(
                    onClick = {
                        filterMode = FilterMode.WHITELIST
                        app.prefs.filterMode = FilterMode.WHITELIST
                        selectedPackages = PrefsManager.DEFAULT_WHITELIST_PACKAGES
                        app.prefs.selectedPackages = selectedPackages
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Chọn nhanh: Zalo, Messenger, Ngân hàng, SMS, Gmail")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Tự ẩn bản đồng bộ nếu máy tự nhận thông báo gốc",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = autoDismiss,
                        onCheckedChange = {
                            autoDismiss = it
                            app.prefs.autoDismissOnNative = it
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Sáng màn hình khi có thông báo đồng bộ (Doze)",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = wakeScreen,
                        onCheckedChange = {
                            wakeScreen = it
                            app.prefs.wakeScreenOnReceive = it
                        },
                    )
                }
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            placeholder = { Text("Tìm tên app hoặc package...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(filtered, key = { it.packageName }) { item ->
                val checked = item.packageName in selectedPackages
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.label, fontWeight = FontWeight.Medium)
                            Text(
                                item.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = checked,
                            onCheckedChange = { isOn ->
                                val next = selectedPackages.toMutableSet()
                                if (isOn) next.add(item.packageName) else next.remove(item.packageName)
                                selectedPackages = next
                                app.prefs.selectedPackages = next
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun friendlyName(pkg: String): String = when (pkg) {
    "com.zing.zalo" -> "Zalo"
    "com.facebook.orca" -> "Messenger"
    "org.telegram.messenger" -> "Telegram"
    "com.whatsapp" -> "WhatsApp"
    "com.tencent.mm" -> "WeChat"
    "com.google.android.gm" -> "Gmail"
    "com.google.android.apps.messaging" -> "Google Messages"
    "com.android.mms" -> "Tin nhắn SMS"
    "com.google.android.dialer" -> "Điện thoại (Google)"
    "com.android.incallui" -> "Cuộc gọi"
    "com.VCB" -> "VCB Digibank"
    "vn.com.techcombank.bb.app" -> "Techcombank Mobile"
    "com.mbmobile" -> "MB Bank"
    "com.vnpay.bidv" -> "BIDV SmartBanking"
    "com.tpb.mb.gprsandroid" -> "TPBank"
    "com.acb.acbmobile" -> "ACB ONE"
    "com.mservice.momotransfer" -> "MoMo"
    "vn.zalopay" -> "ZaloPay"
    else -> pkg
}
