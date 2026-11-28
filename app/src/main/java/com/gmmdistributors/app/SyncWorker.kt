package com.gmmdistributors.app

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.gmmdistributors.app.api.Repo
import java.util.concurrent.TimeUnit

/**
 * The ONLY background job in the app, and it exists only while a customer's order is waiting on the phone
 * (made without internet or while the GMM server was down). Android runs it when a network appears, even if the
 * app is closed, so the order reaches GMM without the farmer reopening the app. Nothing else runs in the
 * background: no catalogue download, no photo download, no polling.
 *
 * Battery: zero when no order is waiting. When one is: a few small requests, spaced out (10 min, 20 min, 40 min…),
 * at most [MAX_TRIES] times; after that the order simply waits for the next app open.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = Repo(applicationContext)
        val lang = Prefs(applicationContext).language
        val r = repo.flushPending(lang)
        return when {
            r.stillWaiting == 0 -> Result.success()
            runAttemptCount + 1 >= MAX_TRIES -> Result.success()  // stop trying in the background; app open will send it
            else -> Result.retry()
        }
    }

    companion object {
        private const val NAME = "gmm-send-pending-orders"
        private const val MAX_TRIES = 5

        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .build()
            // KEEP: a job already waiting for the network is not restarted (no extra wake-ups).
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
