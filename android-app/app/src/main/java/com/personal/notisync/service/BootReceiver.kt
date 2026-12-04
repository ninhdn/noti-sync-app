package com.personal.notisync.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.personal.notisync.NotiSyncApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        NotiCatcherService.requestRebindSafe(context)
        OutboxSyncWorker.enqueue(context)

        val app = context.applicationContext as? NotiSyncApp
        if (app?.prefs?.isPaired() == true && app.prefs.syncEnabled) {
            SyncKeepAliveService.startOrUpdate(context)
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
        )
    }
}
