package com.techgv.stash.background

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.platform.BackgroundJobs
import java.util.concurrent.TimeUnit

/**
 * WorkManager: one unique job per item for metadata, one for all article downloads and one daily job for maintenance;
 * each KEEPs a pending one. The daily backup check UPDATEs its own, so a changed network choice applies to the next run.
 */
class WorkManagerBackgroundJobs(private val context: Context) : BackgroundJobs {
    override fun schedule(job: BackgroundJob) {
        try {
            val work = WorkManager.getInstance(context)
            when (job) {
                is BackgroundJob.FetchMetadata -> work.enqueueUniqueWork(
                    fetchWorkName(job.itemId.value),
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<FetchMetadataWorker>()
                        .setInputData(workDataOf(FetchMetadataWorker.KEY_ITEM_ID to job.itemId.value))
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                        .build(),
                )
                BackgroundJob.DownloadArticles -> work.enqueueUniqueWork(
                    DOWNLOAD_ARTICLES,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<DownloadArticlesWorker>()
                        .setConstraints(
                            Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build(),
                        )
                        .build(),
                )
                BackgroundJob.DailyMaintenance -> work.enqueueUniquePeriodicWork(
                    DAILY_MAINTENANCE,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<DailyMaintenanceWorker>(1, TimeUnit.DAYS).build(),
                )
                is BackgroundJob.Backup -> work.enqueueUniquePeriodicWork(
                    BACKUP,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<BackupWorker>(1, TimeUnit.DAYS)
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(if (job.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                                .setRequiresBatteryNotLow(true)
                                .build(),
                        )
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKUP_BACKOFF_MINUTES, TimeUnit.MINUTES)
                        .build(),
                )
            }
        } catch (e: RuntimeException) {
            // Never throws: catch-up on the next foreground does the job's work anyway.
        }
    }

    override fun cancelBackup() {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(BACKUP)
        } catch (e: RuntimeException) {
            // Never throws: a job that still runs finds the backup switched off.
        }
    }

    companion object {
        const val DAILY_MAINTENANCE = "daily-maintenance"
        const val DOWNLOAD_ARTICLES = "download-articles"
        const val BACKUP = "backup"
        const val BACKOFF_SECONDS = 30L

        /** Each try writes the whole shelf out again, so they start further apart than a metadata fetch. */
        const val BACKUP_BACKOFF_MINUTES = 15L

        fun fetchWorkName(itemId: String) = "fetch-metadata-$itemId"
    }
}
