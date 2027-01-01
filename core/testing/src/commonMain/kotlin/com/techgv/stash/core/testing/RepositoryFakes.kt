package com.techgv.stash.core.testing

import com.techgv.stash.core.domain.BackupRepository
import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.Connected
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ReaderRepository
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.domain.RecentSearchRepository
import com.techgv.stash.core.domain.RecentSearches
import com.techgv.stash.core.domain.ReminderRepository
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.domain.ShelfTransfer
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.PlannedNotification
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.RecentSearch
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.model.UserPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/** Set [preferences]' value to change settings. */
class FakeSettingsRepository(initial: UserPreferences = UserPreferences()) : SettingsRepository {
    override val preferences = MutableStateFlow(initial)
}

class FakeRecentSearchRepository(private val clock: Clock = TestClock()) : RecentSearchRepository {
    private val searches = MutableStateFlow<List<RecentSearch>>(emptyList())

    override fun observe(): StateFlow<List<RecentSearch>> = searches

    override suspend fun add(query: String) {
        searches.value = RecentSearches.add(searches.value, query, clock.now())
    }
}

/** Records every command; [result] scripts the reply per command (default: one item changed). */
class RecordingCommandBus(
    var result: (Command) -> DispatchResult = { DispatchResult.Done(affected = 1) },
) : CommandBus {
    val dispatched = mutableListOf<Command>()

    override suspend fun dispatch(command: Command): DispatchResult {
        dispatched += command
        return result(command)
    }
}

/**
 * [results] scripts the answer per item, [default] the rest; [requested] records every [article] call. [saved] holds the
 * copies [savedArticle] finds.
 */
class FakeReaderRepository(var default: ReaderResult = ReaderResult.Unavailable) : ReaderRepository {
    val results = mutableMapOf<ItemId, ReaderResult>()
    val saved = mutableMapOf<ItemId, ReaderArticle>()
    val requested = mutableListOf<ItemId>()

    override suspend fun article(id: ItemId): ReaderResult {
        requested += id
        return results[id] ?: default
    }

    override suspend fun savedArticle(id: ItemId): ReaderArticle? = saved[id]
}

/** [plan] scripts what [replan] returns; [replanCount] counts calls. */
class FakeReminderRepository(var plan: List<PlannedNotification> = emptyList()) : ReminderRepository {
    var replanCount = 0
        private set

    override suspend fun replan(): List<PlannedNotification> {
        replanCount++
        return plan
    }
}

/** Scripts what each function returns; [exportedBy] and [imported] record the calls. */
class FakeShelfTransfer(
    var exported: String = "{}",
    var exportedLinks: Int = 0,
    var checked: ImportCheck = ImportCheck.NotAnExport,
    var result: suspend (ImportContent) -> ImportResult = { ImportResult.Done(imported = it.linkCount, alreadyThere = 0) },
) : ShelfTransfer {
    val exportedBy = mutableListOf<String>()
    val imported = mutableListOf<ImportContent>()

    override suspend fun export(appVersion: String, write: suspend (ByteArray) -> Unit): Int {
        exportedBy += appVersion
        write(exported.encodeToByteArray())
        return exportedLinks
    }

    override suspend fun check(file: PickedFile): ImportCheck = checked

    override suspend fun import(content: ImportContent): ImportResult {
        imported += content
        return result(content)
    }
}

/**
 * Scripts what each function returns. Like the data layer, [connect] and [disconnect] write to [settings]. [calls] records
 * every call; set [failure] to make them throw.
 */
class FakeBackupRepository(private val settings: FakeSettingsRepository = FakeSettingsRepository()) : BackupRepository {
    var availability = BackupAvailability.Available

    /** Set it to what goes on without this screen: a scheduled backup, or a restore the user walked away from. */
    override val work = MutableStateFlow<BackupWork?>(null)
    val calls = mutableListOf<String>()
    var failure: BackupProblem? = null

    /** Runs in the middle of each call; suspend here to look at the screen meanwhile. */
    var during: suspend (call: String) -> Unit = {}

    var account = "reader@example.com"
    var connected: Connected? = Connected(offer = null)
    var result: BackupResult = BackupResult.Done(links = 1)
    var stored: List<StoredBackup> = emptyList()
    var opened: (StoredBackup) -> ImportCheck = { ImportCheck.Unreadable }
    var restored: (ImportContent) -> ImportResult = { ImportResult.Done(imported = it.linkCount, alreadyThere = 0) }

    private suspend fun <T> call(name: String, answer: () -> T): T {
        calls += name
        during(name)
        failure?.let { throw BackupException(it) }
        return answer()
    }

    override suspend fun availability(): BackupAvailability = availability

    override suspend fun connect(): Connected? = call("connect") {
        connected.also { if (it != null) change { backup -> backup.copy(on = true, account = account, lastFailure = null) } }
    }

    override suspend fun disconnect() = call("disconnect") {
        change { it.copy(on = false, account = null, lastSuccess = null, lastFailure = null) }
    }

    override suspend fun backUpNow(): BackupResult = call("backUpNow") { result }

    override suspend fun list(): List<StoredBackup> = call("list") { stored }

    override suspend fun open(backup: StoredBackup): ImportCheck = call("open ${backup.id}") { opened(backup) }

    override suspend fun restore(content: ImportContent): ImportResult = call("restore") { restored(content) }

    private fun change(transform: (BackupPreferences) -> BackupPreferences) {
        settings.preferences.value = settings.preferences.value.let { it.copy(backup = transform(it.backup)) }
    }
}
