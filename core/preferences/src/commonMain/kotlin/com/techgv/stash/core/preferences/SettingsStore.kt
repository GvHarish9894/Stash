package com.techgv.stash.core.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.UserPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Instant

/**
 * [UserPreferences] over DataStore, one key per field. Enums are stored by constant name; a missing or unknown value
 * (a removed constant, a newer version's value after a downgrade) or a value of the wrong type reads as that field's
 * default and leaves the other fields alone. [update] writes only the fields that changed, so such a value survives
 * until the user changes it. Trade-off: choosing the default for a field that holds an unknown value is no change and
 * writes nothing, so after an upgrade that understands the stored value, that older value comes back.
 */
class SettingsStore(private val dataStore: DataStore<Preferences>) : SettingsRepository {
    override val preferences: Flow<UserPreferences> = dataStore.data.map { it.toUserPreferences() }

    /**
     * Applies [transform] atomically (decision D12): concurrent updates each see the result of the one before. Only the
     * command bus, an import and the backup engine call this; everything else reads through [SettingsRepository].
     */
    suspend fun update(transform: (UserPreferences) -> UserPreferences): UserPreferences =
        dataStore.updateData { stored ->
            val current = stored.toUserPreferences()
            stored.toMutablePreferences().apply { writeChanges(current, transform(current)) }
        }.toUserPreferences()
}

private object Keys {
    val theme = stringPreferencesKey("theme")
    val accent = stringPreferencesKey("accent")
    val cardLayout = stringPreferencesKey("card_layout")
    val textSize = stringPreferencesKey("text_size")
    val reduceMotion = booleanPreferencesKey("reduce_motion")
    val markReadOnOpen = booleanPreferencesKey("mark_read_on_open")
    val readerModeDefault = booleanPreferencesKey("reader_mode_default")
    val openLinksIn = stringPreferencesKey("open_links_in")
    val saveArticlesOffline = booleanPreferencesKey("save_articles_offline")
    val dailyReminder = booleanPreferencesKey("daily_reminder")
    val reminderTime = stringPreferencesKey("reminder_time")
    val streakSaver = booleanPreferencesKey("streak_saver")
    val swipeStartAction = stringPreferencesKey("swipe_start_action")
    val swipeEndAction = stringPreferencesKey("swipe_end_action")
    val sort = stringPreferencesKey("sort")
    val group = stringPreferencesKey("group")
    val autoArchive = stringPreferencesKey("auto_archive")
    val appIcon = stringPreferencesKey("app_icon")
    val language = stringPreferencesKey("language")
    val widgetSize = stringPreferencesKey("widget_size")
    val gestureTipDismissed = booleanPreferencesKey("gesture_tip_dismissed")
    val readerTextStep = intPreferencesKey("reader_text_step")
    val notificationPermissionAsked = booleanPreferencesKey("notification_permission_asked")
    val readerFont = stringPreferencesKey("reader_font")
    val readerLineSpacing = stringPreferencesKey("reader_line_spacing")
    val readerBackground = stringPreferencesKey("reader_background")
    val backupOn = booleanPreferencesKey("backup_on")
    val backupFrequency = stringPreferencesKey("backup_frequency")
    val backupWifiOnly = booleanPreferencesKey("backup_wifi_only")
    val backupAccount = stringPreferencesKey("backup_account")
    val backupInstallationId = stringPreferencesKey("backup_installation_id")
    val backupLastAt = longPreferencesKey("backup_last_at")
    val backupLastLinks = intPreferencesKey("backup_last_links")
    val backupLastBytes = longPreferencesKey("backup_last_bytes")
    val backupLastStamp = stringPreferencesKey("backup_last_stamp")
    val backupProblem = stringPreferencesKey("backup_problem")
    val backupFailedSince = longPreferencesKey("backup_failed_since")
    val backupFailedAt = longPreferencesKey("backup_failed_at")
}

/**
 * What an export leaves out, because it describes the phone and not the reader:
 * - [Keys.notificationPermissionAsked]: whether THIS install asked for the permission (decision D27);
 * - [Keys.appIcon]: mirrors the icon the OS shows, which only the icon switcher changes;
 * - [Keys.language]: the OS owns the app language (decision D25);
 * - [Keys.widgetSize]: the size last picked for this phone's home screen;
 * - the backup's: another device has not been given the permission, and has backups of its own.
 */
private val deviceOnly = setOf<Preferences.Key<*>>(
    Keys.notificationPermissionAsked, Keys.appIcon, Keys.language, Keys.widgetSize,
    Keys.backupOn, Keys.backupFrequency, Keys.backupWifiOnly, Keys.backupAccount, Keys.backupInstallationId,
    Keys.backupLastAt, Keys.backupLastLinks, Keys.backupLastBytes, Keys.backupLastStamp,
    Keys.backupProblem, Keys.backupFailedSince, Keys.backupFailedAt,
)

private fun UserPreferences.allValues(): MutablePreferences =
    mutablePreferencesOf().also { it.writeChanges(old = this, new = this, all = true) }

/**
 * Every setting except the [deviceOnly] ones, by its stored name: a Boolean, an Int or an enum constant's name. Built
 * from what the store writes, so a setting added later is exported without a change here.
 */
fun UserPreferences.toExport(): Map<String, Any> =
    allValues().asMap().filterKeys { it !in deviceOnly }.mapKeys { (key, _) -> key.name }

/**
 * These preferences with the [values] of an export ([toExport]) over them. Names this version does not know and
 * [deviceOnly] ones are ignored; a value it does not know reads as that setting's default.
 */
fun UserPreferences.withExport(values: Map<String, Any>): UserPreferences {
    val merged = allValues()
    for (key in merged.asMap().keys - deviceOnly) {
        @Suppress("UNCHECKED_CAST") // Reading back checks each value's type.
        values[key.name]?.let { merged[key as Preferences.Key<Any>] = it }
    }
    return merged.toUserPreferences()
}

private val READER_TEXT_STEPS = 0..3

// `Preferences.get` casts unchecked, so a value of another type under the key would throw where it is used.
private inline fun <reified T> Preferences.valueOr(key: Preferences.Key<T>, default: T): T = valueOrNull(key) ?: default

private inline fun <reified T> Preferences.valueOrNull(key: Preferences.Key<T>): T? = asMap()[key] as? T

private inline fun <reified E : Enum<E>> Preferences.enumOr(key: Preferences.Key<String>, default: E): E =
    (asMap()[key] as? String)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

internal fun Preferences.toUserPreferences(): UserPreferences {
    val default = UserPreferences()
    return UserPreferences(
        theme = enumOr(Keys.theme, default.theme),
        accent = enumOr(Keys.accent, default.accent),
        cardLayout = enumOr(Keys.cardLayout, default.cardLayout),
        textSize = enumOr(Keys.textSize, default.textSize),
        reduceMotion = valueOr(Keys.reduceMotion, default.reduceMotion),
        markReadOnOpen = valueOr(Keys.markReadOnOpen, default.markReadOnOpen),
        readerModeDefault = valueOr(Keys.readerModeDefault, default.readerModeDefault),
        openLinksIn = enumOr(Keys.openLinksIn, default.openLinksIn),
        saveArticlesOffline = valueOr(Keys.saveArticlesOffline, default.saveArticlesOffline),
        dailyReminder = valueOr(Keys.dailyReminder, default.dailyReminder),
        reminderTime = enumOr(Keys.reminderTime, default.reminderTime),
        streakSaver = valueOr(Keys.streakSaver, default.streakSaver),
        swipeStartAction = enumOr(Keys.swipeStartAction, default.swipeStartAction),
        swipeEndAction = enumOr(Keys.swipeEndAction, default.swipeEndAction),
        sort = enumOr(Keys.sort, default.sort),
        group = enumOr(Keys.group, default.group),
        autoArchive = enumOr(Keys.autoArchive, default.autoArchive),
        appIcon = enumOr(Keys.appIcon, default.appIcon),
        language = enumOr(Keys.language, default.language),
        widgetSize = enumOr(Keys.widgetSize, default.widgetSize),
        gestureTipDismissed = valueOr(Keys.gestureTipDismissed, default.gestureTipDismissed),
        readerTextStep = valueOr(Keys.readerTextStep, default.readerTextStep).takeIf { it in READER_TEXT_STEPS } ?: default.readerTextStep,
        notificationPermissionAsked = valueOr(Keys.notificationPermissionAsked, default.notificationPermissionAsked),
        readerFont = enumOr(Keys.readerFont, default.readerFont),
        readerLineSpacing = enumOr(Keys.readerLineSpacing, default.readerLineSpacing),
        readerBackground = enumOr(Keys.readerBackground, default.readerBackground),
        backup = toBackupPreferences(),
    )
}

private fun Preferences.toBackupPreferences(): BackupPreferences {
    val default = BackupPreferences()
    return BackupPreferences(
        on = valueOr(Keys.backupOn, default.on),
        frequency = enumOr(Keys.backupFrequency, default.frequency),
        wifiOnly = valueOr(Keys.backupWifiOnly, default.wifiOnly),
        account = valueOrNull(Keys.backupAccount),
        installationId = valueOrNull(Keys.backupInstallationId),
        lastSuccess = valueOrNull(Keys.backupLastAt)?.let { at ->
            BackupSuccess(
                at = Instant.fromEpochMilliseconds(at),
                links = valueOr(Keys.backupLastLinks, 0),
                bytes = valueOr(Keys.backupLastBytes, 0L),
                stamp = valueOr(Keys.backupLastStamp, ""),
            )
        },
        lastFailure = valueOrNull(Keys.backupFailedAt)?.let { at ->
            BackupFailure(
                problem = enumOr(Keys.backupProblem, BackupProblem.Other),
                since = Instant.fromEpochMilliseconds(valueOr(Keys.backupFailedSince, at)),
                at = Instant.fromEpochMilliseconds(at),
            )
        },
    )
}

private fun MutablePreferences.writeChanges(old: UserPreferences, new: UserPreferences, all: Boolean = false) {
    // A null has no stored form: the key goes.
    fun <T> put(key: Preferences.Key<T>, value: T?, previous: T?) {
        if (!all && value == previous) return
        if (value == null) remove(key) else this[key] = value
    }
    put(Keys.theme, new.theme.name, old.theme.name)
    put(Keys.accent, new.accent.name, old.accent.name)
    put(Keys.cardLayout, new.cardLayout.name, old.cardLayout.name)
    put(Keys.textSize, new.textSize.name, old.textSize.name)
    put(Keys.reduceMotion, new.reduceMotion, old.reduceMotion)
    put(Keys.markReadOnOpen, new.markReadOnOpen, old.markReadOnOpen)
    put(Keys.readerModeDefault, new.readerModeDefault, old.readerModeDefault)
    put(Keys.openLinksIn, new.openLinksIn.name, old.openLinksIn.name)
    put(Keys.saveArticlesOffline, new.saveArticlesOffline, old.saveArticlesOffline)
    put(Keys.dailyReminder, new.dailyReminder, old.dailyReminder)
    put(Keys.reminderTime, new.reminderTime.name, old.reminderTime.name)
    put(Keys.streakSaver, new.streakSaver, old.streakSaver)
    put(Keys.swipeStartAction, new.swipeStartAction.name, old.swipeStartAction.name)
    put(Keys.swipeEndAction, new.swipeEndAction.name, old.swipeEndAction.name)
    put(Keys.sort, new.sort.name, old.sort.name)
    put(Keys.group, new.group.name, old.group.name)
    put(Keys.autoArchive, new.autoArchive.name, old.autoArchive.name)
    put(Keys.appIcon, new.appIcon.name, old.appIcon.name)
    put(Keys.language, new.language.name, old.language.name)
    put(Keys.widgetSize, new.widgetSize.name, old.widgetSize.name)
    put(Keys.gestureTipDismissed, new.gestureTipDismissed, old.gestureTipDismissed)
    put(Keys.readerTextStep, new.readerTextStep, old.readerTextStep)
    put(Keys.notificationPermissionAsked, new.notificationPermissionAsked, old.notificationPermissionAsked)
    put(Keys.readerFont, new.readerFont.name, old.readerFont.name)
    put(Keys.readerLineSpacing, new.readerLineSpacing.name, old.readerLineSpacing.name)
    put(Keys.readerBackground, new.readerBackground.name, old.readerBackground.name)
    put(Keys.backupOn, new.backup.on, old.backup.on)
    put(Keys.backupFrequency, new.backup.frequency.name, old.backup.frequency.name)
    put(Keys.backupWifiOnly, new.backup.wifiOnly, old.backup.wifiOnly)
    put(Keys.backupAccount, new.backup.account, old.backup.account)
    put(Keys.backupInstallationId, new.backup.installationId, old.backup.installationId)
    put(Keys.backupLastAt, new.backup.lastSuccess?.at?.toEpochMilliseconds(), old.backup.lastSuccess?.at?.toEpochMilliseconds())
    put(Keys.backupLastLinks, new.backup.lastSuccess?.links, old.backup.lastSuccess?.links)
    put(Keys.backupLastBytes, new.backup.lastSuccess?.bytes, old.backup.lastSuccess?.bytes)
    put(Keys.backupLastStamp, new.backup.lastSuccess?.stamp, old.backup.lastSuccess?.stamp)
    put(Keys.backupProblem, new.backup.lastFailure?.problem?.name, old.backup.lastFailure?.problem?.name)
    put(Keys.backupFailedSince, new.backup.lastFailure?.since?.toEpochMilliseconds(), old.backup.lastFailure?.since?.toEpochMilliseconds())
    put(Keys.backupFailedAt, new.backup.lastFailure?.at?.toEpochMilliseconds(), old.backup.lastFailure?.at?.toEpochMilliseconds())
}
