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

    /**
     * What is going on, whoever asked for it: also the schedule, and a screen the user has left meanwhile. Null when
     * nothing is. Only one thing goes on at a time; the functions below wait for it.
     */
    val work: StateFlow<BackupWork?>

    /**
     * Switches the backup on. Without a connected account, or when its access was lost, the user picks one and agrees; null
     * when they did not. The backup then stays off, as it does after an exception. Once they agreed it runs to the end even
     * if the caller is cancelled.
     */
    suspend fun connect(): Connected?

    /**
     * Switches the backup off, stops its schedule and forgets the account, even if the caller is cancelled. The backups
     * stay in the storage, and so does the permission: giving it back may delete them.
     */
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

enum class BackupWork { Connecting, BackingUp, Listing, Opening, Restoring, Disconnecting }

/** [offer]: the shelf is empty and another installation made this newest backup, so ask whether to restore it. */
data class Connected(val offer: StoredBackup?)

sealed interface BackupResult {
    data class Done(val links: Int) : BackupResult

    /** The last backup holds everything there is. */
    data object UpToDate : BackupResult

    /** An empty shelf is never backed up. */
    data object EmptyShelf : BackupResult
}
