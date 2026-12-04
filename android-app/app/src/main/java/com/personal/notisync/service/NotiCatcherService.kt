package com.personal.notisync.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.personal.notisync.NotiSyncApp
import com.personal.notisync.core.NotificationFilter
import com.personal.notisync.core.OutboundOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class NotiCatcherService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isListenerConnected.value = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isListenerConnected.value = false
        requestRebindSafe(applicationContext)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Fast synchronous anti-loop check before touching DB or coroutines
        if (sbn.packageName == packageName) return
        val extras = sbn.notification?.extras
        if (extras?.getBoolean(NotificationFilter.EXTRA_IS_SYNCED_NOTIFICATION, false) == true) {
            return
        }

        val candidate = NotificationFilter.extractCandidate(applicationContext, sbn) ?: return
        val app = applicationContext as? NotiSyncApp ?: return

        serviceScope.launch {
            val outcome = app.coordinator.onLocalNotificationCaptured(candidate)
            if (outcome is OutboundOutcome.QueuedOffline) {
                OutboxSyncWorker.enqueue(applicationContext)
            }
        }
    }

    override fun onDestroy() {
        _isListenerConnected.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private val _isListenerConnected = MutableStateFlow(false)
        val isListenerConnected: StateFlow<Boolean> = _isListenerConnected.asStateFlow()

        fun isNotificationListenerEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            val expected = ComponentName(context, NotiCatcherService::class.java).flattenToString()
            return flat.split(":").any { it.equals(expected, ignoreCase = true) }
        }

        fun requestRebindSafe(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    requestRebind(ComponentName(context, NotiCatcherService::class.java))
                }
            }
        }
    }
}
