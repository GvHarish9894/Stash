package com.techgv.stash.core.platform

import com.techgv.stash.core.model.ItemId

sealed interface BackgroundJob {
    /**
     * Fetches metadata for one item (Android: one WorkManager job per item, network only, retried with backoff while
     * the data layer answers "retry later"). The data layer counts failed attempts in the database and fails the item
     * after [MAX_ATTEMPTS], whichever platform ran them.
     */
    data class FetchMetadata(val itemId: ItemId) : BackgroundJob {
        companion object {
            const val MAX_ATTEMPTS = 3
        }
    }

    /**
     * Saves the text of the newest unread links for reading offline: one job for all of them, on an unmetered network
     * and with the battery not low (Android). A run also picks up links saved while it runs, so keeping the existing job
     * loses none and a burst of saves does not queue up jobs.
     */
    data object DownloadArticles : BackgroundJob

    /** Daily maintenance: auto-archive and other housekeeping. */
    data object DailyMaintenance : BackgroundJob

    /**
     * Looks once a day whether a backup is due (`BackupPolicy` decides, so a weekly one is only checked for), with the
     * battery not low: on an unmetered network with [wifiOnly], else on any (Android).
     */
    data class Backup(val wifiOnly: Boolean) : BackgroundJob
}

/**
 * Asks the OS to run work later (WorkManager on Android, BGTaskScheduler on iOS).
 *
 * Scheduling a job that is already scheduled KEEPS the existing one (WorkManager `ExistingWorkPolicy.KEEP`): a running
 * fetch is not cancelled and its backoff is not reset. Only [BackgroundJob.Backup] takes over the new network choice, and
 * keeps its time. Neither function throws.
 *
 * iOS has no such jobs: it runs [BackgroundJob.FetchMetadata] and [BackgroundJob.DownloadArticles] at once in the app
 * process, without retry; later attempts come from `StashSync.onForeground()` and the app refresh task
 * ([BackgroundJob.DailyMaintenance]). The data layer enforces the attempt limit, and lets one download run at a time, so
 * a burst of saves still downloads each article once. It has no [BackgroundJob.Backup] yet.
 *
 * Correctness never depends on a job running: the app also does each job's work on foreground, and every job is
 * idempotent.
 */
interface BackgroundJobs {
    fun schedule(job: BackgroundJob)

    /** No [BackgroundJob.Backup] runs any more until it is scheduled again. */
    fun cancelBackup()
}
