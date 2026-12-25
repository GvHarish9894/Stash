package com.techgv.stash.core.data

import com.techgv.stash.core.domain.BackupPolicy
import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.BackupWork
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.Connected
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportLink
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupFacts
import com.techgv.stash.core.model.BackupFailure
import com.techgv.stash.core.model.BackupFrequency
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.StoredBackup
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.FileSystem
import okio.GzipSink
import okio.Path
import okio.buffer
import okio.use
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** Where a test holds work up to look at it, or to end it, halfway. */
private class HoldUp {
    private val reached = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Unit>()

    /** For the work to call at that point. */
    suspend fun pass() {
        reached.complete(Unit)
        released.await()
    }

    /**
     * Starts [work], runs [checks] while it is held up, then lets it go and waits for its end. It goes on also when a check
     * fails: a backup by hand and an import cannot be cancelled, so the test would wait for them for ever. Work that ends
     * without coming to the point fails the test at once.
     */
    suspend fun <T> during(work: suspend () -> T, checks: suspend (Deferred<T>) -> Unit): Deferred<T> = coroutineScope {
        val running = async { work() }
        running.invokeOnCompletion { reached.completeExceptionally(AssertionError("the work ended without being held up")) }
        try {
            reached.await()
            checks(running)
        } finally {
            released.complete(Unit)
        }
        running.also { it.join() }
    }
}

/** The engine against the real database, settings file and export, and a storage that can fail at any point. */
class BackupEngineTest {
    private val directories = mutableListOf<Path>()

    @AfterTest
    fun deleteFiles() = directories.forEach { FileSystem.SYSTEM.deleteRecursively(it) }

    /** A phone on Wi-Fi with nothing on its shelf; the backup is off. */
    private fun TestScope.phone(cloud: FakeBackupBackend = FakeBackupBackend()) = TestData(this, cloud = cloud).also {
        it.connectivity.unmetered = true
        FileSystem.SYSTEM.createDirectory(it.backupDirectory)
        directories += it.backupDirectory
    }

    /** A phone with one link whose backup is on, nothing backed up yet. */
    private suspend fun TestScope.connectedPhone(cloud: FakeBackupBackend = FakeBackupBackend()) = phone(cloud).also {
        it.insert(savedItem("first", addedAt = FIXTURE_NOW - 30.days))
        it.backups.connect()
        cloud.calls.clear()
    }

    private suspend fun TestData.state(): BackupPreferences = settings.preferences.first().backup

    private suspend fun TestData.choose(transform: (BackupPreferences) -> BackupPreferences) {
        bus.dispatch(Command.ChangeSetting { it.copy(backup = transform(it.backup)) })
    }

    /** A new day on which a link is saved, and the daily run. */
    private suspend fun TestData.dayWithALink(n: Int): Boolean {
        clock.advanceBy(1.days)
        insert(savedItem("day-$n", addedAt = clock.now))
        return backups.backUpIfDue()
    }

    private fun TestData.leftovers(): List<Path> = FileSystem.SYSTEM.list(backupDirectory)

    private suspend fun problemOf(block: suspend () -> Unit): BackupProblem = assertFailsWith<BackupException> { block() }.problem

    // ---- never lose the good backup: an empty shelf --------------------------------------------------------------

    @Test
    fun anEmptyShelfIsNeverBackedUp() = runTest {
        val phone = phone()
        phone.backups.connect()
        assertEquals(BackupResult.EmptyShelf, phone.backups.backUpNow())
        assertTrue(phone.backups.backUpIfDue())

        phone.insert(savedItem("removed", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 2.days))
        assertEquals(BackupResult.EmptyShelf, phone.backups.backUpNow())
        assertTrue(phone.backups.backUpIfDue())

        assertFalse("upload" in phone.cloud.calls)
        assertNull(phone.state().lastFailure, "having nothing to back up is no failure")
    }

    @Test
    fun aShelfThatEmptiesWhileTheBackupStartsIsNotUploaded() = runTest {
        val phone = connectedPhone()
        phone.cloud.before = { if (it == "list") phone.bus.dispatch(Command.Remove(ItemId("first"))) }
        assertEquals(BackupResult.EmptyShelf, phone.backups.backUpNow())
        assertEquals(listOf("list"), phone.cloud.calls)
        assertEquals(emptyList(), phone.leftovers())
    }

    @Test
    fun aFreshInstallNeverPushesOutTheBackupsItCouldBeRestoredFrom() = runTest {
        val old = connectedPhone()
        repeat(9) { old.dayWithALink(it) }
        val good = old.cloud.ids
        assertEquals(BackupPolicy.KEPT, good.size)

        // A new phone, or the old one after a reinstall: same storage, nothing on the shelf.
        val new = phone(old.cloud)
        new.clock.now = old.clock.now
        new.backups.connect()
        repeat(10) {
            new.clock.advanceBy(1.days)
            assertTrue(new.backups.backUpIfDue())
        }
        assertEquals(good, old.cloud.ids, "ten days with an empty shelf")

        repeat(10) { new.dayWithALink(it) }
        assertEquals(good, old.cloud.ids.takeLast(good.size), "ten backups of its own later")
        assertEquals(2 * BackupPolicy.KEPT, old.cloud.ids.size)
    }

    // ---- never lose the good backup: clean-up --------------------------------------------------------------------

    @Test
    fun theNewestSevenOfThisPhoneStay() = runTest {
        val phone = connectedPhone()
        repeat(6) { phone.dayWithALink(it) }
        assertFalse("delete" in phone.cloud.calls)
        repeat(4) { phone.dayWithALink(6 + it) }
        assertEquals((10 downTo 4).map { "backup-$it" }, phone.cloud.ids)
        assertEquals((11 downTo 5).toList(), phone.cloud.stored.map { it.backup.facts.links })
    }

    @Test
    fun aPhoneSetUpFromACopyOfAnotherDoesNotCountTheOthersBackupsAsItsOwn() = runTest {
        val old = connectedPhone()
        repeat(6) { old.dayWithALink(it) }
        val theirs = old.cloud.ids

        // Some manufacturers copy an app's whole data to the new phone, its settings file with the installation id included.
        val new = phone(old.cloud)
        new.clock.now = old.clock.now
        val copied = old.settings.preferences.first()
        new.settings.update { copied }
        assertEquals(old.state().installationId, new.state().installationId)
        repeat(8) { new.dayWithALink(100 + it) }

        assertEquals(theirs, old.cloud.ids.takeLast(theirs.size))
        assertEquals(BackupPolicy.KEPT + theirs.size, old.cloud.ids.size)
    }

    @Test
    fun aBackupThatCannotBeStoredCostsNoOldOne() = runTest {
        val phone = connectedPhone()
        repeat(8) { phone.dayWithALink(it) }
        val good = phone.cloud.ids
        for (problem in listOf(BackupProblem.StorageFull, BackupProblem.Offline, BackupProblem.AccessLost, BackupProblem.Other)) {
            phone.cloud.calls.clear()
            phone.cloud.failOn("upload", problem)
            phone.dayWithALink(100 + problem.ordinal)
            assertEquals(listOf("list", "upload"), phone.cloud.calls, "$problem")
            assertEquals(good, phone.cloud.ids, "$problem")
        }
    }

    @Test
    fun anUploadThatBreaksOffLeavesNothingBehind() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        val before = phone.state().lastSuccess
        phone.insert(savedItem("second", addedAt = FIXTURE_NOW))
        phone.cloud.breaksAfter = 100

        assertEquals(BackupProblem.Offline, problemOf { phone.backups.backUpNow() })

        assertEquals(listOf("backup-1"), phone.cloud.ids)
        assertEquals(before, phone.state().lastSuccess)
        assertEquals(emptyList(), phone.leftovers())
    }

    @Test
    fun aRunKilledBeforeItsCleanUpIsTidiedUpByTheNext() = runTest {
        val phone = connectedPhone()
        repeat(7) { phone.dayWithALink(it) }
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "delete") holdUp.pass() }
        holdUp.during({ phone.dayWithALink(7) }) { run -> run.cancelAndJoin() }
        assertEquals(8, phone.cloud.ids.size)
        assertEquals(9, phone.state().lastSuccess?.links, "stored and written down, only not tidied up")
        assertNull(phone.state().lastFailure)

        phone.cloud.before = {}
        phone.dayWithALink(8)
        assertEquals((9 downTo 3).map { "backup-$it" }, phone.cloud.ids)
    }

    @Test
    fun aRunKilledRightAfterItsUploadIsRepeatedAndTheCopyTidiedUp() = runTest {
        val phone = connectedPhone()
        repeat(7) { phone.dayWithALink(it) }
        val holdUp = HoldUp()
        phone.cloud.after = { if (it == "upload") holdUp.pass() }
        holdUp.during({ phone.dayWithALink(7) }) { run -> run.cancelAndJoin() }
        assertEquals(8, phone.cloud.ids.size)
        assertEquals(8, phone.state().lastSuccess?.links, "the one before: this phone never heard of the new one")

        phone.cloud.after = {}
        assertTrue(phone.backups.backUpIfDue())
        assertEquals((9 downTo 3).map { "backup-$it" }, phone.cloud.ids)
    }

    @Test
    fun aCleanUpThatFailsIsNoFailedBackup() = runTest {
        val phone = connectedPhone()
        repeat(7) { phone.dayWithALink(it) }
        phone.cloud.failOn("delete", BackupProblem.AccessLost)
        assertTrue(phone.dayWithALink(7))
        assertEquals(9, phone.state().lastSuccess?.links)
        assertNull(phone.state().lastFailure)
    }

    // ---- what counts as new --------------------------------------------------------------------------------------

    @Test
    fun nothingNewMakesNoBackupHoweverMuchTimePasses() = runTest {
        val phone = connectedPhone()
        phone.markRead("first")
        phone.insert(savedItem("removed", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 29.days))
        assertTrue(phone.backups.backUpIfDue())
        // Nothing is unread, so each day adds a rest day to the export, and one day the removed link is too old for it.
        repeat(20) {
            phone.clock.advanceBy(1.days)
            assertTrue(phone.backups.backUpIfDue())
        }
        assertEquals(listOf("backup-1"), phone.cloud.ids)
        assertEquals(1, phone.cloud.calls.count { it == "list" }, "not even asked")
    }

    @Test
    fun everyChangeOfTheShelfTheStreakOrTheSettingsIsNew() = runTest {
        val phone = connectedPhone()
        phone.insert(savedItem("read", ItemLifecycle.Read, addedAt = FIXTURE_NOW - 40.days), savedItem("unread", addedAt = FIXTURE_NOW - 40.days))
        phone.backups.backUpNow()
        val old = FIXTURE_NOW - 400.days
        val changes: List<Pair<String, suspend () -> Unit>> = listOf(
            "a saved link" to { phone.save("https://example.com/new") },
            "a link marked read" to { phone.markRead("first") },
            "a link archived" to { phone.bus.dispatch(Command.Archive(ItemId("first"))) },
            "a link removed" to { phone.bus.dispatch(Command.Delete(ItemId("first"))) },
            "a streak day from opening a read link" to { phone.open("read") },
            "a setting" to { phone.bus.dispatch(Command.ChangeSetting { it.copy(theme = ThemeMode.Night) }) },
            "an imported link from long ago" to { phone.import(ImportLink.Full(savedItem("imported", addedAt = old))) },
            "an import that only marks a link read" to {
                phone.import(ImportLink.Full(savedItem("unread", addedAt = old, readAt = old, updatedAt = old)))
            },
        )
        for ((what, change) in changes) {
            phone.clock.advanceBy(1.days)
            val before = phone.cloud.stored.first().backup.id
            change()
            assertTrue(phone.backups.backUpIfDue(), what)
            assertNotEquals(before, phone.cloud.stored.first().backup.id, what)
        }
    }

    @Test
    fun aSearchAloneIsNotNew() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.clock.advanceBy(1.days)
        phone.recentSearches.add("kotlin")
        phone.backups.backUpIfDue()
        assertEquals(1, phone.cloud.ids.size)
    }

    @Test
    fun aChangeMadeDuringTheRunIsInTheNextBackup() = runTest {
        val phone = connectedPhone()
        phone.cloud.before = { if (it == "upload") phone.insert(savedItem("meanwhile", addedAt = FIXTURE_NOW)) }
        assertEquals(BackupResult.Done(links = 1), phone.backups.backUpNow())
        phone.cloud.before = {}
        assertEquals(BackupResult.Done(links = 2), phone.backups.backUpNow())
    }

    private suspend fun TestData.import(link: ImportLink) =
        assertIs<ImportResult.Done>(shelfTransfer.import(ImportContent(ImportSource.Stash, 1, listOf(link).asFlow())))

    // ---- the schedule and "Back up now" --------------------------------------------------------------------------

    @Test
    fun aBackupSaysWhatItHoldsAndWhereItIsFrom() = runTest {
        val phone = connectedPhone()
        phone.insert(savedItem("archived", ItemLifecycle.Archived, addedAt = FIXTURE_NOW - 9.days), savedItem("removed", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 9.days))
        assertEquals(BackupResult.Done(links = 2), phone.backups.backUpNow())

        val stored = phone.cloud.stored.single()
        val facts = stored.backup.facts
        assertEquals(BackupFacts(facts.installationId, "Test phone", links = 2, FIXTURE_NOW, StashExportFormat.VERSION), facts)
        assertTrue(facts.installationId.matches(Regex("[0-9a-f]{32}")), "nothing in it tells the device: ${facts.installationId}")
        with(assertNotNull(phone.state().lastSuccess)) {
            assertEquals(FIXTURE_NOW, at)
            assertEquals(2, links)
            assertEquals(stored.content.size.toLong(), bytes)
        }
    }

    @Test
    fun aScheduledBackupKeepsToItsInterval() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpIfDue()
        phone.insert(savedItem("later", addedAt = FIXTURE_NOW))
        phone.clock.advanceBy(3.hours)
        assertTrue(phone.backups.backUpIfDue())
        assertEquals(1, phone.cloud.ids.size)

        phone.choose { it.copy(frequency = BackupFrequency.Weekly) }
        phone.clock.advanceBy(5.days)
        phone.backups.backUpIfDue()
        assertEquals(1, phone.cloud.ids.size)
        phone.clock.advanceBy(2.days)
        phone.backups.backUpIfDue()
        assertEquals(2, phone.cloud.ids.size)
    }

    @Test
    fun switchedOffOrByHandNothingRunsByItself() = runTest {
        val phone = connectedPhone()
        for (choice in listOf<(BackupPreferences) -> BackupPreferences>({ it.copy(on = false) }, { it.copy(on = true, frequency = BackupFrequency.ByHand) })) {
            phone.choose(choice)
            assertTrue(phone.dayWithALink(phone.itemIds().size))
        }
        assertEquals(emptyList(), phone.cloud.calls)
    }

    @Test
    fun backUpNowAsksNeitherTheIntervalNorForWifi() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.insert(savedItem("later", addedAt = FIXTURE_NOW))
        phone.connectivity.unmetered = false
        assertEquals(BackupResult.Done(links = 2), phone.backups.backUpNow())
        assertEquals(2, phone.cloud.ids.size)
    }

    @Test
    fun backUpNowDoesNotReplaceOldBackupsWithCopiesOfTheLast() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        repeat(10) { assertEquals(BackupResult.UpToDate, phone.backups.backUpNow()) }
        assertEquals(listOf("backup-1"), phone.cloud.ids)

        // A failure on the way there is over once the storage answers and holds everything.
        phone.cloud.failOn("list", BackupProblem.Other)
        assertEquals(BackupProblem.Other, problemOf { phone.backups.backUpNow() })
        assertNotNull(phone.state().lastFailure)
        phone.cloud.before = {}
        phone.backups.backUpNow()
        assertNull(phone.state().lastFailure)

        // The user cleared the app's data in Google Drive: now there is something to do, although nothing changed here.
        phone.cloud.stored.clear()
        assertEquals(BackupResult.Done(links = 1), phone.backups.backUpNow())
    }

    @Test
    fun aRunWaitsForTheOneThatIsGoingAndThenFindsNothingLeftToDo() = runTest {
        val phone = connectedPhone()
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "upload") holdUp.pass() }
        lateinit var later: Deferred<Boolean>
        lateinit var byHand: Deferred<BackupResult>
        val first = holdUp.during({ phone.backups.backUpIfDue() }) {
            assertEquals(BackupWork.BackingUp, phone.backups.work.value)
            later = async { phone.backups.backUpIfDue() }
            byHand = async { phone.backups.backUpNow() }
        }
        assertTrue(first.await())
        assertTrue(later.await())
        assertEquals(BackupResult.UpToDate, byHand.await())
        assertEquals(1, phone.cloud.ids.size)
        assertNull(phone.backups.work.value)
    }

    @Test
    fun aRunThatWaitedForOneThatDiedTakesItsPlace() = runTest {
        val phone = connectedPhone()
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "upload") holdUp.pass() }
        lateinit var later: Deferred<Boolean>
        holdUp.during({ phone.backups.backUpIfDue() }) { first ->
            later = async { phone.backups.backUpIfDue() }
            runCurrent()
            first.cancel()
        }
        assertTrue(later.await())
        assertEquals(1, phone.cloud.ids.size, "not only on the next day")
    }

    @Test
    fun leavingTheScreenDoesNotStopABackupAskedForByHandButTheJobCanBeStopped() = runTest {
        for (byHand in listOf(true, false)) {
            val phone = connectedPhone()
            val holdUp = HoldUp()
            phone.cloud.before = { if (it == "upload") holdUp.pass() }
            holdUp.during({ if (byHand) phone.backups.backUpNow() else phone.backups.backUpIfDue() }) { caller -> caller.cancel() }
            assertEquals(if (byHand) 1 else 0, phone.cloud.ids.size, "by hand: $byHand")
            assertNull(phone.state().lastFailure, "being stopped is no failure")
            assertEquals(emptyList(), phone.leftovers())
            assertNull(phone.backups.work.value)
        }
    }

    // ---- failures ------------------------------------------------------------------------------------------------

    @Test
    fun onlyAFailureThatMayPassIsWorthAnotherTrySoon() = runTest {
        val phone = connectedPhone()
        val again = BackupProblem.entries.associateWith { problem ->
            phone.cloud.failOn("list", problem)
            !phone.backups.backUpIfDue()
        }
        assertEquals(setOf(BackupProblem.AccessLost, BackupProblem.StorageFull), again.filterValues { !it }.keys)
    }

    @Test
    fun aLostPermissionIsWrittenDownBeforeAnythingIsExported() = runTest {
        val phone = connectedPhone()
        phone.cloud.failOn("list", BackupProblem.AccessLost)
        assertTrue(phone.backups.backUpIfDue())
        assertEquals(BackupFailure(BackupProblem.AccessLost, FIXTURE_NOW, FIXTURE_NOW), phone.state().lastFailure)
        assertEquals(listOf("list"), phone.cloud.calls)
        assertTrue(phone.state().on, "it goes on as soon as the user connects again")

        phone.clock.advanceBy(1.hours)
        phone.cloud.failOn("list", BackupProblem.AccessLost)
        assertEquals(BackupProblem.AccessLost, problemOf { phone.backups.list() })
        assertEquals(FIXTURE_NOW + 1.hours, phone.state().lastFailure?.at)
        assertEquals(FIXTURE_NOW, phone.state().lastFailure?.since)
    }

    @Test
    fun aPermissionLostInTheMiddleKeepsTheLastBackup() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        val good = phone.state().lastSuccess
        phone.cloud.failOn("upload", BackupProblem.AccessLost)
        assertTrue(phone.dayWithALink(1))
        assertEquals(BackupProblem.AccessLost, phone.state().lastFailure?.problem)
        assertEquals(good, phone.state().lastSuccess)
        assertEquals(1, phone.cloud.ids.size)
    }

    @Test
    fun waitingForWifiIsWrittenDownUntilABackupSucceeds() = runTest {
        val phone = connectedPhone()
        phone.connectivity.unmetered = false
        repeat(4) {
            assertFalse(phone.backups.backUpIfDue(), "the job waits for its network again")
            phone.clock.advanceBy(1.days)
        }
        assertEquals(emptyList(), phone.cloud.calls)
        val failure = assertNotNull(phone.state().lastFailure)
        assertEquals(BackupFailure(BackupProblem.NoWifi, since = FIXTURE_NOW, at = FIXTURE_NOW + 3.days), failure)
        assertEquals(BackupProblem.NoWifi, BackupPolicy.problemToTell(failure))

        phone.choose { it.copy(wifiOnly = false) }
        assertTrue(phone.backups.backUpIfDue())
        assertNull(phone.state().lastFailure)
        assertEquals(1, phone.cloud.ids.size)
    }

    @Test
    fun aFailureIsForgottenOnceNothingWaitsToBeBackedUp() = runTest {
        suspend fun TestScope.failedPhone(problem: BackupProblem) = connectedPhone().also {
            it.cloud.failOn("list", problem)
            it.backups.backUpIfDue()
            assertEquals(problem, it.state().lastFailure?.problem)
        }
        val nothingLeft: Map<String, suspend (TestData) -> Unit> = mapOf(
            "by hand from now on" to { it.choose { choices -> choices.copy(frequency = BackupFrequency.ByHand) } },
            "the shelf was emptied" to { it.bus.dispatch(Command.Remove(ItemId("first"))) },
        )
        for ((what, change) in nothingLeft) {
            val phone = failedPhone(BackupProblem.Offline)
            change(phone)
            phone.clock.advanceBy(3.days)
            assertNull(BackupPolicy.problemToTell(phone.state().lastFailure), "$what: nobody tried for three days")
            phone.backups.catchUp()
            assertNull(phone.state().lastFailure, what)
        }
        // What only the user can solve is still there on the next try.
        val full = failedPhone(BackupProblem.StorageFull)
        full.choose { it.copy(frequency = BackupFrequency.ByHand) }
        full.clock.advanceBy(1.days)
        full.backups.catchUp()
        assertEquals(BackupProblem.StorageFull, full.state().lastFailure?.problem)
    }

    @Test
    fun wifiThatEndsDuringTheExportStopsTheScheduledUpload() = runTest {
        val phone = connectedPhone()
        phone.cloud.before = { if (it == "list") phone.connectivity.unmetered = false }
        assertFalse(phone.backups.backUpIfDue())
        assertEquals(listOf("list"), phone.cloud.calls, "no upload over mobile data")
        assertEquals(BackupProblem.NoWifi, phone.state().lastFailure?.problem)
    }

    @Test
    fun openingTheAppDoesNotRepeatARunThatJustFailed() = runTest {
        val phone = connectedPhone()
        phone.cloud.failOn("list", BackupProblem.Offline)
        phone.backups.catchUp()
        repeat(5) {
            phone.clock.advanceBy(2.minutes)
            phone.backups.catchUp()
        }
        assertEquals(1, phone.cloud.calls.size)
        phone.backups.backUpIfDue()
        assertEquals(2, phone.cloud.calls.size, "the job has a backoff of its own")

        phone.clock.advanceBy(BackupPolicy.RETRY_AFTER)
        phone.cloud.before = {}
        phone.backups.catchUp()
        assertEquals(1, phone.cloud.ids.size)
    }

    @Test
    fun aFailureTheStorageDidNotReportIsOneToo() = runTest {
        val phone = connectedPhone()
        FileSystem.SYSTEM.deleteRecursively(phone.backupDirectory) // nowhere to write the export
        assertFalse(phone.backups.backUpIfDue())
        assertEquals(BackupProblem.Other, phone.state().lastFailure?.problem)
        assertEquals(BackupProblem.Other, problemOf { phone.backups.backUpNow() })
        assertEquals(1, phone.itemIds().size)
    }

    // ---- connecting and disconnecting ----------------------------------------------------------------------------

    @Test
    fun connectingSwitchesOnAndStartsTheDailyJob() = runTest {
        val phone = phone()
        phone.insert(savedItem("a"))
        assertEquals(Connected(offer = null), phone.backups.connect())
        with(phone.state()) {
            assertTrue(on)
            assertEquals("reader@example.com", account)
            assertNotNull(installationId)
        }
        assertEquals(BackgroundJob.Backup(wifiOnly = true), phone.jobs.backup)
        assertFalse("upload" in phone.cloud.calls, "the job does that, on the network the user allows")
    }

    @Test
    fun anEmptyShelfIsOfferedTheNewestBackupWhicheverPhoneMadeIt() = runTest {
        val old = connectedPhone()
        repeat(3) { old.dayWithALink(it) }

        val new = phone(old.cloud)
        assertEquals(old.cloud.stored.first().backup, new.backups.connect()?.offer)
        assertEquals(4, old.cloud.stored.first().backup.facts.links)

        val used = phone(old.cloud)
        used.insert(savedItem("mine"))
        assertEquals(Connected(offer = null), used.backups.connect(), "nothing to offer in place of what is there")
    }

    @Test
    fun aShelfThatWasEmptiedHereIsNotOfferedItsOwnBackup() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.bus.dispatch(Command.Remove(ItemId("first")))
        phone.backups.disconnect()
        assertEquals(Connected(offer = null), phone.backups.connect(), "the removal is newer, so nothing would come back")
    }

    @Test
    fun onceTheUserAgreedLeavingTheScreenDoesNotStopConnecting() = runTest {
        val phone = phone()
        phone.insert(savedItem("a"))
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "list") holdUp.pass() }
        holdUp.during({ phone.backups.connect() }) { caller ->
            assertEquals(BackupWork.Connecting, phone.backups.work.value)
            caller.cancel()
        }
        assertTrue(phone.state().on)
        assertEquals("reader@example.com", phone.state().account)
        assertNotNull(phone.jobs.backup)
        assertNull(phone.backups.work.value)
    }

    @Test
    fun leavingWhileGoogleStillAsksConnectsNothing() = runTest {
        val phone = phone()
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "connect") holdUp.pass() }
        holdUp.during({ phone.backups.connect() }) { caller -> caller.cancel() }
        assertEquals(BackupPreferences(), phone.state())
        assertNull(phone.jobs.backup)
        phone.cloud.before = {}
        assertNotNull(phone.backups.connect(), "and the next try is not held up by it")
    }

    @Test
    fun theUserPicksTheAccountUnlessOneIsConnectedAndWorks() = runTest {
        val phone = connectedPhone()
        phone.choose { it.copy(on = false) }
        phone.backups.connect()
        assertEquals(listOf(null, "reader@example.com"), phone.cloud.askedFor, "switched off and on again: no question")

        phone.cloud.failOn("list", BackupProblem.AccessLost)
        phone.backups.backUpIfDue()
        phone.cloud.before = {}
        phone.backups.connect()
        assertNull(phone.cloud.askedFor.last(), "the account whose access was lost may be gone")

        phone.backups.disconnect()
        phone.cloud.account = "other@example.com"
        phone.backups.connect()
        assertNull(phone.cloud.askedFor.last(), "after a disconnect it is a free choice, although Google still knows the last one")
        assertEquals("other@example.com", phone.state().account)
    }

    @Test
    fun decliningOrFailingLeavesTheBackupOff() = runTest {
        val phone = phone()
        phone.cloud.account = null
        assertNull(phone.backups.connect())
        assertEquals(BackupPreferences(), phone.state())

        phone.cloud.account = "reader@example.com"
        for (call in listOf("connect", "list")) {
            phone.cloud.failOn(call, BackupProblem.Offline)
            assertEquals(BackupProblem.Offline, problemOf { phone.backups.connect() }, call)
            assertEquals(BackupPreferences(), phone.state(), call)
        }
        assertNull(phone.jobs.backup)
    }

    @Test
    fun aConnectThatFailsLeavesTheAccountThatWasThere() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.cloud.failOn("list", BackupProblem.AccessLost)
        phone.dayWithALink(1)
        val before = phone.state()
        phone.cloud.account = "other@example.com"
        phone.cloud.failOn("list", BackupProblem.Offline)
        assertEquals(BackupProblem.Offline, problemOf { phone.backups.connect() })
        assertEquals(before, phone.state(), "it still says that the access is lost, and to which account")
    }

    @Test
    fun connectingAgainForgetsTheFailureAndRunsSoon() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.cloud.failOn("list", BackupProblem.AccessLost)
        phone.dayWithALink(1)
        val installation = phone.state().installationId
        phone.cloud.before = {}
        val jobs = phone.jobs.scheduled.size

        phone.backups.connect()

        assertNull(phone.state().lastFailure)
        assertEquals(1, phone.state().lastSuccess?.links, "that backup is still there")
        assertEquals(installation, phone.state().installationId)
        assertEquals(jobs + 1, phone.jobs.scheduled.size)
    }

    @Test
    fun aBackupInAnotherAccountOrNoLongerThereDoesNotCount() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        phone.cloud.account = "other@example.com"
        phone.backups.connect()
        assertNull(phone.state().lastSuccess, "the new account has no backup of this shelf, although nothing changed on it")
        assertTrue(phone.backups.backUpIfDue())
        assertEquals(2, phone.cloud.ids.size)

        phone.cloud.stored.clear()
        phone.backups.connect()
        assertNull(phone.state().lastSuccess)
    }

    @Test
    fun disconnectingForgetsTheAccountAndKeepsTheBackupsAndTheChoices() = runTest {
        val phone = connectedPhone()
        phone.choose { it.copy(frequency = BackupFrequency.Weekly, wifiOnly = false) }
        phone.backups.backUpNow()
        val installation = phone.state().installationId
        phone.connectivity.online = false
        phone.cloud.calls.clear()

        phone.backups.disconnect()

        assertEquals(emptyList(), phone.cloud.calls, "it asks nothing of Google, so it works offline and leaves the permission alone")
        assertEquals(1, phone.cloud.ids.size)
        assertNull(phone.jobs.backup)
        assertEquals(BackupPreferences(frequency = BackupFrequency.Weekly, wifiOnly = false, installationId = installation), phone.state())
        phone.connectivity.online = true
        assertTrue(phone.dayWithALink(1))
        assertEquals(1, phone.cloud.ids.size)

        // Connected again, the phone still knows its own backups.
        phone.backups.connect()
        phone.choose { it.copy(frequency = BackupFrequency.Daily) }
        repeat(8) { phone.dayWithALink(10 + it) }
        assertEquals(BackupPolicy.KEPT, phone.cloud.ids.size)
    }

    @Test
    fun leavingTheScreenDoesNotStopADisconnectThatWaitsForABackup() = runTest {
        val phone = connectedPhone()
        val holdUp = HoldUp()
        phone.cloud.before = { if (it == "upload") holdUp.pass() }
        lateinit var screen: Job
        holdUp.during({ phone.backups.backUpIfDue() }) {
            screen = launch { phone.backups.disconnect() }
            runCurrent()
            screen.cancel()
        }
        screen.join()
        assertFalse(phone.state().on)
        assertNull(phone.state().account)
        assertNull(phone.state().lastSuccess)
        assertNull(phone.jobs.backup)
    }

    @Test
    fun theJobFollowsTheChoices() = runTest {
        val phone = connectedPhone()
        phone.choose { it.copy(wifiOnly = false) }
        assertEquals(BackgroundJob.Backup(wifiOnly = false), phone.jobs.backup)
        phone.choose { it.copy(frequency = BackupFrequency.Weekly) }
        assertEquals(BackgroundJob.Backup(wifiOnly = false), phone.jobs.backup)
        phone.choose { it.copy(frequency = BackupFrequency.ByHand) }
        assertNull(phone.jobs.backup)
        phone.choose { it.copy(frequency = BackupFrequency.Daily, wifiOnly = true) }
        assertEquals(BackgroundJob.Backup(wifiOnly = true), phone.jobs.backup)
        val scheduled = phone.jobs.scheduled.size
        phone.bus.dispatch(Command.ChangeSetting { it.copy(theme = ThemeMode.Night) })
        assertEquals(scheduled, phone.jobs.scheduled.size, "another setting is none of its business")
        phone.choose { it.copy(on = false) }
        assertNull(phone.jobs.backup)
    }

    // ---- restoring -----------------------------------------------------------------------------------------------

    private fun FakeBackupBackend.damage(change: (ByteArray) -> ByteArray) = stored.first().let { it.content = change(it.content) }

    private fun gzipped(text: String): ByteArray = Buffer().also { packed -> GzipSink(packed).buffer().use { it.writeUtf8(text) } }.readByteArray()

    @Test
    fun aDamagedBackupSaysSoAndLeavesNothing() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        val backup = phone.cloud.stored.first().backup
        val whole = phone.cloud.stored.first().content
        val damages = mapOf<String, (ByteArray) -> ByteArray>(
            "cut off" to { it.copyOf(it.size / 2) },
            "empty" to { ByteArray(0) },
            "not gzip" to { "hello".encodeToByteArray() },
            "a flipped bit" to { bytes -> bytes.copyOf().also { it[bytes.size / 2] = (it[bytes.size / 2].toInt() xor 1).toByte() } },
            "half an export" to { gzipped("""{"format":"stash-export","version":1,"items":[""") },
            "another app's links" to { gzipped("https://example.com/a\nhttps://example.com/b") },
        )
        for ((what, damage) in damages) {
            phone.cloud.damage { damage(whole) }
            assertEquals(ImportCheck.Unreadable, phone.backups.open(backup), what)
            assertEquals(emptyList(), phone.leftovers(), what)
        }
        assertEquals(listOf("first"), phone.itemIds())
    }

    @Test
    fun aBackupOfANewerVersionIsRefusedWithoutDownloadingIt() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        val backup = phone.cloud.stored.first().backup
        phone.cloud.calls.clear()
        val newer = backup.copy(facts = backup.facts.copy(formatVersion = StashExportFormat.VERSION + 1))
        assertEquals(ImportCheck.NewerVersion, phone.backups.open(newer))
        assertEquals(emptyList(), phone.cloud.calls)

        phone.cloud.damage { gzipped("""{"format":"stash-export","version":2,"items":{"new":"shape"}}""") }
        assertEquals(ImportCheck.NewerVersion, phone.backups.open(backup), "also when only the file says so")
    }

    @Test
    fun aBackupThatIsGoneOrBreaksOffIsAFailureNotADamagedOne() = runTest {
        val phone = connectedPhone()
        phone.insert(*Array(200) { savedItem("more-$it") })
        phone.backups.backUpNow()
        val backup = phone.cloud.stored.first().backup
        phone.cloud.breaksAfter = 1_500
        assertEquals(BackupProblem.Offline, problemOf { phone.backups.open(backup) })
        assertEquals(emptyList(), phone.leftovers())
        assertEquals(BackupProblem.Missing, problemOf { phone.backups.open(StoredBackup("no such", backup.facts)) })
        assertNull(phone.state().lastFailure, "that says nothing about backing up")
    }

    @Test
    fun aRestoredBackupLeavesNoCopyInTheCache() = runTest {
        val old = connectedPhone()
        old.backups.backUpNow()
        val new = phone(old.cloud)
        val offer = assertNotNull(new.backups.connect()?.offer)
        val content = assertIs<ImportCheck.Ready>(new.backups.open(offer)).content
        assertEquals(1, content.linkCount)
        assertEquals(emptyList(), new.itemIds(), "nothing is written before the user says so")
        assertEquals(ImportResult.Done(imported = 1, alreadyThere = 0), new.backups.restore(content))
        assertEquals(listOf("first"), new.itemIds())
        assertEquals(emptyList(), new.leftovers())
    }

    @Test
    fun noBackupStartsWhileOneIsRestored() = runTest {
        val phone = connectedPhone()
        phone.backups.backUpNow()
        val content = assertIs<ImportCheck.Ready>(phone.backups.open(phone.cloud.stored.first().backup)).content
        val holdUp = HoldUp()
        phone.beforeRestore = holdUp::pass
        phone.clock.advanceBy(1.days)
        phone.settings.update { it.copy(theme = ThemeMode.Night) }
        phone.cloud.calls.clear()
        lateinit var due: Deferred<Boolean>
        holdUp.during({ phone.backups.restore(content) }) {
            due = async { phone.backups.backUpIfDue() }
            runCurrent()
            assertEquals(emptyList(), phone.cloud.calls, "half a restored shelf is not worth a backup")
        }
        assertTrue(due.await())
        assertEquals(2, phone.cloud.ids.size, "it waited for the whole one")
    }

    /** Two backups of another phone, the newest with [links] links, the older with one more that was removed since. */
    private suspend fun TestScope.cloudWithTwoBackups(links: Int): FakeBackupBackend {
        val other = connectedPhone()
        other.insert(savedItem("only-in-the-older", addedAt = FIXTURE_NOW - 20.days))
        other.backups.backUpNow()
        other.bus.dispatch(Command.Remove(ItemId("only-in-the-older")))
        other.insert(*Array(links - 1) { savedItem("newer-$it", addedAt = FIXTURE_NOW - 10.days) })
        other.backups.backUpNow()
        return other.cloud
    }

    @Test
    fun openingAnotherBackupWaitsForTheRestoreThatIsStillRunning() = runTest {
        val cloud = cloudWithTwoBackups(links = 1_200)
        val (newest, older) = cloud.stored.map { it.backup }
        val phone = phone(cloud)
        val content = assertIs<ImportCheck.Ready>(phone.backups.open(newest)).content
        val holdUp = HoldUp()
        phone.beforeRestore = holdUp::pass
        lateinit var other: Deferred<ImportCheck>
        val restored = holdUp.during({ phone.backups.restore(content) }) { screen ->
            screen.cancel() // The user left Settings, came back and picked another backup.
            assertEquals(BackupWork.Restoring, phone.backups.work.value, "so that the rows wait")
            other = async { phone.backups.open(older) }
            runCurrent()
        }
        assertTrue(restored.isCancelled)
        assertEquals(1_200, phone.itemIds().count { phone.item(it)?.deletedAt == null }, "the first restore finished, and from its own file")
        val ready = assertIs<ImportCheck.Ready>(other.await())
        assertEquals(2, ready.content.linkCount)
        phone.beforeRestore = {}
        assertIs<ImportResult.Done>(phone.backups.restore(ready.content))
        assertEquals(emptyList(), phone.leftovers())
    }

    @Test
    fun aBackupWhoseFileAnotherOneReplacedIsNotRestoredFromIt() = runTest {
        val cloud = cloudWithTwoBackups(links = 3)
        val (newest, older) = cloud.stored.map { it.backup }
        val phone = phone(cloud)
        val first = assertIs<ImportCheck.Ready>(phone.backups.open(newest)).content
        val second = assertIs<ImportCheck.Ready>(phone.backups.open(older)).content
        assertEquals(ImportResult.Failed, phone.backups.restore(first))
        assertEquals(emptyList(), phone.itemIds())
        assertEquals(ImportResult.Done(imported = 2, alreadyThere = 0), phone.backups.restore(second))
    }
}
