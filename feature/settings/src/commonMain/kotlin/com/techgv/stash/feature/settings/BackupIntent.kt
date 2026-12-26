package com.techgv.stash.feature.settings

import com.techgv.stash.core.model.BackupFrequency

sealed interface BackupIntent {
    /** On asks Google for the permission, unless the connected account still gives it. Off only stops the backups. */
    data class Switch(val on: Boolean) : BackupIntent

    /** The permission is gone: ask again, for this account or another. */
    data object Reconnect : BackupIntent
    data object BackUpNow : BackupIntent
    data class SetFrequency(val frequency: BackupFrequency) : BackupIntent
    data class SetWifiOnly(val on: Boolean) : BackupIntent

    /** Yes to [BackupState.offer]. */
    data object RestoreOffer : BackupIntent

    /** Opens the list of backups, or closes it. */
    data object ToggleBackups : BackupIntent
    data class Choose(val choice: BackupChoice) : BackupIntent
    data object ConfirmRestore : BackupIntent
    data object Disconnect : BackupIntent
    data object ConfirmDisconnect : BackupIntent

    /** "Cancel" and "Not yet", and system back while [BackupState.hasTopLayer]. */
    data object CloseTopLayer : BackupIntent
}
