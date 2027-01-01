package com.techgv.stash.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.techgv.stash.core.designsystem.component.InlineConfirm
import com.techgv.stash.core.designsystem.component.SegmentedControl
import com.techgv.stash.core.designsystem.component.SettingsBlock
import com.techgv.stash.core.designsystem.component.SettingsDivider
import com.techgv.stash.core.designsystem.component.SettingsNavRow
import com.techgv.stash.core.designsystem.component.SettingsRow
import com.techgv.stash.core.designsystem.component.SettingsSwitchRow
import com.techgv.stash.core.designsystem.presentation.RelativeTime
import com.techgv.stash.core.designsystem.presentation.grouped
import com.techgv.stash.core.designsystem.presentation.long
import com.techgv.stash.core.designsystem.presentation.resolve
import com.techgv.stash.core.designsystem.presentation.short
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.backup_frequency_by_hand
import com.techgv.stash.core.resources.backup_frequency_daily
import com.techgv.stash.core.resources.backup_frequency_weekly
import com.techgv.stash.core.resources.card_meta_three
import com.techgv.stash.core.resources.card_meta_two
import com.techgv.stash.core.resources.common_cancel
import com.techgv.stash.core.resources.settings_backup_account
import com.techgv.stash.core.resources.settings_backup_connecting
import com.techgv.stash.core.resources.settings_backup_disconnect
import com.techgv.stash.core.resources.settings_backup_disconnect_action
import com.techgv.stash.core.resources.settings_backup_disconnect_body
import com.techgv.stash.core.resources.settings_backup_disconnect_confirm
import com.techgv.stash.core.resources.settings_backup_disconnect_detail
import com.techgv.stash.core.resources.settings_backup_frequency
import com.techgv.stash.core.resources.settings_backup_last
import com.techgv.stash.core.resources.settings_backup_last_none
import com.techgv.stash.core.resources.settings_backup_links
import com.techgv.stash.core.resources.settings_backup_list_empty
import com.techgv.stash.core.resources.settings_backup_listing
import com.techgv.stash.core.resources.settings_backup_no_play_services
import com.techgv.stash.core.resources.settings_backup_now
import com.techgv.stash.core.resources.settings_backup_now_body
import com.techgv.stash.core.resources.settings_backup_offer
import com.techgv.stash.core.resources.settings_backup_offer_detail
import com.techgv.stash.core.resources.settings_backup_opening
import com.techgv.stash.core.resources.settings_backup_paused
import com.techgv.stash.core.resources.settings_backup_paused_access
import com.techgv.stash.core.resources.settings_backup_paused_full
import com.techgv.stash.core.resources.settings_backup_paused_offline
import com.techgv.stash.core.resources.settings_backup_paused_other
import com.techgv.stash.core.resources.settings_backup_paused_wifi
import com.techgv.stash.core.resources.settings_backup_restore
import com.techgv.stash.core.resources.settings_backup_restore_action
import com.techgv.stash.core.resources.settings_backup_restore_body
import com.techgv.stash.core.resources.settings_backup_restoring
import com.techgv.stash.core.resources.settings_backup_running
import com.techgv.stash.core.resources.settings_backup_size_kb
import com.techgv.stash.core.resources.settings_backup_size_mb
import com.techgv.stash.core.resources.settings_backup_wifi_only
import com.techgv.stash.core.resources.settings_backup_wifi_only_body
import com.techgv.stash.core.resources.settings_drive_backup
import com.techgv.stash.core.resources.settings_drive_backup_body
import com.techgv.stash.core.resources.settings_not_yet
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The backup to Google Drive: its switch and, while that is on, all there is to see and to choose. Without Google Play
 * services one row says why there is none.
 */
@Composable
internal fun BackupRows(state: BackupState, onIntent: (BackupIntent) -> Unit) {
    if (state.availability == BackupAvailability.NoPlayServices) {
        SettingsRow(stringResource(Res.string.settings_drive_backup), stringResource(Res.string.settings_backup_no_play_services))
        return
    }
    val prefs = state.prefs
    val idle = state.work == null
    val connecting = state.work == BackupWork.Connecting
    val account = prefs.account.orEmpty()
    // "Connecting…" and the like replace a row's description, and are announced with its title.
    val announced = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
    SettingsSwitchRow(
        stringResource(Res.string.settings_drive_backup),
        when {
            connecting -> stringResource(Res.string.settings_backup_connecting)
            prefs.on -> stringResource(Res.string.settings_backup_account, account)
            else -> stringResource(Res.string.settings_drive_backup_body)
        },
        prefs.on, { onIntent(BackupIntent.Switch(it)) }, if (connecting) announced else Modifier, enabled = !connecting,
    )
    if (!prefs.on) return

    val offer = state.offer
    if (offer != null) {
        val links = offer.backup.facts.links
        SettingsDivider()
        if (idle) {
            Question(
                pluralStringResource(Res.plurals.settings_backup_offer, links, grouped(links), offer.madeOn.text()),
                stringResource(Res.string.settings_backup_offer_detail),
                stringResource(Res.string.settings_not_yet), { onIntent(BackupIntent.CloseTopLayer) },
                stringResource(Res.string.settings_backup_restore_action), { onIntent(BackupIntent.RestoreOffer) }, Stash.colors.primary,
            )
        } else {
            SettingsRow(stringResource(Res.string.settings_backup_restore), restoreProgress(state.work), announced)
        }
    }

    state.problem?.let { problem ->
        SettingsDivider()
        SettingsNavRow(
            stringResource(Res.string.settings_backup_paused), stringResource(problem.whatToDo),
            { onIntent(if (problem == BackupProblem.AccessLost) BackupIntent.Reconnect else BackupIntent.BackUpNow) },
            announced, enabled = idle, chevron = false, titleColor = Stash.colors.danger,
        )
    }
    SettingsDivider()
    SettingsRow(stringResource(Res.string.settings_backup_last), lastBackup(state))
    SettingsDivider()
    val running = state.work == BackupWork.BackingUp
    SettingsNavRow(
        stringResource(Res.string.settings_backup_now),
        stringResource(if (running) Res.string.settings_backup_running else Res.string.settings_backup_now_body),
        { onIntent(BackupIntent.BackUpNow) }, if (running) announced else Modifier, enabled = idle, chevron = false,
    )
    SettingsDivider()
    SettingsBlock(stringResource(Res.string.settings_backup_frequency)) {
        SegmentedControl(
            BackupFrequency.entries, prefs.frequency, { stringResource(it.label) }, { onIntent(BackupIntent.SetFrequency(it)) },
            Modifier.fillMaxWidth(), fill = true,
        )
    }
    SettingsDivider()
    SettingsSwitchRow(
        stringResource(Res.string.settings_backup_wifi_only), stringResource(Res.string.settings_backup_wifi_only_body), prefs.wifiOnly,
        { onIntent(BackupIntent.SetWifiOnly(it)) }, enabled = prefs.frequency != BackupFrequency.ByHand,
    )
    SettingsDivider()
    RestoreRows(state, announced, onIntent)
    SettingsDivider()
    if (state.disconnectConfirm) {
        Question(
            stringResource(Res.string.settings_backup_disconnect_confirm, account), stringResource(Res.string.settings_backup_disconnect_detail),
            stringResource(Res.string.common_cancel), { onIntent(BackupIntent.CloseTopLayer) },
            stringResource(Res.string.settings_backup_disconnect_action), { onIntent(BackupIntent.ConfirmDisconnect) }, Stash.colors.danger,
        )
    } else {
        SettingsNavRow(
            stringResource(Res.string.settings_backup_disconnect), stringResource(Res.string.settings_backup_disconnect_body),
            { onIntent(BackupIntent.Disconnect) }, enabled = idle, chevron = false, titleColor = Stash.colors.danger,
        )
    }
}

/** "Restore from a backup", which opens the list below it; the chosen backup then asks the import's question instead. */
@Composable
private fun RestoreRows(state: BackupState, announced: Modifier, onIntent: (BackupIntent) -> Unit) {
    val idle = state.work == null
    if (state.restoreConfirm != null) {
        ImportQuestion(state.restoreConfirm, { onIntent(BackupIntent.CloseTopLayer) }, { onIntent(BackupIntent.ConfirmRestore) })
        return
    }
    // The offer shows the progress of its own restore.
    val progress = if (state.offer == null) restoreProgress(state.work) else null
    SettingsNavRow(
        stringResource(Res.string.settings_backup_restore), progress ?: stringResource(Res.string.settings_backup_restore_body),
        { onIntent(BackupIntent.ToggleBackups) }, if (progress != null) announced else Modifier, enabled = idle, chevron = false,
    )
    val backups = state.backups ?: return
    if (backups.isEmpty()) {
        SettingsDivider()
        SettingsRow(stringResource(Res.string.settings_backup_list_empty), modifier = announced)
    }
    for (choice in backups) {
        val facts = choice.backup.facts
        SettingsDivider()
        SettingsNavRow(
            choice.madeOn.text(), stringResource(Res.string.card_meta_two, facts.deviceName, links(facts.links)),
            { onIntent(BackupIntent.Choose(choice)) }, enabled = idle,
        )
    }
}

/** A question in place of a row; it takes focus, so keyboard and screen-reader users land on it. */
@Composable
internal fun Question(
    question: String,
    detail: String,
    dismissLabel: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    confirmColor: Color,
) {
    Box(Modifier.padding(horizontal = Stash.spacing.xxs, vertical = 2.dp)) {
        InlineConfirm(
            question, detail, dismissLabel, onDismiss, confirmLabel, onConfirm, confirmColor, Color.Transparent, bordered = false,
            focusRequester = remember { FocusRequester() },
        )
    }
}

@Composable
private fun restoreProgress(work: BackupWork?): String? = when (work) {
    BackupWork.Listing -> stringResource(Res.string.settings_backup_listing)
    BackupWork.Opening -> stringResource(Res.string.settings_backup_opening)
    BackupWork.Restoring -> stringResource(Res.string.settings_backup_restoring)
    else -> null
}

/** "2 hours ago · 1,240 links · 310 KB". */
@Composable
private fun lastBackup(state: BackupState): String {
    val last = state.prefs.lastSuccess
    if (last == null || state.lastBackup == null) return stringResource(Res.string.settings_backup_last_none)
    return stringResource(Res.string.card_meta_three, state.lastBackup.long().resolve(), links(last.links), size(last.bytes))
}

@Composable
private fun links(count: Int): String = pluralStringResource(Res.plurals.settings_backup_links, count, grouped(count))

/** Rounded up to whole kilobytes, or to tenths of a megabyte. */
@Composable
private fun size(bytes: Long): String {
    val kilobytes = (bytes + 1023) / 1024
    if (kilobytes < 1024) return stringResource(Res.string.settings_backup_size_kb, kilobytes.toInt())
    val tenths = (kilobytes * 10 + 1023) / 1024
    return stringResource(Res.string.settings_backup_size_mb, (tenths / 10).toInt(), (tenths % 10).toInt())
}

@Composable
private fun LocalDate.text(): String = RelativeTime.OnDate(this, showYear = true).short().resolve()

private val BackupFrequency.label: StringResource
    get() = when (this) {
        BackupFrequency.Daily -> Res.string.backup_frequency_daily
        BackupFrequency.Weekly -> Res.string.backup_frequency_weekly
        BackupFrequency.ByHand -> Res.string.backup_frequency_by_hand
    }

private val BackupProblem.whatToDo: StringResource
    get() = when (this) {
        BackupProblem.AccessLost -> Res.string.settings_backup_paused_access
        BackupProblem.StorageFull -> Res.string.settings_backup_paused_full
        BackupProblem.NoWifi -> Res.string.settings_backup_paused_wifi
        BackupProblem.Offline -> Res.string.settings_backup_paused_offline
        BackupProblem.Missing, BackupProblem.Other -> Res.string.settings_backup_paused_other
    }
