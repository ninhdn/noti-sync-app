package com.personal.notisync.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.personal.notisync.NotiSyncApp

class OutboxSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? NotiSyncApp ?: return Result.success()
        if (!app.prefs.isPaired()) return Result.success()

        val flushed = runCatching { app.coordinator.flushOutbox() }.getOrElse { -1 }
        runCatching { app.coordinator.pullPendingAndAck() }
        val remaining = runCatching { app.database.syncDao().getOutboxCount() }.getOrDefault(0)

        return if ((flushed < 0 || remaining > 0) && runAttemptCount < 10) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val WORK_NAME = "notisync_outbox_flush"

        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<OutboxSyncWorker>()
                .setConstraints(constraints)
                .build()

            runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }
    }
}
