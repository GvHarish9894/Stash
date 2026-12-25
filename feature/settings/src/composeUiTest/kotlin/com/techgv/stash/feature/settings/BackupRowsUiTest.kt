package com.techgv.stash.feature.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.presentation.RelativeTime
import com.techgv.stash.core.designsystem.presentation.text
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.toast_backup_declined
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Runs on the iOS simulator and as an Android device test, in English.

@OptIn(ExperimentalTestApi::class)
class BackupRowsUiTest {
    private val off = BackupState(availability = BackupAvailability.Available)
    private val on = off.copy(prefs = BackupPreferences(on = true, account = "reader@example.com"))

    private fun choice(id: String, day: Int, links: Int, device: String = "Pixel 9") = BackupChoice(
        StoredBackup(id, BackupFacts("other", device, links, Instant.parse("2026-11-10T08:30:00Z"), formatVersion = 1)), LocalDate(2026, 11, day),
    )

    private fun ComposeUiTest.show(state: BackupState, fontScale: Float = 1f, section: SettingsSection = SettingsSection.Account): MutableList<BackupIntent> {
        val intents = mutableListOf<BackupIntent>()
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    SettingsScreen(
                        SettingsState(loaded = true), {}, WidthClass.Compact, canChangeIcon = true, languageInApp = true, currentLanguageTag = null,
                        appVersion = "1.0", previewTimeout = { 12.seconds }, backup = state, onBackup = { intents += it }, initialSection = section,
                    )
                }
            }
        }
        return intents
    }

    private fun ComposeUiTest.reveal(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(matcher)
        return onNode(matcher)
    }

    private fun ComposeUiTest.reveal(text: String) = reveal(hasText(text))

    private fun ComposeUiTest.assertAbsent(vararg texts: String) =
        texts.forEach { assertTrue(onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isEmpty(), it) }

    private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    private val isAnnounced = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    // ---- off and not available -----------------------------------------------------------------------------------

    @Test
    fun switchedOffThereIsOnlyTheSwitch() = runComposeUiTest {
        val intents = show(off)
        reveal(hasText("Back up to Google Drive") and isToggleable()).assertIsOff()
            .assert(hasText("Private app folder in your own Drive"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
        assertEquals(listOf<BackupIntent>(BackupIntent.Switch(true)), intents)
        assertAbsent("Phase 2", "Sign in with Google", "Last backup", "Back up now", "How often", "Restore from a backup", "Disconnect")
        reveal("Export your shelf").assertIsEnabled()
    }

    @Test
    fun withoutPlayServicesOneRowSaysWhy() = runComposeUiTest {
        val intents = show(BackupState(availability = BackupAvailability.NoPlayServices))
        reveal("Needs Google Play services, which are missing or out of date on this device.").assertIsDisplayed()
        onNodeWithText("Back up to Google Drive").performClick()
        val actions = onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(settingsSectionTag(SettingsSection.Account)))).fetchSemanticsNodes()
        assertEquals(2, actions.size, "only export and import")
        assertAbsent("Phase 2", "Back up now")
        assertTrue(intents.isEmpty())
    }

    @Test
    fun untilTheDeviceIsKnownNothingIsPromised() = runComposeUiTest {
        show(BackupState())
        reveal("Export your shelf").assertIsDisplayed()
        assertAbsent("Phase 2", "Back up to Google Drive")
    }

    @Test
    fun theSwitchWaitsForGooglesAnswer() = runComposeUiTest {
        val intents = show(off.copy(work = BackupWork.Connecting))
        reveal("Connecting to Google Drive…").assert(isAnnounced).assertIsOff().assertIsNotEnabled().performClick()
        assertTrue(intents.isEmpty())
    }

    // ---- on ------------------------------------------------------------------------------------------------------

    @Test
    fun switchedOnItShowsTheAccountAndTheLastBackup() = runComposeUiTest {
        val last = BackupSuccess(Instant.parse("2026-11-12T08:00:00Z"), links = 1_240, bytes = 316_800, stamp = "")
        val intents = show(on.copy(prefs = on.prefs.copy(lastSuccess = last), lastBackup = RelativeTime.Hours(2)))
        reveal(hasText("Back up to Google Drive") and isToggleable()).assertIsOn().assert(hasText("Connected as reader@example.com")).performClick()
        reveal("2 hours ago · 1,240 links · 310 KB").assertIsDisplayed()
        reveal("Back up now").assert(isButton).performClick()
        assertEquals(listOf(BackupIntent.Switch(false), BackupIntent.BackUpNow), intents)
        assertAbsent("Backup is paused")
    }

    @Test
    fun theSizeOfTheLastBackupIsRoundedUp() {
        val sizes = mapOf(1L to "1 KB", 1_024L to "1 KB", 1_025L to "2 KB", 1_047_553L to "1.0 MB", 4_354_048L to "4.2 MB", 10_485_761L to "10.1 MB")
        for ((bytes, shown) in sizes) {
            runComposeUiTest {
                val last = BackupSuccess(Instant.parse("2026-11-12T08:00:00Z"), links = 1, bytes = bytes, stamp = "")
                show(on.copy(prefs = on.prefs.copy(lastSuccess = last), lastBackup = RelativeTime.JustNow))
                reveal("just now · 1 link · $shown").assertIsDisplayed()
            }
        }
    }

    @Test
    fun beforeTheFirstBackupItSaysSo() = runComposeUiTest {
        show(on)
        reveal("Last backup").assertIsDisplayed()
        reveal("None yet").assertIsDisplayed()
    }

    @Test
    fun aRunningBackupIsAnnouncedAndTheRowsThatNeedTheStorageWait() = runComposeUiTest {
        val intents = show(on.copy(work = BackupWork.BackingUp))
        reveal("Backing up…").assert(isAnnounced)
        for (row in listOf("Back up now", "Restore from a backup", "Disconnect Google Drive")) reveal(row).assertIsNotEnabled().performClick()
        assertTrue(intents.isEmpty())
        reveal("Weekly").assertIsEnabled()
    }

    @Test
    fun theChoicesAreARadioGroupAndASwitch() = runComposeUiTest {
        val intents = show(on)
        reveal("Daily").assertIsSelected()
        reveal("Weekly").performClick()
        reveal("Manual").performClick()
        reveal(hasText("Wi-Fi only") and isToggleable()).assertIsOn().assert(hasText("Scheduled backups wait for Wi-Fi")).performClick()
        assertEquals(
            listOf(BackupIntent.SetFrequency(BackupFrequency.Weekly), BackupIntent.SetFrequency(BackupFrequency.ByHand), BackupIntent.SetWifiOnly(false)),
            intents,
        )
    }

    @Test
    fun byHandTheNetworkChoiceHasNoUse() = runComposeUiTest {
        show(on.copy(prefs = on.prefs.copy(frequency = BackupFrequency.ByHand)))
        reveal("Manual").assertIsSelected()
        reveal(hasText("Wi-Fi only") and isToggleable()).assertIsNotEnabled()
    }

    @Test
    fun aProblemSaysWhatToDoAndATapDoesIt() {
        val texts = mapOf(
            BackupProblem.AccessLost to "Stash may no longer use its folder in your Google Drive. Tap to connect again.",
            BackupProblem.StorageFull to "Your Google Drive is full. Free up some space there, then tap to try again.",
            BackupProblem.NoWifi to "There was no Wi-Fi for three days or more. Connect to Wi-Fi, or tap to back up over mobile data now.",
            BackupProblem.Offline to "Google Drive could not be reached for three days or more. Check your internet connection, then tap to try again.",
            BackupProblem.Other to "It has not worked for three days or more. Tap to try again.",
        )
        for ((problem, whatToDo) in texts) {
            runComposeUiTest {
                val intents = show(on.copy(problem = problem))
                reveal(whatToDo).assert(hasText("Backup is paused")).assert(isButton).assert(isAnnounced).performClick()
                assertEquals(listOf(if (problem == BackupProblem.AccessLost) BackupIntent.Reconnect else BackupIntent.BackUpNow), intents, "$problem")
            }
        }
    }

    // ---- restoring -----------------------------------------------------------------------------------------------

    @Test
    fun theListShowsDateDeviceAndLinksOfEachBackup() = runComposeUiTest {
        val newest = choice("a", day = 12, links = 1_240)
        val older = choice("b", day = 3, links = 1, device = "Old phone")
        val intents = show(on.copy(backups = listOf(newest, older)))
        reveal("Nov 12, 2026").assert(hasText("Pixel 9 · 1,240 links")).assert(isButton).performClick()
        reveal("Nov 3, 2026").assert(hasText("Old phone · 1 link")).performClick()
        reveal("Restore from a backup").performClick()
        assertEquals(listOf(BackupIntent.Choose(newest), BackupIntent.Choose(older), BackupIntent.ToggleBackups), intents)
    }

    @Test
    fun anEmptyListSaysSo() = runComposeUiTest {
        show(on.copy(backups = emptyList()))
        reveal("There are no backups in your Google Drive yet").assertIsDisplayed()
    }

    @Test
    fun fetchingAndRestoringAreAnnounced() {
        val progress = mapOf(
            BackupWork.Listing to "Looking for your backups…", BackupWork.Opening to "Getting the backup…", BackupWork.Restoring to "Restoring…",
        )
        for ((work, label) in progress) {
            runComposeUiTest {
                val intents = show(on.copy(work = work, backups = listOf(choice("a", 12, 5))))
                reveal(label).assert(isAnnounced).assertIsNotEnabled()
                reveal("Nov 12, 2026").assertIsNotEnabled().performClick()
                assertTrue(intents.isEmpty(), "$work")
            }
        }
    }

    @Test
    fun aChosenBackupAsksTheImportsQuestionInPlaceOfTheList() = runComposeUiTest {
        val confirm = ImportConfirm(ImportSource.Stash, 1_240, LocalDate(2026, 11, 10))
        val intents = show(on.copy(backups = listOf(choice("a", 12, 5)), restoreConfirm = confirm))
        reveal("Import 1,240 links exported on Nov 10, 2026?").assertIsDisplayed().assertIsFocused()
        reveal("Links you already have are not added twice. This can't be undone.").assertIsDisplayed()
        assertAbsent("Nov 12, 2026", "Restore from a backup")
        reveal("Cancel").performClick()
        reveal("Import").performClick()
        assertEquals(listOf(BackupIntent.CloseTopLayer, BackupIntent.ConfirmRestore), intents)
    }

    @Test
    fun anEmptyShelfIsOfferedTheNewestBackup() = runComposeUiTest {
        val intents = show(on.copy(offer = choice("a", day = 10, links = 1_240)))
        reveal("Restore 1,240 links from Nov 10, 2026?").assertIsDisplayed().assertIsFocused()
        reveal("Not yet").performClick()
        reveal(hasText("Restore") and hasClickAction()).performClick()
        assertEquals(listOf(BackupIntent.CloseTopLayer, BackupIntent.RestoreOffer), intents)
    }

    @Test
    fun theOfferShowsHowItsRestoreGoesOn() = runComposeUiTest {
        show(on.copy(offer = choice("a", day = 10, links = 1), work = BackupWork.Opening))
        reveal("Getting the backup…").assert(isAnnounced)
        assertEquals(1, onAllNodesWithText("Getting the backup…").fetchSemanticsNodes().size, "said once")
        assertAbsent("Restore 1 link from")
    }

    // ---- disconnecting and the rest of the screen ----------------------------------------------------------------

    @Test
    fun disconnectingAsksInPlaceOfItsRow() = runComposeUiTest {
        val intents = show(on.copy(disconnectConfirm = true))
        reveal("Disconnect reader@example.com?").assertIsDisplayed().assertIsFocused()
        reveal(
            "Stash stops backing up. Your backups stay in your Google Drive. You can remove Stash's access in your Google account's " +
                "settings, but that may delete them.",
        ).assertIsDisplayed()
        assertAbsent("Disconnect Google Drive")
        reveal("Cancel").performClick()
        reveal("Disconnect").performClick()
        assertEquals(listOf(BackupIntent.CloseTopLayer, BackupIntent.ConfirmDisconnect), intents)
    }

    @Test
    fun theDisconnectRowAsksForTheQuestion() = runComposeUiTest {
        val intents = show(on)
        reveal("Disconnect Google Drive").assert(isButton).assert(hasText("Stops backing up and forgets the account")).performClick()
        assertEquals(listOf<BackupIntent>(BackupIntent.Disconnect), intents)
    }

    @Test
    fun aMessageOfTheBackupShowsAsTheScreensToast() = runComposeUiTest {
        show(off.copy(toast = text(Res.string.toast_backup_declined)))
        onNodeWithText("Stash was not allowed to use your Google Drive, so nothing is backed up.").assertIsDisplayed()
    }

    @Test
    fun thePrivacyRowTellsWhereTheShelfIs() {
        val inDrive = "Your shelf stays on this device and, as a backup, in your own Google Drive. No tracking."
        val paused = on.copy(prefs = on.prefs.copy(on = false))
        val texts = mapOf(off to "Everything stays on this device. No account, no tracking.", on to inDrive, paused to inDrive)
        for ((state, text) in texts) {
            runComposeUiTest {
                show(state, section = SettingsSection.About)
                reveal(text).assertIsDisplayed()
            }
        }
    }

    @Test
    fun everythingStaysReachableAtTwiceTheTextSize() = runComposeUiTest {
        val intents = show(on.copy(problem = BackupProblem.NoWifi, offer = choice("a", 10, 1_240), disconnectConfirm = true), fontScale = 2f)
        for (row in listOf("Restore", "Back up now", "Weekly", "Restore from a backup", "Disconnect")) reveal(hasText(row) and hasClickAction()).assertIsDisplayed().performClick()
        assertEquals(
            listOf(
                BackupIntent.RestoreOffer, BackupIntent.BackUpNow, BackupIntent.SetFrequency(BackupFrequency.Weekly), BackupIntent.ToggleBackups,
                BackupIntent.ConfirmDisconnect,
            ),
            intents,
        )
    }
}
