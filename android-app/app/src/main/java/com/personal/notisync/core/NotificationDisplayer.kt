package com.personal.notisync.core

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.personal.notisync.R
import com.personal.notisync.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger

interface SyncedNotificationDisplayer {
    fun showSyncedNotification(
        syncId: String,
        peerDeviceName: String,
        appName: String,
        title: String,
        body: String,
        wakeScreen: Boolean,
    ): Int

    fun cancelNotification(notificationId: Int)
}

class AndroidNotificationDisplayer(
    private val context: Context,
) : SyncedNotificationDisplayer {

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val nextId = AtomicInteger(2000)

    init {
        ensureChannelsCreated()
    }

    fun ensureChannelsCreated() {
        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            context.getString(R.string.channel_incoming_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_incoming_desc)
            enableLights(true)
            enableVibration(true)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }

        val keepAliveChannel = NotificationChannel(
            CHANNEL_KEEPALIVE,
            context.getString(R.string.channel_keepalive_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = context.getString(R.string.channel_keepalive_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }

        notificationManager.createNotificationChannel(incomingChannel)
        notificationManager.createNotificationChannel(keepAliveChannel)
    }

    @SuppressLint("MissingPermission")
    override fun showSyncedNotification(
        syncId: String,
        peerDeviceName: String,
        appName: String,
        title: String,
        body: String,
        wakeScreen: Boolean,
    ): Int {
        ensureChannelsCreated()
        val notificationId = (syncId.hashCode() and 0x0FFFFFFF).let {
            if (it < 1000) nextId.incrementAndGet() else it
        }

        val peerLabel = peerDeviceName.ifBlank { "Máy kia" }
        val appLabel = appName.ifBlank { "Thông báo" }
        val formattedTitle = if (title.isNotBlank()) {
            "[Từ $peerLabel - $appLabel] $title"
        } else {
            "[Từ $peerLabel - $appLabel]"
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val antiLoopExtras = Bundle().apply {
            putBoolean(NotificationFilter.EXTRA_IS_SYNCED_NOTIFICATION, true)
            putString(NotificationFilter.EXTRA_SYNC_ID, syncId)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_INCOMING)
            .setSmallIcon(R.drawable.ic_noti_sync)
            .setContentTitle(formattedTitle)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(contentPendingIntent)
            .addExtras(antiLoopExtras)
            .build()

        val canPost = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (canPost) {
            runCatching {
                notificationManager.notify(notificationId, notification)
            }
        }

        if (wakeScreen) {
            wakeScreenBriefly()
        }

        return notificationId
    }

    override fun cancelNotification(notificationId: Int) {
        runCatching {
            notificationManager.cancel(notificationId)
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly() {
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isInteractive) {
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "notisync:WakeOnSyncedNotification",
                )
                wl.acquire(3000L)
            }
        }
    }

    companion object {
        const val CHANNEL_INCOMING = "notisync_incoming"
        const val CHANNEL_KEEPALIVE = "notisync_keepalive"
        const val KEEPALIVE_NOTIFICATION_ID = 1001
    }
}
