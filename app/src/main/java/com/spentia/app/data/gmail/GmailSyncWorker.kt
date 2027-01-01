package com.spentia.app.data.gmail

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.spentia.app.data.local.SpentIADatabase
import java.util.concurrent.TimeUnit

/**
 * GMAIL-01b: periodic Gmail sync — 6 h, `NetworkType.CONNECTED`,
 * unique work (KEEP: one scheduled instance, never duplicates),
 * exponential backoff on transient failures.
 *
 * Scheduling ownership lives in [GmailConnectionManager]: the work is
 * enqueued when CONNECTED is persisted and cancelled on disconnect or
 * revocation — a disconnected state therefore never syncs. A worker
 * already running during a disconnect finishes its current message
 * and aborts at the next boundary: [GmailSync.ensureStillConnected]
 * re-checks the stored connection before every durable write, and the
 * cursor can never advance under an account that lost its grant.
 */
class GmailSyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val connection = GmailConnectionManager(
            context, PlayServicesGmailGateway(),
            WorkManagerGmailSyncScheduler(context)
        )
        val outcome = GmailSync(
            api = RetrofitGmailApi.create(),
            connection = connection,
            store = GmailSyncStore(context),
            capture = GmailCapture(SpentIADatabase.get(context))
        ).run()
        return when (outcome) {
            GmailSync.Outcome.Retry -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        const val WORK_NAME = "gmail-sync"
    }
}

/** Schedules/cancels the unique periodic sync — kept behind an
 *  interface so [GmailConnectionManager] stays unit-testable. */
interface GmailSyncScheduler {
    fun schedule()
    fun cancel()
}

class WorkManagerGmailSyncScheduler(private val context: Context) :
    GmailSyncScheduler {

    override fun schedule() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            GmailSyncWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<GmailSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS
                )
                .build()
        )
    }

    override fun cancel() {
        WorkManager.getInstance(context)
            .cancelUniqueWork(GmailSyncWorker.WORK_NAME)
    }
}
