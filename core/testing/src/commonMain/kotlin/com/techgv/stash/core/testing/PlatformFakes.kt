package com.techgv.stash.core.testing

import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.SharedPayload
import com.techgv.stash.core.model.WidgetSnapshot
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.platform.BackgroundJobs
import com.techgv.stash.core.platform.Connectivity
import com.techgv.stash.core.platform.DriveAccess
import com.techgv.stash.core.platform.NotificationScheduler
import com.techgv.stash.core.platform.ScheduledNotification
import com.techgv.stash.core.platform.ShareInbox
import com.techgv.stash.core.platform.WidgetPublisher

/**
 * Queue payloads with [share]; [drain] follows the [ShareInbox] contract: entries go to `save` in order and each is
 * removed only after `save` returns. [dieAfterNextSave] and [shareDuringNextSave] script the awkward moments.
 */
class FakeShareInbox : ShareInbox {
    private val queued = ArrayDeque<SharedPayload>()
    private var dieAfterSave = false
    private var appendDuringSave = emptyList<SharedPayload>()
    var drainCount = 0
        private set

    /** What is still waiting. */
    val waiting: List<SharedPayload> get() = queued.toList()

    fun share(vararg payloads: SharedPayload) {
        queued += payloads
    }

    /**
     * The next drain stops right after `save` returns for an entry, before removing it, as if the app were killed:
     * the entry is delivered again by the following drain.
     */
    fun dieAfterNextSave() {
        dieAfterSave = true
    }

    /** Appends [payloads] while the next `save` runs, as the iOS Share Extension may during a drain. */
    fun shareDuringNextSave(vararg payloads: SharedPayload) {
        appendDuringSave = payloads.toList()
    }

    override suspend fun drain(save: suspend (SharedPayload) -> Unit) {
        drainCount++
        while (queued.isNotEmpty()) {
            val next = queued.first()
            share(*appendDuringSave.toTypedArray()).also { appendDuringSave = emptyList() }
            save(next)
            if (dieAfterSave) {
                dieAfterSave = false
                throw IllegalStateException("process died before the entry was removed")
            }
            queued.removeFirst()
        }
    }
}

class FakeNotificationScheduler : NotificationScheduler {
    /** What is scheduled now: the last applied plan, empty before the first [apply]. */
    var scheduled: List<ScheduledNotification> = emptyList()
        private set
    var applyCount = 0
        private set

    override suspend fun apply(plan: List<ScheduledNotification>) {
        applyCount++
        scheduled = plan
    }
}

class FakeWidgetPublisher : WidgetPublisher {
    val published = mutableListOf<WidgetSnapshot>()

    override suspend fun publish(snapshot: WidgetSnapshot) {
        published += snapshot
    }
}

class FakeBackgroundJobs : BackgroundJobs {
    /** Every call, in order, including repeats; use `.toSet()` for what the OS would hold. */
    val scheduled = mutableListOf<BackgroundJob>()

    /** The backup job the OS would hold now. */
    var backup: BackgroundJob.Backup? = null
        private set

    override fun schedule(job: BackgroundJob) {
        scheduled += job
        if (job is BackgroundJob.Backup) backup = job
    }

    override fun cancelBackup() {
        backup = null
    }
}

/** Set [online] to switch the device's connection, and [unmetered] to put it on Wi-Fi (default: a metered network). */
class FakeConnectivity(var online: Boolean = true, var unmetered: Boolean = false) : Connectivity {
    override fun isOnline(): Boolean = online

    override fun isUnmetered(): Boolean = online && unmetered
}

/**
 * Hands out tokens that name their account: `reader@example.com#1`, `reader@example.com#2`, … [picks] is the account the
 * user picks and agrees with in Google's dialog, null when they leave it.
 */
class FakeDriveAccess(
    var availability: BackupAvailability = BackupAvailability.Available,
    var picks: String? = "reader@example.com",
) : DriveAccess {
    /** Accounts that gave the permission. Take one out to have it lost behind the app's back. */
    val granted = mutableSetOf<String>()

    /** Every time Google's dialog showed, with the account it was for; null for a free choice. */
    val dialogs = mutableListOf<String?>()

    /** Every account [token] was asked for, and every token it was told was refused. */
    val accounts = mutableListOf<String>()
    val rejected = mutableListOf<String>()
    private var tokens = 0

    override suspend fun availability(): BackupAvailability = availability

    override suspend fun request(account: String?): String? {
        if (account != null && account in granted) return next(account)
        dialogs += account
        val picked = picks ?: return null
        granted += picked
        return next(picked)
    }

    override suspend fun token(account: String, rejected: String?): String? {
        accounts += account
        rejected?.let { this.rejected += it }
        return if (account in granted) next(account) else null
    }

    private fun next(account: String) = "$account#${++tokens}"
}
