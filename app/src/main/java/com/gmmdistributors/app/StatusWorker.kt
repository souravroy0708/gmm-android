package com.gmmdistributors.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * Order-status notification helpers.
 *
 * This used to be a job that woke up every 6 hours to poll the server. It is switched off to save battery and data:
 * order updates now come from Firebase push (sent by the server, delivered by Google Play services, which the
 * phone runs anyway) and are refreshed whenever the app is opened. [cancel] removes the old job from phones that
 * installed an earlier version. doWork() does nothing in case Android still runs a queued copy once.
 */
class StatusWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = Result.success()

    companion object {
        const val CHANNEL = "orders"
        const val EXTRA_ORDER = "open_order_no"
        private const val NAME = "gmm-order-status"

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Order updates · অর্ডারের খবর", NotificationManager.IMPORTANCE_DEFAULT))
            }
        }

        /** Removes the old 6-hourly background job (installed by app versions before 1.0.x). */
        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(NAME)
        }
    }
}
