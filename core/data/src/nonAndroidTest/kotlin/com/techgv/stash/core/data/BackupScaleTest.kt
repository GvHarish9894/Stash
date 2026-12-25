package com.techgv.stash.core.data

import com.techgv.stash.core.domain.BackupResult
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.testing.TestClock
import com.techgv.stash.core.testing.scaleItems
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTimedValue

/**
 * 50,000 items out into the storage and back. The times are printed for information; a step's memory shows in the
 * largest piece that passes between the export, the storage and the import (`ShelfTransferScaleTest` covers the pages).
 */
class BackupScaleTest {
    private val directories = mutableListOf<Path>()

    @AfterTest
    fun deleteFiles() = directories.forEach { FileSystem.SYSTEM.deleteRecursively(it) }

    @Test
    fun fiftyThousandItemsAreBackedUpAndRestoredPieceByPiece() = runTest(timeout = 15.minutes) {
        val items = scaleItems()
        val links = items.count { it.deletedAt == null }
        val now = items.maxOf { it.updatedAt }
        val cloud = FakeBackupBackend()
        fun phone() = TestData(this, clock = TestClock(now), cloud = cloud).also {
            it.connectivity.unmetered = true
            FileSystem.SYSTEM.createDirectory(it.backupDirectory)
            directories += it.backupDirectory
        }
        val old = phone()
        items.chunked(500).forEach { old.insert(*it.toTypedArray()) }
        old.backups.connect()

        assertEquals(BackupResult.Done(links), timed("back up") { old.backups.backUpNow() })
        val stored = cloud.stored.single()
        println("  ${stored.content.size / 1024} KB stored")
        assertEquals(BackupResult.UpToDate, timed("nothing new, by hand") { old.backups.backUpNow() })
        old.clock.advanceBy(1.days)
        assertTrue(timed("nothing new, scheduled") { old.backups.backUpIfDue() })
        assertEquals(1, cloud.stored.size)

        val new = phone()
        val offer = assertNotNull(new.backups.connect()?.offer)
        assertEquals(links, offer.facts.links)
        val content = assertIs<ImportCheck.Ready>(timed("download and check") { new.backups.open(offer) }).content
        assertEquals(ImportResult.Done(links, alreadyThere = 0), timed("restore") { new.backups.restore(content) })
        assertTrue(cloud.largestPiece <= 64 * 1024 && cloud.largestPiece < stored.content.size / 20, "largest piece: ${cloud.largestPiece}")
        old.close()
        new.close()
    }

    private suspend fun <T> timed(name: String, block: suspend () -> T): T {
        val (value, took) = measureTimedValue { block() }
        println("  ${took.inWholeMilliseconds} ms  $name")
        assertTrue(took < 5.minutes, "$name took $took")
        return value
    }
}
