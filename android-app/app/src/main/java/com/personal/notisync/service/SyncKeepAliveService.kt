package com.personal.notisync.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.R
import com.personal.notisync.core.AndroidNotificationDisplayer
import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SyncKeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectJob: Job? = null
    private var rebindMonitorJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundSafe()
        registerNetworkCallback()
        startListenerWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            connectJob?.cancel()
            (applicationContext as? NotiSyncApp)?.webSocketClient?.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafe()
        connectIfReady()
        return START_STICKY
    }

    private fun startForegroundSafe() {
        val app = applicationContext as? NotiSyncApp
        app?.displayer?.ensureChannelsCreated()

        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val modeLabel = if (app?.prefs?.isChinaRomMode == true) {
            "Chế độ ROM Nội địa (WebSocket Keep-Alive)"
        } else {
            "Đang đồng bộ thời gian thực (WS + FCM)"
        }

        val notification = NotificationCompat.Builder(
            this,
            AndroidNotificationDisplayer.CHANNEL_KEEPALIVE,
        )
            .setSmallIcon(R.drawable.ic_noti_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(modeLabel)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pendingIntent)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

        runCatching {
            ServiceCompat.startForeground(
                this,
                AndroidNotificationDisplayer.KEEPALIVE_NOTIFICATION_ID,
                notification,
                fgsType,
            )
        }
    }

    private fun connectIfReady() {
        val app = applicationContext as? NotiSyncApp ?: return
        val prefs = app.prefs
        if (!prefs.isPaired() || !prefs.syncEnabled) {
            connectJob?.cancel()
            app.webSocketClient.stop()
            return
        }

        val authToken = AesCipher.deriveRoomAuthToken(prefs.roomId, prefs.aesKeyBase64)
        val pingSec = if (prefs.isChinaRomMode) 20L else 25L
        connectJob?.cancel()
        connectJob = serviceScope.launch {
            app.coordinator.registerSelfWithServer()
            app.webSocketClient.start(
                serverUrl = prefs.serverUrl,
                roomId = prefs.roomId,
                authToken = authToken,
                deviceId = prefs.deviceId,
                sinceProvider = { 0L },
                pingIntervalSeconds = pingSec,
            )
        }
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val app = applicationContext as? NotiSyncApp ?: return
                if (!app.prefs.isPaired() || !app.prefs.syncEnabled) return
                serviceScope.launch {
                    app.coordinator.registerSelfWithServer()
                    app.coordinator.flushOutbox()
                    app.coordinator.pullPendingAndAck()
                    app.webSocketClient.reconnectNow()
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun startListenerWatchdog() {
        rebindMonitorJob?.cancel()
        rebindMonitorJob = serviceScope.launch {
            while (isActive) {
                delay(60_000L)
                if (NotiCatcherService.isNotificationListenerEnabled(applicationContext) &&
                    !NotiCatcherService.isListenerConnected.value
                ) {
                    NotiCatcherService.requestRebindSafe(applicationContext)
                }
            }
        }
    }

    override fun onDestroy() {
        rebindMonitorJob?.cancel()
        networkCallback?.let { cb ->
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        (applicationContext as? NotiSyncApp)?.webSocketClient?.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.personal.notisync.action.START"
        const val ACTION_STOP = "com.personal.notisync.action.STOP"

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, SyncKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncKeepAliveService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
