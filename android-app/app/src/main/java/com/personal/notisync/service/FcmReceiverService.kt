package com.personal.notisync.service

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.core.SyncCoordinator
import com.personal.notisync.model.SyncPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class FcmReceiverService : FirebaseMessagingService() {

    private val fcmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val app = applicationContext as? NotiSyncApp ?: return
        app.prefs.fcmToken = token
        if (app.prefs.isPaired()) {
            fcmScope.launch {
                app.coordinator.registerSelfWithServer()
            }
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val payload = parseDataMap(remoteMessage.data) ?: return
        val app = applicationContext as? NotiSyncApp ?: return

        runBlocking {
            withTimeoutOrNull(8_000L) {
                app.coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_FCM)
            }
        }
    }

    override fun onDestroy() {
        fcmScope.cancel()
        super.onDestroy()
    }

    companion object {
        fun parseDataMap(data: Map<String, String>): SyncPayload? {
            val syncId = data["sync_id"]?.takeIf { it.isNotBlank() } ?: return null
            val sourceDeviceId = data["source_device_id"]?.takeIf { it.isNotBlank() } ?: return null
            val packageName = data["package_name"]?.takeIf { it.isNotBlank() } ?: return null
            val titleEncrypted = data["title_encrypted"] ?: return null
            val bodyEncrypted = data["body_encrypted"] ?: return null
            val timestamp = data["timestamp"]?.toLongOrNull() ?: System.currentTimeMillis()

            return SyncPayload(
                syncId = syncId,
                sourceDeviceId = sourceDeviceId,
                sourceDeviceName = data["source_device_name"].orEmpty(),
                packageName = packageName,
                appName = data["app_name"].orEmpty(),
                titleEncrypted = titleEncrypted,
                bodyEncrypted = bodyEncrypted,
                timestamp = timestamp,
            )
        }
    }
}
