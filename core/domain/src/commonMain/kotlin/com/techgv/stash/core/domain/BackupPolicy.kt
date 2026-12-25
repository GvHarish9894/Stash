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

/** Whether trying again is of no use before the user did something about it. */
val BackupProblem.isForTheUser: Boolean get() = this == BackupProblem.AccessLost || this == BackupProblem.StorageFull

/**
 * When a scheduled backup runs (it is due, and no [networkProblem] keeps it back), which backups make room for a new one,
 * which one an empty shelf is offered, and when the user hears of a failure.
 */
object BackupPolicy {
    /** How many backups of one installation are kept. */
    const val KEPT = 7

    /** Opening the app again this soon after a failed run does not start another one. */
    val RETRY_AFTER: Duration = 15.minutes

    /** How long one try after the other has to fail before a problem that may pass by itself is mentioned. */
    val TOLD_AFTER: Duration = 3.days

    /**
     * Switched on, the interval has passed and something [changed] since the last backup, which is asked only when the
     * rest says yes. The interval counts local days, not hours: a daily job that runs a few minutes earlier than the day
     * before must still find its backup due. A last backup dated after [now] was made before the clock was set back; its
     * date says nothing, so it holds nothing up.
     */
    suspend fun isDue(backup: BackupPreferences, now: Instant, zone: TimeZone, changed: suspend () -> Boolean): Boolean {
        val interval = backup.frequency.days
        if (!backup.on || interval == null) return false
        val last = backup.lastSuccess?.at
        val passed = last == null || last > now || StreakEngine.dayOf(last, zone).daysUntil(StreakEngine.dayOf(now, zone)) >= interval
        return passed && changed()
    }

    /** What keeps a scheduled backup off the network there is now; null when nothing does. */
    fun networkProblem(backup: BackupPreferences, online: Boolean, unmetered: Boolean): BackupProblem? = when {
        !online -> BackupProblem.Offline
        backup.wifiOnly && !unmetered -> BackupProblem.NoWifi
        else -> null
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

    /**
     * The backup to offer an empty shelf. None when this installation made the newest one: then the links were removed
     * here after it, and since the newer change wins, restoring would bring none of them back.
     */
    fun offer(stored: List<StoredBackup>, installationId: String): StoredBackup? =
        stored.firstOrNull()?.takeIf { it.facts.installationId != installationId }

    /**
     * What to remember after one more failure, [last] being the one remembered since the last success. Not getting as far
     * as the storage says nothing about a problem there, so one that only the user can solve stays.
     */
    fun failureAfter(last: BackupFailure?, problem: BackupProblem, now: Instant): BackupFailure {
        val noNetwork = problem == BackupProblem.Offline || problem == BackupProblem.NoWifi
        return BackupFailure(
            problem = last?.problem?.takeIf { noNetwork && it.isForTheUser } ?: problem,
            since = minOf(last?.since ?: now, now),
            at = now,
        )
    }

    /**
     * What Settings asks the user to look at: at once what only they can solve, anything else when it still failed
     * [TOLD_AFTER] the first time. The time since the last try does not count: nobody knows how one would have ended.
     */
    fun problemToTell(failure: BackupFailure?): BackupProblem? =
        failure?.problem?.takeIf { it.isForTheUser || failure.at - failure.since >= TOLD_AFTER }
}
