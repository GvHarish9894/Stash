package com.techgv.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.techgv.stash.core.designsystem.presentation.UiText
import com.techgv.stash.core.designsystem.presentation.grouped
import com.techgv.stash.core.designsystem.presentation.plural
import com.techgv.stash.core.designsystem.presentation.relativeTime
import com.techgv.stash.core.designsystem.presentation.text
import com.techgv.stash.core.domain.BackupPolicy
import com.techgv.stash.core.domain.BackupRepository
import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.domain.StreakEngine
import com.techgv.stash.core.domain.ZoneProvider
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.settings_save_failed
import com.techgv.stash.core.resources.toast_backup_access
import com.techgv.stash.core.resources.toast_backup_connect_failed
import com.techgv.stash.core.resources.toast_backup_damaged
import com.techgv.stash.core.resources.toast_backup_declined
import com.techgv.stash.core.resources.toast_backup_disconnected
import com.techgv.stash.core.resources.toast_backup_done
import com.techgv.stash.core.resources.toast_backup_empty
import com.techgv.stash.core.resources.toast_backup_failed
import com.techgv.stash.core.resources.toast_backup_full
import com.techgv.stash.core.resources.toast_backup_missing
import com.techgv.stash.core.resources.toast_backup_offline
import com.techgv.stash.core.resources.toast_backup_up_to_date
import com.techgv.stash.core.resources.toast_import_newer
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/** The backup rows of Settings. The choices and the last results are stored preferences; the rest is this screen's. */
class BackupViewModel(
    private val backups: BackupRepository,
    settings: SettingsRepository,
    private val bus: CommandBus,
    private val clock: Clock,
    private val zones: ZoneProvider,
) : ViewModel() {
    private val ui = MutableStateFlow(BackupState())
    private var toastJob: Job? = null

    /** What [BackupState.restoreConfirm] asks about. */
    private var checked: ImportContent? = null

    val state: StateFlow<BackupState> = combine(settings.preferences, backups.work, ui) { prefs, work, ui ->
        ui.copy(
            prefs = prefs.backup,
            lastBackup = prefs.backup.lastSuccess?.let { relativeTime(it.at, clock.now(), zones.zone()) },
            problem = BackupPolicy.problemToTell(prefs.backup.lastFailure),
            work = ui.work ?: work,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupState())

    init {
        viewModelScope.launch {
            val availability = backups.availability()
            ui.update { it.copy(availability = availability) }
        }
    }

    fun onIntent(intent: BackupIntent) {
        viewModelScope.launch { handle(intent) }
    }

    private suspend fun handle(intent: BackupIntent) {
        when (intent) {
            is BackupIntent.Switch -> if (intent.on) connect() else switchOff()
            BackupIntent.Reconnect -> connect()
            BackupIntent.BackUpNow -> backUp()
            is BackupIntent.SetFrequency -> change { it.copy(frequency = intent.frequency) }
            is BackupIntent.SetWifiOnly -> change { it.copy(wifiOnly = intent.on) }
            BackupIntent.RestoreOffer -> restoreOffer()
            BackupIntent.ToggleBackups -> if (ui.value.backups == null) showBackups() else ui.update { it.copy(backups = null) }
            is BackupIntent.Choose -> open(intent.choice)?.let { content ->
                checked = content
                val exportedOn = content.exportedAt?.let { StreakEngine.dayOf(it, zones.zone()) }
                ui.update { it.copy(restoreConfirm = ImportConfirm(content.source, content.linkCount, exportedOn)) }
            }
            BackupIntent.ConfirmRestore -> checked?.let { content ->
                closeQuestion()
                restore(content)
            }
            BackupIntent.Disconnect -> ui.update { it.copy(disconnectConfirm = true) }
            BackupIntent.ConfirmDisconnect -> if (ui.value.disconnectConfirm) disconnect()
            BackupIntent.CloseTopLayer -> {
                val s = ui.value
                when {
                    s.restoreConfirm != null -> closeQuestion()
                    s.disconnectConfirm -> ui.update { it.copy(disconnectConfirm = false) }
                    s.offer != null -> ui.update { it.copy(offer = null) }
                    else -> ui.update { it.copy(backups = null) }
                }
            }
        }
    }

    private suspend fun connect() {
        working(BackupWork.Connecting, failed = text(Res.string.toast_backup_connect_failed)) {
            val connected = backups.connect() ?: return@working toast(text(Res.string.toast_backup_declined))
            ui.update { it.copy(offer = connected.offer?.toChoice()) }
        }
    }

    private suspend fun switchOff() {
        if (change { it.copy(on = false, lastFailure = null) }) closeEverything()
    }

    private suspend fun disconnect() {
        working(BackupWork.Disconnecting) {
            backups.disconnect()
            closeEverything()
            toast(text(Res.string.toast_backup_disconnected))
        }
    }

    private suspend fun backUp() {
        working(BackupWork.BackingUp) {
            toast(
                when (val result = backups.backUpNow()) {
                    is BackupResult.Done -> plural(Res.plurals.toast_backup_done, result.links, grouped(result.links))
                    BackupResult.UpToDate -> text(Res.string.toast_backup_up_to_date)
                    BackupResult.EmptyShelf -> text(Res.string.toast_backup_empty)
                },
            )
        }
    }

    private suspend fun showBackups() {
        working(BackupWork.Listing) {
            val stored = backups.list()
            ui.update { it.copy(backups = stored.map { backup -> backup.toChoice() }) }
        }
    }

    /**
     * The offer was the question, so its backup goes straight on the shelf, also when the user leaves this screen meanwhile.
     * When it is no good, an older one may be.
     */
    private suspend fun restoreOffer() {
        val offer = ui.value.offer ?: return
        val content = withContext(NonCancellable) {
            open(offer)?.also { restore(it) }
        }
        ui.update { it.copy(offer = null) }
        if (content == null) showBackups()
    }

    /** Null when that backup cannot be restored; the user is told why, and the list stays open for another one. */
    private suspend fun open(choice: BackupChoice): ImportContent? = working(BackupWork.Opening) {
        when (val check = backups.open(choice.backup)) {
            is ImportCheck.Ready -> check.content
            ImportCheck.NewerVersion -> null.also { toast(text(Res.string.toast_import_newer)) }
            else -> null.also { toast(text(Res.string.toast_backup_damaged)) }
        }
    }

    private suspend fun restore(content: ImportContent) {
        working(BackupWork.Restoring) {
            val result = backups.restore(content)
            if (result is ImportResult.Done) ui.update { it.copy(backups = null) }
            toast(result.message())
        }
    }

    /**
     * Runs [block] unless this screen is doing something else; when it fails, says why, or [failed] when there is no more to
     * say. Doing something instead of answering a question takes the question back: its answer could not be followed now.
     */
    private suspend fun <T> working(work: BackupWork, failed: UiText = text(Res.string.toast_backup_failed), block: suspend () -> T): T? {
        if (ui.value.work != null) return null
        closeQuestion()
        ui.update { it.copy(work = work, disconnectConfirm = false) }
        return try {
            block()
        } catch (e: BackupException) {
            toast(
                when (e.problem) {
                    BackupProblem.AccessLost -> text(Res.string.toast_backup_access)
                    BackupProblem.StorageFull -> text(Res.string.toast_backup_full)
                    BackupProblem.Offline, BackupProblem.NoWifi -> text(Res.string.toast_backup_offline)
                    BackupProblem.Missing -> text(Res.string.toast_backup_missing)
                    BackupProblem.Other -> failed
                },
            )
            null
        } finally {
            ui.update { it.copy(work = null) }
        }
    }

    /** Returns whether the change was stored. */
    private suspend fun change(transform: (BackupPreferences) -> BackupPreferences): Boolean {
        if (bus.dispatch(Command.ChangeSetting { it.copy(backup = transform(it.backup)) }) is DispatchResult.Done) return true
        toast(text(Res.string.settings_save_failed))
        return false
    }

    private fun closeQuestion() {
        checked = null
        ui.update { it.copy(restoreConfirm = null) }
    }

    private fun closeEverything() {
        closeQuestion()
        ui.update { it.copy(offer = null, backups = null, disconnectConfirm = false) }
    }

    private fun StoredBackup.toChoice() = BackupChoice(this, StreakEngine.dayOf(facts.exportedAt, zones.zone()))

    private fun toast(message: UiText) {
        toastJob?.cancel()
        ui.update { it.copy(toast = message) }
        toastJob = viewModelScope.launch {
            delay(SettingsViewModel.FILE_TOAST_DURATION)
            ui.update { it.copy(toast = null) }
        }
    }
}
