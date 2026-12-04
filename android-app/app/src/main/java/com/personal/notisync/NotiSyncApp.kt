package com.personal.notisync

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.personal.notisync.core.AndroidNotificationDisplayer
import com.personal.notisync.core.SyncCoordinator
import com.personal.notisync.data.AppDatabase
import com.personal.notisync.data.PrefsManager
import com.personal.notisync.network.SyncApiClient
import com.personal.notisync.network.SyncWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class NotiSyncApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val prefs: PrefsManager by lazy { PrefsManager(this) }
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val apiClient: SyncApiClient by lazy { SyncApiClient() }
    val displayer: AndroidNotificationDisplayer by lazy { AndroidNotificationDisplayer(this) }

    val coordinator: SyncCoordinator by lazy {
        SyncCoordinator(
            prefs = prefs,
            dao = database.syncDao(),
            apiClient = apiClient,
            displayer = displayer,
            ownPackageName = packageName,
        )
    }

    val webSocketClient: SyncWebSocketClient by lazy {
        SyncWebSocketClient(
            pingIntervalSeconds = if (prefs.isChinaRomMode) 20L else 25L,
            onPayloadReceived = { payload ->
                coordinator.onRemotePayloadReceived(payload, SyncCoordinator.CHANNEL_WS)
            },
            onConnected = {
                coordinator.flushOutbox()
                delay(350L)
                coordinator.pullPendingAndAck()
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        displayer.ensureChannelsCreated()
        refreshFcmTokenIfAvailable()
    }

    fun refreshFcmTokenIfAvailable() {
        runCatching {
            if (FirebaseApp.getApps(this).isEmpty()) {
                return
            }
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                if (!token.isNullOrBlank()) {
                    prefs.fcmToken = token
                    if (prefs.isPaired()) {
                        appScope.launch {
                            coordinator.registerSelfWithServer()
                        }
                    }
                }
            }
        }
    }

    fun isFirebaseConfigured(): Boolean {
        return runCatching { FirebaseApp.getApps(this).isNotEmpty() }.getOrDefault(false)
    }
}
