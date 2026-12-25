package com.techgv.stash.feature.settings

import androidx.lifecycle.viewModelScope
import com.techgv.stash.core.designsystem.presentation.RelativeTime
import com.techgv.stash.core.designsystem.presentation.UiText
import com.techgv.stash.core.designsystem.presentation.plural
import com.techgv.stash.core.designsystem.presentation.text
import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.Connected
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.Rejection
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.BackupSuccess
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.model.UserPreferences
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
import com.techgv.stash.core.resources.toast_import_failed
import com.techgv.stash.core.resources.toast_import_newer
import com.techgv.stash.core.resources.toast_imported
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakeBackupRepository
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.FakeSettingsRepository
import com.techgv.stash.core.testing.FixedZoneProvider
import com.techgv.stash.core.testing.TestClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class BackupViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private class Env(prefs: BackupPreferences, availability: BackupAvailability, zone: TimeZone) {
        val clock = TestClock()
        val bus = FakeCommandBus(FakeItemRepository(clock = clock), FakeSettingsRepository(UserPreferences(backup = prefs)))
        val backups = FakeBackupRepository(bus.settings).also { it.availability = availability }
        val vm = BackupViewModel(backups, bus.settings, bus, clock, FixedZoneProvider(zone))
        val state get() = vm.state.value
        val prefs get() = bus.settings.preferences.value.backup
    }

    private val on = BackupPreferences(on = true, account = "reader@example.com", installationId = "me")

    private fun TestScope.env(
        prefs: BackupPreferences = BackupPreferences(),
        availability: BackupAvailability = BackupAvailability.Available,
        zone: TimeZone = TimeZone.UTC,
    ): Env {
        val env = Env(prefs, availability, zone)
        backgroundScope.launch { env.vm.state.collect {} }
        runCurrent()
        return env
    }

    private fun TestScope.send(env: Env, intent: BackupIntent) {
        env.vm.onIntent(intent)
        runCurrent()
    }

    private fun stored(id: String, links: Int = 1_240, at: Instant = FIXTURE_NOW - 2.days) =
        StoredBackup(id, BackupFacts("other", "Pixel 9", links, at, formatVersion = 1))

    private fun choice(backup: StoredBackup, madeOn: LocalDate = LocalDate(2026, 11, 10)) = BackupChoice(backup, madeOn)

    private fun content(links: Int = 1_240) = ImportContent(ImportSource.Stash, links, emptyFlow(), FIXTURE_NOW - 2.days)

    /** What each failure says; [other] when there is nothing more precise to say. */
    private fun messages(other: UiText = text(Res.string.toast_backup_failed)): Map<BackupProblem, UiText> = mapOf(
        BackupProblem.AccessLost to text(Res.string.toast_backup_access),
        BackupProblem.StorageFull to text(Res.string.toast_backup_full),
        BackupProblem.Offline to text(Res.string.toast_backup_offline),
        BackupProblem.NoWifi to text(Res.string.toast_backup_offline),
        BackupProblem.Missing to text(Res.string.toast_backup_missing),
        BackupProblem.Other to other,
    )

    // ---- what is there to show -----------------------------------------------------------------------------------

    @Test
    fun theRowsWaitUntilItIsKnownWhetherTheDeviceCanBackUp() = runTest(dispatcher) {
        assertNull(BackupState().availability)
        for (availability in BackupAvailability.entries) assertEquals(availability, env(availability = availability).state.availability)
    }

    @Test
    fun theLastBackupIsToldAsTimeAgo() = runTest(dispatcher) {
        val env = env(on)
        assertNull(env.state.lastBackup)
        env.bus.settings.preferences.value = UserPreferences(backup = on.copy(lastSuccess = BackupSuccess(FIXTURE_NOW - 2.hours, 1_240, 310_000, "s")))
        runCurrent()
        assertEquals(RelativeTime.Hours(2), env.state.lastBackup)
        assertEquals(1_240, env.state.prefs.lastSuccess?.links)
    }

    @Test
    fun aProblemShowsAtOnceWhenOnlyTheUserCanSolveItAndElseAfterThreeDays() = runTest(dispatcher) {
        fun failing(problem: BackupProblem, since: Instant) = env(on.copy(lastFailure = BackupFailure(problem, since, FIXTURE_NOW))).state.problem
        assertEquals(BackupProblem.AccessLost, failing(BackupProblem.AccessLost, FIXTURE_NOW))
        assertNull(failing(BackupProblem.Offline, FIXTURE_NOW - 2.days))
        assertEquals(BackupProblem.Offline, failing(BackupProblem.Offline, FIXTURE_NOW - 3.days))
    }

    @Test
    fun whatGoesOnWithoutThisScreenShowsToo() = runTest(dispatcher) {
        // A backup of the schedule, or a restore that went on after the user left Settings.
        val env = env(on)
        for (work in listOf(BackupWork.BackingUp, BackupWork.Opening, BackupWork.Restoring)) {
            env.backups.work.value = work
            runCurrent()
            assertEquals(work, env.state.work)
        }
        env.backups.work.value = null
        runCurrent()
        assertNull(env.state.work)
    }

    // ---- the switch ----------------------------------------------------------------------------------------------

    @Test
    fun switchingOnAsksGoogleAndIsOnOnlyAfterTheAnswer() = runTest(dispatcher) {
        val env = env()
        val answer = CompletableDeferred<Unit>()
        env.backups.during = { answer.await() }
        send(env, BackupIntent.Switch(true))
        assertEquals(BackupWork.Connecting, env.state.work)
        assertFalse(env.state.prefs.on)
        send(env, BackupIntent.Switch(true))
        assertEquals(listOf("connect"), env.backups.calls, "one dialog, not two")

        answer.complete(Unit)
        runCurrent()
        assertNull(env.state.work)
        assertTrue(env.state.prefs.on)
        assertEquals("reader@example.com", env.state.prefs.account)
        assertNull(env.state.toast)
        assertNull(env.state.offer)
    }

    @Test
    fun aDeclinedOrFailedConnectionLeavesTheSwitchOffAndSaysSo() = runTest(dispatcher) {
        val declined = env()
        declined.backups.connected = null
        send(declined, BackupIntent.Switch(true))
        assertFalse(declined.state.prefs.on)
        assertEquals(text(Res.string.toast_backup_declined), declined.state.toast)

        // "Other" is also what comes back while Google does not know the app yet.
        for ((problem, message) in messages(other = text(Res.string.toast_backup_connect_failed))) {
            val env = env()
            env.backups.failure = problem
            send(env, BackupIntent.Switch(true))
            assertFalse(env.state.prefs.on, "$problem")
            assertEquals(message, env.state.toast, "$problem")
            assertNull(env.state.work, "$problem")
        }
    }

    @Test
    fun switchingOffStopsAndForgetsTheFailureButNotTheAccount() = runTest(dispatcher) {
        val failure = BackupFailure(BackupProblem.StorageFull, FIXTURE_NOW, FIXTURE_NOW)
        val env = env(on.copy(lastFailure = failure))
        env.backups.stored = listOf(stored("a"))
        send(env, BackupIntent.ToggleBackups)
        send(env, BackupIntent.Switch(false))
        assertEquals(on.copy(on = false), env.prefs)
        assertEquals(listOf("list"), env.backups.calls, "the permission stays")
        assertFalse(env.state.hasTopLayer, "nothing that is not on screen takes the next Back")
    }

    @Test
    fun aChoiceThatCannotBeStoredSaysSo() = runTest(dispatcher) {
        val env = env(on)
        env.bus.rejectNext(Rejection.StorageFailure)
        send(env, BackupIntent.Switch(false))
        assertTrue(env.state.prefs.on)
        assertEquals(text(Res.string.settings_save_failed), env.state.toast)
    }

    @Test
    fun eachChoiceWritesOnlyItsField() = runTest(dispatcher) {
        for (frequency in BackupFrequency.entries) {
            val env = env(on)
            send(env, BackupIntent.SetFrequency(frequency))
            assertEquals(on.copy(frequency = frequency), env.prefs)
        }
        val env = env(on)
        send(env, BackupIntent.SetWifiOnly(false))
        assertEquals(on.copy(wifiOnly = false), env.prefs)
    }

    @Test
    fun connectingAgainClearsTheProblem() = runTest(dispatcher) {
        val env = env(on.copy(lastFailure = BackupFailure(BackupProblem.AccessLost, FIXTURE_NOW, FIXTURE_NOW)))
        send(env, BackupIntent.Reconnect)
        assertEquals(listOf("connect"), env.backups.calls)
        assertNull(env.state.problem)
    }

    // ---- back up now ---------------------------------------------------------------------------------------------

    @Test
    fun backUpNowSaysWhatCameOfIt() = runTest(dispatcher) {
        val results = mapOf(
            BackupResult.Done(1_240) to plural(Res.plurals.toast_backup_done, 1_240, "1,240"),
            BackupResult.UpToDate to text(Res.string.toast_backup_up_to_date),
            BackupResult.EmptyShelf to text(Res.string.toast_backup_empty),
        )
        for ((result, message) in results) {
            val env = env(on)
            env.backups.result = result
            send(env, BackupIntent.BackUpNow)
            assertEquals(message, env.state.toast)
            assertNull(env.state.work)
        }
        for ((problem, message) in messages()) {
            val env = env(on)
            env.backups.failure = problem
            send(env, BackupIntent.BackUpNow)
            assertEquals(message, env.state.toast, "$problem")
            assertNull(env.state.work, "$problem")
        }
    }

    @Test
    fun whileOneThingRunsNoOtherStarts() = runTest(dispatcher) {
        val env = env(on)
        val done = CompletableDeferred<Unit>()
        env.backups.during = { done.await() }
        send(env, BackupIntent.BackUpNow)
        assertEquals(BackupWork.BackingUp, env.state.work)
        for (intent in listOf(BackupIntent.BackUpNow, BackupIntent.ToggleBackups, BackupIntent.Reconnect, BackupIntent.ConfirmDisconnect)) send(env, intent)
        assertEquals(listOf("backUpNow"), env.backups.calls)
        done.complete(Unit)
        runCurrent()
        assertNull(env.state.work)
    }

    @Test
    fun startingSomethingTakesAnOpenQuestionBackInsteadOfDroppingItsAnswer() = runTest(dispatcher) {
        val env = env(on)
        env.backups.stored = listOf(stored("a"))
        env.backups.opened = { ImportCheck.Ready(content()) }
        val questions = mapOf(
            listOf(BackupIntent.Disconnect) to BackupIntent.ConfirmDisconnect,
            listOf(BackupIntent.ToggleBackups, BackupIntent.Choose(choice(stored("a")))) to BackupIntent.ConfirmRestore,
        )
        for ((ask, yes) in questions) {
            ask.forEach { send(env, it) }
            assertTrue(env.state.disconnectConfirm || env.state.restoreConfirm != null)
            env.backups.calls.clear()
            val done = CompletableDeferred<Unit>()
            env.backups.during = { done.await() }
            send(env, BackupIntent.BackUpNow)
            assertFalse(env.state.disconnectConfirm, "the user sees that it is no longer asked")
            assertNull(env.state.restoreConfirm)
            send(env, yes)
            done.complete(Unit)
            runCurrent()
            send(env, yes)
            assertEquals(listOf("backUpNow"), env.backups.calls)
            assertTrue(env.state.prefs.on)
        }
    }

    // ---- restoring -----------------------------------------------------------------------------------------------

    @Test
    fun theListOpensWithLocalDatesAndClosesAgain() = runTest(dispatcher) {
        // 20:00 UTC on the 10th is the 11th in Kolkata.
        val late = stored("late", at = Instant.parse("2026-11-10T20:00:00Z"))
        val early = stored("early", links = 3, at = Instant.parse("2026-11-10T08:00:00Z"))
        val env = env(on, zone = TimeZone.of("Asia/Kolkata"))
        env.backups.stored = listOf(late, early)
        val listed = CompletableDeferred<Unit>()
        env.backups.during = { listed.await() }
        send(env, BackupIntent.ToggleBackups)
        assertEquals(BackupWork.Listing, env.state.work)
        listed.complete(Unit)
        runCurrent()
        assertEquals(listOf(choice(late, LocalDate(2026, 11, 11)), choice(early, LocalDate(2026, 11, 10))), env.state.backups)

        send(env, BackupIntent.ToggleBackups)
        assertNull(env.state.backups)
        assertEquals(1, env.backups.calls.size)
    }

    @Test
    fun aListThatCannotBeFetchedStaysClosed() = runTest(dispatcher) {
        for ((problem, message) in messages()) {
            val env = env(on)
            env.backups.failure = problem
            send(env, BackupIntent.ToggleBackups)
            assertNull(env.state.backups, "$problem")
            assertEquals(message, env.state.toast, "$problem")
        }
    }

    @Test
    fun aChosenBackupAsksTheImportsQuestionBeforeAnythingIsRestored() = runTest(dispatcher) {
        val env = env(on)
        val backup = stored("a")
        env.backups.stored = listOf(backup)
        env.backups.opened = { ImportCheck.Ready(content()) }
        env.backups.restored = { ImportResult.Done(imported = 1_180, alreadyThere = 0) }
        send(env, BackupIntent.ToggleBackups)
        send(env, BackupIntent.Choose(choice(backup)))
        assertEquals(ImportConfirm(ImportSource.Stash, 1_240, LocalDate(2026, 11, 10)), env.state.restoreConfirm)
        assertEquals(listOf("list", "open a"), env.backups.calls)

        send(env, BackupIntent.ConfirmRestore)
        assertEquals(listOf("list", "open a", "restore"), env.backups.calls)
        assertEquals(plural(Res.plurals.toast_imported, 1_180, "1,180"), env.state.toast)
        assertNull(env.state.restoreConfirm)
        assertNull(env.state.backups, "done with the list")
        send(env, BackupIntent.ConfirmRestore)
        assertEquals(3, env.backups.calls.size, "a second tap restores nothing")
    }

    @Test
    fun aBackupThatCannotBeRestoredSaysWhyAndTheListStaysOpenForAnOlderOne() = runTest(dispatcher) {
        val newest = stored("newest")
        val older = stored("older")
        val refusals = mapOf(
            ImportCheck.NewerVersion to text(Res.string.toast_import_newer),
            ImportCheck.Unreadable to text(Res.string.toast_backup_damaged),
        )
        for ((check, message) in refusals) {
            val env = env(on)
            env.backups.stored = listOf(newest, older)
            env.backups.opened = { if (it == newest) check else ImportCheck.Ready(content(links = 7)) }
            send(env, BackupIntent.ToggleBackups)
            send(env, BackupIntent.Choose(choice(newest)))
            assertEquals(message, env.state.toast)
            assertNull(env.state.restoreConfirm)
            assertEquals(2, env.state.backups?.size)
            send(env, BackupIntent.Choose(choice(older)))
            assertEquals(7, env.state.restoreConfirm?.links)
        }
        for ((problem, message) in messages()) {
            val env = env(on)
            env.backups.stored = listOf(newest)
            send(env, BackupIntent.ToggleBackups)
            env.backups.failure = problem
            send(env, BackupIntent.Choose(choice(newest)))
            assertEquals(message, env.state.toast, "$problem")
            assertNotNull(env.state.backups, "$problem")
        }
    }

    @Test
    fun aRestoreThatFailsKeepsTheListOpen() = runTest(dispatcher) {
        val env = env(on)
        env.backups.stored = listOf(stored("a"))
        env.backups.opened = { ImportCheck.Ready(content()) }
        env.backups.restored = { ImportResult.Failed }
        send(env, BackupIntent.ToggleBackups)
        send(env, BackupIntent.Choose(choice(stored("a"))))
        send(env, BackupIntent.ConfirmRestore)
        assertEquals(text(Res.string.toast_import_failed), env.state.toast)
        assertNotNull(env.state.backups)
        assertNull(env.state.work)
    }

    // ---- the offer to an empty shelf -----------------------------------------------------------------------------

    private fun TestScope.offered(opened: (StoredBackup) -> ImportCheck = { ImportCheck.Ready(content()) }): Env {
        val env = env()
        env.backups.stored = listOf(stored("newest"), stored("older"))
        env.backups.connected = Connected(offer = stored("newest"))
        env.backups.opened = opened
        send(env, BackupIntent.Switch(true))
        assertEquals(choice(stored("newest")), env.state.offer)
        assertTrue(env.state.hasTopLayer)
        return env
    }

    @Test
    fun yesToTheOfferRestoresWithoutAskingAgain() = runTest(dispatcher) {
        val env = offered()
        send(env, BackupIntent.RestoreOffer)
        assertEquals(listOf("connect", "open newest", "restore"), env.backups.calls)
        assertEquals(plural(Res.plurals.toast_imported, 1_240, "1,240"), env.state.toast)
        assertNull(env.state.offer)
        assertNull(env.state.backups)
    }

    @Test
    fun noToTheOfferLeavesTheListForLater() = runTest(dispatcher) {
        val env = offered()
        send(env, BackupIntent.CloseTopLayer)
        assertNull(env.state.offer)
        assertTrue(env.state.prefs.on)
        assertEquals(listOf("connect"), env.backups.calls)
    }

    @Test
    fun anOfferThatIsDamagedOpensTheListForAnOlderOne() = runTest(dispatcher) {
        val env = offered(opened = { ImportCheck.Unreadable })
        send(env, BackupIntent.RestoreOffer)
        assertEquals(text(Res.string.toast_backup_damaged), env.state.toast)
        assertNull(env.state.offer)
        assertEquals(listOf("newest", "older"), env.state.backups?.map { it.backup.id })
    }

    @Test
    fun leavingTheScreenDoesNotStopARestoreTheUserSaidYesTo() = runTest(dispatcher) {
        val env = offered()
        val downloaded = CompletableDeferred<Unit>()
        env.backups.during = { downloaded.await() }
        send(env, BackupIntent.RestoreOffer)
        assertEquals(BackupWork.Opening, env.state.work)
        assertFalse(env.state.hasTopLayer, "Back leaves the screen")
        env.vm.viewModelScope.cancel()
        downloaded.complete(Unit)
        runCurrent()
        assertEquals(listOf("connect", "open newest", "restore"), env.backups.calls)
    }

    // ---- disconnecting -------------------------------------------------------------------------------------------

    @Test
    fun disconnectingAsksFirst() = runTest(dispatcher) {
        val env = env(on)
        send(env, BackupIntent.Disconnect)
        assertTrue(env.state.disconnectConfirm)
        assertTrue(env.backups.calls.isEmpty())
        send(env, BackupIntent.CloseTopLayer)
        assertFalse(env.state.disconnectConfirm)
        assertTrue(env.state.prefs.on)

        send(env, BackupIntent.Disconnect)
        send(env, BackupIntent.ConfirmDisconnect)
        assertEquals(listOf("disconnect"), env.backups.calls)
        assertFalse(env.state.prefs.on)
        assertNull(env.state.prefs.account)
        assertFalse(env.state.hasTopLayer)
        assertEquals(text(Res.string.toast_backup_disconnected), env.state.toast)
    }

    @Test
    fun aFailedDisconnectSaysSoAndStaysConnected() = runTest(dispatcher) {
        val env = env(on)
        env.backups.failure = BackupProblem.Other
        send(env, BackupIntent.Disconnect)
        send(env, BackupIntent.ConfirmDisconnect)
        assertTrue(env.state.prefs.on)
        assertFalse(env.state.disconnectConfirm)
        assertEquals(text(Res.string.toast_backup_failed), env.state.toast)
    }

    // ---- back and messages ---------------------------------------------------------------------------------------

    @Test
    fun backClosesTheQuestionsBeforeTheList() = runTest(dispatcher) {
        val env = env(on)
        env.backups.stored = listOf(stored("a"))
        env.backups.opened = { ImportCheck.Ready(content()) }
        send(env, BackupIntent.ToggleBackups)
        send(env, BackupIntent.Choose(choice(stored("a"))))
        send(env, BackupIntent.Disconnect)
        send(env, BackupIntent.CloseTopLayer)
        assertNull(env.state.restoreConfirm)
        assertTrue(env.state.disconnectConfirm)
        send(env, BackupIntent.CloseTopLayer)
        assertFalse(env.state.disconnectConfirm)
        assertNotNull(env.state.backups)
        send(env, BackupIntent.CloseTopLayer)
        assertNull(env.state.backups)
        assertFalse(env.state.hasTopLayer)
        send(env, BackupIntent.ConfirmRestore)
        assertFalse("restore" in env.backups.calls, "the question was taken back")
    }

    @Test
    fun aMessageStaysLongEnoughToRead() = runTest(dispatcher) {
        val env = env(on)
        send(env, BackupIntent.BackUpNow)
        advanceTimeBy(SettingsViewModel.FILE_TOAST_DURATION - 1.milliseconds)
        assertNotNull(env.state.toast)
        advanceTimeBy(2.milliseconds)
        assertNull(env.state.toast)
    }
}
