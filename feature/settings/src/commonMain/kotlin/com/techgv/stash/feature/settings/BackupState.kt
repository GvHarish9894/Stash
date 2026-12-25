package com.techgv.stash.feature.settings

import androidx.compose.runtime.Immutable
import com.techgv.stash.core.designsystem.presentation.RelativeTime
import com.techgv.stash.core.designsystem.presentation.UiText
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.StoredBackup
import kotlinx.datetime.LocalDate

/** What is going on with the backup, also when the schedule started it. The rows that need the storage wait meanwhile. */
enum class BackupWork { Connecting, BackingUp, Listing, Opening, Restoring, Disconnecting }

/** A backup to choose, with the local date it was made on. */
@Immutable
data class BackupChoice(val backup: StoredBackup, val madeOn: LocalDate)

/** The backup rows of "Account and backup". */
@Immutable
data class BackupState(
    /** Null until it is known; no row is drawn before. */
    val availability: BackupAvailability? = null,
    val prefs: BackupPreferences = BackupPreferences(),
    /** When the last backup was made; null when there is none. */
    val lastBackup: RelativeTime? = null,
    /** What the user has to look at before backups go on. */
    val problem: BackupProblem? = null,
    val work: BackupWork? = null,
    /** The shelf is empty: "Restore 1,240 links from Nov 10, 2026?" It stays while that backup is restored. */
    val offer: BackupChoice? = null,
    /** The backups to choose from, newest first, while that list is open. */
    val backups: List<BackupChoice>? = null,
    /** The chosen backup is there and checked: the import's question. */
    val restoreConfirm: ImportConfirm? = null,
    val disconnectConfirm: Boolean = false,
    val toast: UiText? = null,
) {
    /** Something system back closes before it leaves the screen. */
    val hasTopLayer: Boolean get() = restoreConfirm != null || disconnectConfirm || backups != null || (offer != null && work == null)
}
