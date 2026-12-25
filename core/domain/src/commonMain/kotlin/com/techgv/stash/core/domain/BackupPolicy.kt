package com.techgv.stash.core.domain

import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.StoredBackup
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

enum class BackupDue {
    Yes,

    /** Due, but the user's network choice does not allow the connection there is. */
    NoNetwork,
    No,
}

/** When a scheduled backup runs, which backups make room for a new one, and when the user hears of a failure. */
object BackupPolicy {
    /** How many backups of one installation are kept. */
    const val KEPT = 7

    /** Opening the app again this soon after a failed run does not start another one. */
    val RETRY_AFTER: Duration = 15.minutes

    /** How long failures that may pass by themselves stay unmentioned. */
    val TOLD_AFTER: Duration = 3.days

    /**
     * Counts local days, not hours: a daily job that runs a few minutes earlier than the day before must still find its
     * backup due. A last backup dated after [now] was made before the clock was set back; its date says nothing, so it
     * holds nothing up. [changed] is asked last: whether the shelf holds anything the last backup does not.
     */
    inline fun due(
        backup: BackupPreferences,
        online: Boolean,
        unmetered: Boolean,
        now: Instant,
        zone: TimeZone,
        changed: () -> Boolean,
    ): BackupDue {
        val interval = backup.frequency.days
        if (!backup.on || interval == null) return BackupDue.No
        val last = backup.lastSuccess?.at
        if (last != null && last <= now && StreakEngine.dayOf(last, zone).daysUntil(StreakEngine.dayOf(now, zone)) < interval) return BackupDue.No
        if (!changed()) return BackupDue.No
        return if (if (backup.wifiOnly) unmetered else online) BackupDue.Yes else BackupDue.NoNetwork
    }

    fun justFailed(failure: BackupFailure?, now: Instant): Boolean =
        failure != null && now - failure.at in Duration.ZERO..<RETRY_AFTER

    /**
     * What to delete once a new backup is stored: this installation's own beyond the newest [KEPT], the new one counted.
     * Backups of other installations always stay: this one may be a new phone that holds next to nothing yet. [stored]
     * is newest first and was listed before the new one.
     */
    fun expired(stored: List<StoredBackup>, installationId: String): List<StoredBackup> =
        stored.filter { it.facts.installationId == installationId }.drop(KEPT - 1)

    /** What Settings asks the user to look at: at once what only they can solve, anything else after [TOLD_AFTER]. */
    fun problemToTell(failure: BackupFailure?, now: Instant): BackupProblem? = failure?.problem?.takeIf {
        it == BackupProblem.AccessLost || it == BackupProblem.StorageFull || now - failure.since >= TOLD_AFTER
    }
}
