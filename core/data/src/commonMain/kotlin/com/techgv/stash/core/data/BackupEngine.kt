package com.techgv.stash.core.data

import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.domain.BackupPolicy
import com.techgv.stash.core.domain.BackupRepository
import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.Connected
import com.techgv.stash.core.domain.IdGenerator
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.ShelfTransfer
import com.techgv.stash.core.domain.ZoneProvider
import com.techgv.stash.core.domain.isForTheUser
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.platform.Connectivity
import com.techgv.stash.core.platform.DeviceInfo
import com.techgv.stash.core.preferences.SettingsStore
import com.techgv.stash.core.preferences.toExport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import okio.Source
import okio.buffer
import okio.gzip
import okio.use
import kotlin.time.Clock

/**
 * Backs the shelf up into the user's own storage, on a schedule and by hand, and brings backups back. A backup is the
 * gzipped file of [StashShelfTransfer.export]; restoring one is that class's import, so it merges and never wipes.
 *
 * The user may have no other copy, so a good backup must survive whatever happens here:
 * - An empty shelf is never backed up. A fresh install would otherwise replace what it should be restored from.
 * - Backups are deleted only after a new one is stored, and only as [BackupPolicy.expired] says.
 * - A failure is written down for Settings and changes nothing else.
 */
internal class BackupEngine(
    private val backend: BackupBackend,
    private val transfer: Lazy<ShelfTransfer>,
    private val database: StashDatabase,
    private val settings: SettingsStore,
    private val effects: SideEffects,
    private val connectivity: Connectivity,
    private val device: DeviceInfo,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val zones: ZoneProvider,
    /** Holds a backup on its way out or in, so that none is in memory whole. */
    private val directory: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY,
) : BackupRepository {
    private val items = database.savedItemDao()
    private val files = FileSystem.SYSTEM
    private val outgoing = directory / "stash-backup.json.gz"
    private val incoming = directory / "stash-restore.json.gz"

    // One thing at a time: they share the storage, the account and the two files.
    private val turn = Mutex()
    private val current = MutableStateFlow<BackupWork?>(null)
    override val work: StateFlow<BackupWork?> = current

    /** What [open] found last, whose file is still there for [restore]. */
    private var opened: ImportContent? = null

    override suspend fun availability(): BackupAvailability = backend.availability()

    override suspend fun connect(): Connected? = taking(BackupWork.Connecting) {
        val before = settings.preferences.first().backup
        // One that lost its access is not asked for again: it may have left the device, or the user wants another.
        val known = before.account.takeIf { before.lastFailure?.problem != BackupProblem.AccessLost }
        val account = backend.connect(known) ?: return@taking null
        // The user agreed. Leaving Settings now does not take that back.
        withContext(NonCancellable) {
            // Every request from here on needs the account. What was backed up before counts only for the one it went to.
            change { it.copy(account = account, lastSuccess = it.lastSuccess.takeIf { _ -> it.account == account }, lastFailure = null) }
            val stored = try {
                backend.list()
            } catch (e: Exception) {
                // Not connected after all: Settings goes by the account, also while the backup is off.
                change { it.copy(account = before.account, lastSuccess = before.lastSuccess, lastFailure = before.lastFailure) }
                throw e
            }
            val installation = installationId()
            val gone = stored.none { it.facts.installationId == installation }
            effects.startBackups(change { it.copy(on = true, lastSuccess = it.lastSuccess.takeIf { !gone }) })
            Connected(offer = BackupPolicy.offer(stored, installation).takeIf { !items.hasItems() })
        }
    }

    override suspend fun disconnect() = withContext(NonCancellable) {
        taking(BackupWork.Disconnecting) {
            effects.scheduleBackup(change { it.copy(on = false, account = null, lastSuccess = null, lastFailure = null) })
        }
    }

    override suspend fun backUpNow(): BackupResult =
        withContext(NonCancellable) { asking { turn.withLock { backUp(byHand = true) } } }

    /**
     * For the schedule: backs up if one is due and the network is one the user allows. Waits for what is going on, which
     * may fail, or change what there is to back up. False when it failed in a way that may pass by itself: try again
     * later. Unlike [backUpNow] it stops when the caller is cancelled, because the job is when it loses its network.
     */
    suspend fun backUpIfDue(): Boolean = turn.withLock {
        val backup = settings.preferences.first().backup
        if (!BackupPolicy.isDue(backup, clock.now(), zones.zone()) { items.hasItems() && stamp() != backup.lastSuccess?.stamp }) {
            // Nothing waits to be backed up, so an earlier failure left nothing undone.
            if (backup.lastFailure?.problem?.isForTheUser == false) change { it.copy(lastFailure = null) }
            return true
        }
        networkProblem(backup)?.let {
            failed(it)
            return false
        }
        try {
            asking { backUp(byHand = false) }
            true
        } catch (e: BackupException) {
            e.problem.isForTheUser
        }
    }

    /** For every opening of the app: [backUpIfDue], but not right after a run that failed. */
    suspend fun catchUp() {
        if (!BackupPolicy.justFailed(settings.preferences.first().backup.lastFailure, clock.now())) backUpIfDue()
    }

    /** Call with the [turn]. */
    private suspend fun backUp(byHand: Boolean): BackupResult {
        if (!items.hasItems()) return BackupResult.EmptyShelf
        current.value = BackupWork.BackingUp
        try {
            val backup = settings.preferences.first().backup
            val installation = installationId()
            // Asked first, so that a lost permission or connection shows before the whole shelf is written out.
            val stored = backend.list()
            // Taken before the export: a change made meanwhile is news to the next run.
            val stamp = stamp()
            if (stamp == backup.lastSuccess?.stamp && stored.any { it.facts.installationId == installation }) {
                change { it.copy(lastFailure = null) }
                return BackupResult.UpToDate
            }
            val at = clock.now()
            val links = files.sink(outgoing).gzip().buffer().use { file -> transfer.value.export(device.appVersion) { file.write(it) } }
            // The last link can have gone since the check above.
            if (links == 0) return BackupResult.EmptyShelf
            val size = checkNotNull(files.metadata(outgoing).size)
            // Writing out a large shelf takes a while, and Wi-Fi can end meanwhile.
            if (!byHand) networkProblem(backup)?.let { throw BackupException(it) }
            backend.upload(BackupFacts(installation, device.name, links, at, StashExportFormat.VERSION), Contents { files.source(outgoing) }, size)
            withContext(NonCancellable) { change { it.copy(lastSuccess = BackupSuccess(at, links, size, stamp), lastFailure = null) } }
            // What this leaves behind, the next run deletes.
            for (old in BackupPolicy.expired(stored, installation)) isolated { backend.delete(old.id) }
            return BackupResult.Done(links)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failed((e as? BackupException)?.problem ?: BackupProblem.Other)
            throw e
        } finally {
            files.delete(outgoing)
            current.value = null
        }
    }

    override suspend fun list(): List<StoredBackup> = taking(BackupWork.Listing) { backend.list() }

    override suspend fun open(backup: StoredBackup): ImportCheck = taking(BackupWork.Opening) {
        if (backup.facts.formatVersion > StashExportFormat.VERSION) return@taking ImportCheck.NewerVersion
        opened = null
        try {
            files.sink(incoming).buffer().use { file -> backend.download(backup.id) { file.write(it) } }
            val check = transfer.value.check(Contents { files.source(incoming).gzip() })
            // What is no Stash export was searched for links like another app's file: here it is a damaged backup.
            opened = (check as? ImportCheck.Ready)?.content?.takeIf { it.source == ImportSource.Stash }
            if (opened != null || check == ImportCheck.NewerVersion) check else ImportCheck.Unreadable
        } finally {
            // What the import is to read stays until [restore] has read it, or the next one takes its place.
            if (opened == null) files.delete(incoming)
        }
    }

    override suspend fun restore(content: ImportContent): ImportResult = taking(BackupWork.Restoring) {
        // Another backup was opened since, and its file has taken the place of this one's.
        if (content !== opened) return@taking ImportResult.Failed
        try {
            transfer.value.import(content)
        } finally {
            opened = null
            files.delete(incoming)
        }
    }

    /**
     * Differs whenever a backup would hold other links, another streak or other settings. A recent search does not count:
     * each new backup costs the oldest one.
     */
    private suspend fun stamp(): String {
        val exported = settings.preferences.first().toExport()
        val shelf = database.readTransaction { listOf(items.changeStamp(), database.streakDayDao().all()) }
        return "$shelf $exported".encodeUtf8().sha256().hex()
    }

    /**
     * The stored random id mixed with the device: some manufacturers copy an app's data to a new phone, and the two must
     * not delete each other's backups.
     */
    private suspend fun installationId(): String {
        val made = change { if (it.installationId == null) it.copy(installationId = ids.next()) else it }.installationId
        return "$made ${device.id}".encodeUtf8().sha256().hex().take(INSTALLATION_ID_LENGTH)
    }

    private fun networkProblem(backup: BackupPreferences): BackupProblem? =
        BackupPolicy.networkProblem(backup, connectivity.isOnline(), connectivity.isUnmetered())

    private suspend fun failed(problem: BackupProblem) {
        change { it.copy(lastFailure = BackupPolicy.failureAfter(it.lastFailure, problem, clock.now())) }
    }

    private suspend fun change(transform: (BackupPreferences) -> BackupPreferences): BackupPreferences =
        settings.update { it.copy(backup = transform(it.backup)) }.backup

    /** [asking] once everything else is over, with [work] shown meanwhile. */
    private suspend fun <T> taking(work: BackupWork, block: suspend () -> T): T = asking {
        turn.withLock {
            current.value = work
            try {
                block()
            } finally {
                current.value = null
            }
        }
    }

    /**
     * Runs [block], which may read and write files, off the main thread. Whatever fails comes out as a [BackupException],
     * and a lost permission is written down whoever met it: Settings then offers to connect again.
     */
    private suspend fun <T> asking(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = e as? BackupException ?: BackupException(BackupProblem.Other, e)
            if (failure.problem == BackupProblem.AccessLost) failed(BackupProblem.AccessLost)
            throw failure
        }
    }

    /** Reads what [open] gives, from its start each time. */
    private class Contents(private val open: () -> Source) : PickedFile {
        override val name: String? = null

        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) = open().buffer().use { source ->
            val piece = ByteArray(PIECE)
            while (true) {
                val count = withContext(Dispatchers.IO) { source.read(piece) }
                if (count < 0) break
                onBytes(piece.copyOf(count))
            }
        }
    }

    private companion object {
        const val PIECE = 64 * 1024

        /** 128 bits in hexadecimal. */
        const val INSTALLATION_ID_LENGTH = 32
    }
}
