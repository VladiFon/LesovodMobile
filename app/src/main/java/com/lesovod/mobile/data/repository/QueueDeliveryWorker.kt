package com.lesovod.mobile.data.repository

import android.content.Context
import androidx.work.*
import com.lesovod.mobile.data.local.QueueBlocked

class QueueDeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val queue = OfflineQueueManager.getInstance(applicationContext)
        return try {
            queue.deliver()
            if (queue.pending.value.isEmpty()) Result.success() else Result.retry()
        } catch (_: QueueBlocked) {
            OfflineQueueManager.blocked.value = true
            Result.failure()
        }
    }

    companion object {
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<QueueDeliveryWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("reports-v1", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
