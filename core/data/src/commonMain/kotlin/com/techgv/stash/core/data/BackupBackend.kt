package com.techgv.stash.core.data

import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.network.DriveFiles
import com.techgv.stash.core.platform.DriveAccess
import io.ktor.client.HttpClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The user's own cloud storage, where [BackupEngine] keeps backups. Whatever fails throws a [BackupException]. */
internal interface BackupBackend {
    suspend fun availability(): BackupAvailability

    /**
     * Makes sure of the permission of [account], or lets the user pick one when it is null. Returns the name of the account
     * that agreed, or null when none did. Once one agreed it runs to the end even if the caller is cancelled.
     */
    suspend fun connect(account: String?): String?

    /** Every backup, the last stored first by the storage's own clock: the device's may have been wrong. */
    suspend fun list(): List<StoredBackup>

    /** Stores the [size] bytes of [content]. They show in [list] only once all of them have arrived. */
    suspend fun upload(facts: BackupFacts, content: PickedFile, size: Long)

    suspend fun download(id: String, write: suspend (ByteArray) -> Unit)

    suspend fun delete(id: String)
}

/** Google Drive's folder for this app, which its owner cannot see and no other app can open. */
internal class DriveBackend(
    private val client: HttpClient,
    private val access: DriveAccess,
    private val settings: SettingsRepository,
) : BackupBackend {
    private val files = DriveFiles(client) { rejected -> account()?.let { access.token(it, rejected) } }

    private suspend fun account(): String? = settings.preferences.first().backup.account

    override suspend fun availability(): BackupAvailability = access.availability()

    override suspend fun connect(account: String?): String? {
        val token = access.request(account) ?: return null
        // The account's name, which later tokens are asked for with, comes from Drive: this first one asks for it.
        return withContext(NonCancellable) { DriveFiles(client) { rejected -> token.takeIf { rejected == null } }.email() }
    }

    override suspend fun list(): List<StoredBackup> = files.list()

    override suspend fun upload(facts: BackupFacts, content: PickedFile, size: Long) = files.upload(facts, content, size)

    override suspend fun download(id: String, write: suspend (ByteArray) -> Unit) = files.download(id, write)

    override suspend fun delete(id: String) = files.delete(id)
}
