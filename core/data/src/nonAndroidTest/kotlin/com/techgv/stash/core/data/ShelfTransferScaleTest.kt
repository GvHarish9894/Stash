package com.techgv.stash.core.data

import com.techgv.stash.core.database.toModel
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.UuidV7Generator
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.testing.TestClock
import com.techgv.stash.core.testing.scaleItems
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import okio.buffer
import okio.use
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.measureTimedValue

/**
 * Export, check and import at the scale target (50,000 items), through a real file. The times are printed; the bound
 * only catches a gross regression, since a shared CI runner and the iOS simulator are many times slower than a desktop
 * JVM (target there: under 30 s each).
 */
class ShelfTransferScaleTest {
    private val path: Path = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "stash-export-${Random.nextLong().toULong()}.json"
    private val report = StringBuilder()

    @AfterTest
    fun tearDown() {
        FileSystem.SYSTEM.delete(path)
        println(report)
    }

    private val TestData.transfer
        get() = StashShelfTransfer(database, settings, LinkImporter(database, UuidV7Generator, clock, zones), clock, zones, effects, sync, appScope)

    private inner class ExportedFile : PickedFile {
        override val name = path.name

        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) = FileSystem.SYSTEM.source(path).buffer().use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                onBytes(buffer.copyOf(count))
            }
        }
    }

    @Test
    fun fiftyThousandItemsGoOutAndComeBack() = runTest(timeout = 15.minutes) {
        val items = scaleItems()
        val links = items.count { it.deletedAt == null }
        // Some of the items were archived or deleted after the fixture's "now": this is after all of them.
        val now = items.maxOf { it.updatedAt }
        val old = TestData(this, clock = TestClock(now))
        items.chunked(500).forEach { old.insert(*it.toTypedArray()) }

        var largestPiece = 0
        val exported = timed("export") {
            FileSystem.SYSTEM.sink(path).buffer().use { file ->
                old.transfer.export("1") { bytes ->
                    largestPiece = maxOf(largestPiece, bytes.size)
                    file.write(bytes)
                }
            }
        }
        assertEquals(links, exported)
        val size = checkNotNull(FileSystem.SYSTEM.metadata(path).size)
        report.appendLine("  ${size / 1024} KB file, largest piece ${largestPiece / 1024} KB")
        assertTrue(largestPiece < size / 50, "written page by page")

        val new = TestData(this, clock = TestClock(now))
        val content = assertIs<ImportCheck.Ready>(timed("check") { new.transfer.check(ExportedFile()) }).content
        assertEquals(links, content.linkCount)
        assertEquals(ImportResult.Done(links, alreadyThere = 0), timed("import into an empty shelf") { new.transfer.import(content) })
        new.settle()
        val kept = items.filter { item -> item.deletedAt.let { it == null || it >= now - 30.days } }
        assertTrue(kept.size in links + 1..<items.size, "some deleted links are recent enough for the file, some are not")
        assertEquals(kept.sortedBy { it.id.value }, new.everyItem())
        assertEquals(old.items.observeSearchChips("zebracorn").first(), new.items.observeSearchChips("zebracorn").first())
        assertEquals(1, new.scheduler.applyCount)

        assertEquals(ImportResult.Done(0, alreadyThere = links), timed("import again, all already there") { new.transfer.import(content) })
        old.close()
        new.close()
    }

    private suspend fun TestData.everyItem(): List<SavedItem> = buildList {
        while (true) {
            val page = database.savedItemDao().exportPage(lastOrNull()?.id?.value.orEmpty(), Instant.fromEpochMilliseconds(0), 5_000)
            if (page.isEmpty()) break
            addAll(page.map { it.toModel() })
        }
    }

    private suspend fun <T> timed(name: String, bound: Duration = 5.minutes, block: suspend () -> T): T {
        val (value, took) = measureTimedValue { block() }
        report.appendLine("  ${took.inWholeMilliseconds} ms  $name")
        assertTrue(took < bound, "$name took $took")
        return value
    }
}
