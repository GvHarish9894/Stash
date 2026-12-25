package com.techgv.stash.core.data

import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.model.AutoArchivePeriod
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupPreferences
import com.techgv.stash.core.model.BackupProblem
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.network.createStashHttpClient
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakeDriveAccess
import com.techgv.stash.core.testing.FakePickedFile
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** From one phone's database through the export, gzip, the Drive client and back into another phone's database. */
class DriveBackupTest {
    private val drive = FakeDrive()
    private val directories = mutableListOf<Path>()

    @AfterTest
    fun deleteFiles() = directories.forEach { FileSystem.SYSTEM.deleteRecursively(it) }

    private fun TestScope.phone(access: FakeDriveAccess = FakeDriveAccess()) =
        TestData(this, backend = { settings -> DriveBackend(createStashHttpClient(drive.engine), access, settings) }).also {
            it.connectivity.unmetered = true
            FileSystem.SYSTEM.createDirectory(it.backupDirectory)
            directories += it.backupDirectory
        }

    /** A shelf with every state an item can be in, a streak, searches and settings. */
    private suspend fun TestScope.usedPhone(): TestData = phone().also {
        it.insert(
            savedItem("unread", addedAt = FIXTURE_NOW - 1.days, description = "हिंदी, “quotes”\n\"and\" \\ 📚", imageUrl = "https://img/1.jpg"),
            savedItem("pending", addedAt = FIXTURE_NOW - 2.days, readingMinutes = null, fetchStatus = FetchStatus.Pending),
            savedItem("read", ItemLifecycle.Read, addedAt = FIXTURE_NOW - 3.days),
            savedItem("archived", ItemLifecycle.Archived, addedAt = FIXTURE_NOW - 9.days),
            savedItem("deleted", ItemLifecycle.Deleted, addedAt = FIXTURE_NOW - 9.days),
        )
        for (back in 3 downTo 1) {
            it.clock.now = FIXTURE_NOW - back.days
            it.open("read")
        }
        it.clock.now = FIXTURE_NOW
        it.recentSearches.add("kotlin")
        it.bus.dispatch(Command.ChangeSetting { p -> p.copy(theme = ThemeMode.Night, autoArchive = AutoArchivePeriod.Off) })
    }

    /** Everything of a shelf that a restore can bring back; the backup's own choices belong to the phone. */
    private suspend fun TestData.everything() = listOf(
        itemIds().map { item(it)!! },
        database.streakDayDao().all(),
        database.appStateDao().unreadZeroSince(),
        recentSearches.observe().first(),
        settings.preferences.first().copy(backup = BackupPreferences()),
    )

    private suspend fun TestData.exportedFile(): ByteArray {
        val pieces = mutableListOf<ByteArray>()
        shelfTransfer.export("1.1.0") { pieces += it }
        return pieces.fold(ByteArray(0), ByteArray::plus)
    }

    private suspend fun TestData.importFile(file: ByteArray): ImportResult =
        shelfTransfer.import(assertIs<ImportCheck.Ready>(shelfTransfer.check(FakePickedFile(file))).content)

    private suspend fun TestData.restoreNewest(): ImportResult {
        backups.connect()
        return backups.restore(assertIs<ImportCheck.Ready>(backups.open(backups.list().first())).content)
    }

    @Test
    fun aRestoredBackupIsWhatTheExportFileWouldHaveBroughtAlsoToAUsedShelf() = runTest {
        val old = usedPhone()
        old.backups.connect()
        assertEquals(BackupResult.Done(links = 4), old.backups.backUpNow())
        val file = old.exportedFile()

        val empty: suspend TestData.() -> Unit = {}
        val used: suspend TestData.() -> Unit = {
            insert(
                savedItem("mine", addedAt = FIXTURE_NOW - 5.hours),
                // The same links under other ids, one changed later here and one earlier.
                savedItem("here-1", url = "https://example.com/unread", title = "Changed here", addedAt = FIXTURE_NOW - 2.days, updatedAt = FIXTURE_NOW),
                savedItem("here-2", url = "https://example.com/read", title = "Older here", addedAt = FIXTURE_NOW - 20.days),
            )
            recentSearches.add("mine")
        }
        for (shelf in listOf(empty, used)) {
            val byBackup = phone().also { it.shelf() }
            val byFile = phone().also { it.shelf() }
            val result = byBackup.restoreNewest()
            assertEquals(byFile.importFile(file), result)
            assertEquals(byFile.everything(), byBackup.everything())
        }
        val restored = phone().also { it.restoreNewest() }
        assertEquals(old.everything(), restored.everything(), "and an empty shelf gets back all there was")
    }

    @Test
    fun aRestoreKeepsTheLinksTheBackupDoesNotKnow() = runTest {
        val old = usedPhone()
        old.backups.connect()
        old.backups.backUpNow()
        val here = phone()
        val mine = List(3) { savedItem("mine-$it", addedAt = FIXTURE_NOW - it.days) }
        here.insert(*mine.toTypedArray())
        assertEquals(ImportResult.Done(imported = 4, alreadyThere = 0), here.restoreNewest())
        assertEquals<List<SavedItem?>>(mine, mine.map { here.item(it.id.value) })
    }

    /** As for an exported file: the newer change wins, so a backup is no undo for links removed on the same phone. */
    @Test
    fun aLinkRemovedAfterTheBackupStaysRemovedOnThatPhoneAndComesBackOnAnEmptyOne() = runTest {
        val phone = phone()
        phone.insert(savedItem("kept", addedAt = FIXTURE_NOW - 2.days), savedItem("removed", addedAt = FIXTURE_NOW - 2.days))
        phone.backups.connect()
        phone.backups.backUpNow()
        phone.bus.dispatch(Command.Remove(ItemId("removed")))

        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 1), phone.restoreNewest())
        assertEquals(ItemLifecycle.Deleted, phone.item("removed")?.lifecycle)
        assertEquals(ImportResult.Done(imported = 2, alreadyThere = 0), phone().restoreNewest())
    }

    @Test
    fun aTokenThatExpiredOnTheWayIsReplacedWithoutTheUser() = runTest {
        val access = FakeDriveAccess()
        val phone = phone(access)
        phone.insert(savedItem("a"))
        phone.backups.connect()
        // The next one it will hand out: refused, as an old one from the cache of Play services would be.
        val next = "token-${access.accounts.size + 2}"
        drive.refused += next
        assertEquals(BackupResult.Done(links = 1), phone.backups.backUpNow())
        assertEquals(listOf(next), access.rejected)
        assertEquals(setOf("reader@example.com"), access.accounts.toSet(), "always the account the user picked")
    }

    @Test
    fun aPermissionTakenAwayIsToldAndConnectingAgainGoesOn() = runTest {
        val access = FakeDriveAccess()
        val phone = phone(access)
        phone.insert(savedItem("a"))
        phone.backups.connect()
        access.granted = false
        assertEquals(BackupProblem.AccessLost, assertFailsWith<BackupException> { phone.backups.backUpNow() }.problem)
        assertEquals(BackupProblem.AccessLost, phone.settings.preferences.first().backup.lastFailure?.problem)

        assertNotNull(phone.backups.connect())
        assertNull(phone.settings.preferences.first().backup.lastFailure)
        assertTrue(phone.backups.backUpIfDue())
        assertEquals(1, drive.files.size)
    }

    @Test
    fun disconnectingRevokesTheAccessOfTheConnectedAccountAndLeavesTheFiles() = runTest {
        val access = FakeDriveAccess()
        val phone = phone(access)
        phone.insert(savedItem("a"))
        phone.backups.connect()
        phone.backups.backUpNow()
        phone.backups.disconnect()
        assertFalse(access.granted)
        assertEquals(1, drive.files.size)
        assertFalse(phone.settings.preferences.first().backup.on)
    }

    @Test
    fun noTokenIsEverStored() = runTest {
        val phone = usedPhone()
        phone.backups.connect()
        phone.backups.backUpNow()
        phone.bus.dispatch(Command.MarkRead(ItemId("unread")))
        phone.backups.backUpNow()
        assertFalse("token-" in phone.settings.preferences.first().toString())
        assertTrue(drive.files.values.none { "token-" in it.properties.toString() })
    }
}
