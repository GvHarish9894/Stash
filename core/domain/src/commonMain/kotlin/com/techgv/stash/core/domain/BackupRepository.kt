package com.techgv.stash.core.domain

import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.StoredBackup
import kotlinx.coroutines.flow.StateFlow

/**
 * Backups of the shelf in the user's own cloud storage. A backup is a [ShelfTransfer] export, and restoring one is that
 * import. The user's choices and what the last runs did are `UserPreferences.backup`; the choices change through
 * [Command.ChangeSetting]. Every function that reaches the storage throws [BackupException] and nothing else.
 */
interface BackupRepository {
    suspend fun availability(): BackupAvailability

    /** True while a backup runs, also one that the schedule started. */
    val running: StateFlow<Boolean>

    /**
     * Lets the user pick an account and agree, if they still have to, and switches the backup on. Null when they did not
     * agree; the backup then stays off, as it does after an exception.
     */
    suspend fun connect(): Connected?

    /** Switches the backup off, stops its schedule and gives the permission back. The backups stay in the storage. */
    suspend fun disconnect()

    /** Backs up whatever the interval and the network choice say. Runs to the end even if the caller is cancelled. */
    suspend fun backUpNow(): BackupResult

    /** Every backup in the storage, newest first, whichever installation made it. */
    suspend fun list(): List<StoredBackup>

    /** Downloads [backup] and checks it: ready, from a newer version of Stash, or unreadable. */
    suspend fun open(backup: StoredBackup): ImportCheck

    /** [ShelfTransfer.import] of what [open] found. No backup starts meanwhile. */
    suspend fun restore(content: ImportContent): ImportResult
}

/** [offer]: the shelf is empty and this is the newest backup, so ask whether to restore it. */
data class Connected(val offer: StoredBackup?)

sealed interface BackupResult {
    data class Done(val links: Int) : BackupResult

    /** The last backup holds everything there is. */
    data object UpToDate : BackupResult

    /** An empty shelf is never backed up. */
    data object EmptyShelf : BackupResult
}
