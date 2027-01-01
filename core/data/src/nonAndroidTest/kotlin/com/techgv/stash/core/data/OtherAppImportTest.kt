package com.techgv.stash.core.data

import androidx.paging.testing.asSnapshot
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.ImportCheck
import com.techgv.stash.core.domain.ImportContent
import com.techgv.stash.core.domain.ImportResult
import com.techgv.stash.core.domain.ImportSource
import com.techgv.stash.core.domain.SearchFilter
import com.techgv.stash.core.model.AutoArchivePeriod
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.platform.BackgroundJob
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakePickedFile
import com.techgv.stash.core.testing.SequenceIdGenerator
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Files of other apps, all SYNTHETIC, through [StashShelfTransfer] into the real database. */
class OtherAppImportTest {
    private val TestData.transfer
        get() = StashShelfTransfer(
            database, settings, LinkImporter(database, SequenceIdGenerator("imported"), clock, zones), clock, zones, effects, sync, appScope,
        )

    private suspend fun TestData.check(file: ByteArray) = transfer.check(FakePickedFile(file, "export"))

    private suspend fun TestData.content(text: String): ImportContent = assertIs<ImportCheck.Ready>(check(text.encodeToByteArray()), text).content

    private val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    // ---- the check -----------------------------------------------------------------------------------------------

    @Test
    fun eachKindOfFileIsRecognisedAndCounted() = runTest {
        val files = mapOf(
            "title,url,time_added,tags,status\nA,https://example.com/a,1600000000,x|y,unread\nB,https://example.com/a/,1,,unread\nC,mailto:c,1,,unread\n" to
                listOf(ImportSource.Pocket, 1, 1, 2),
            "<!DOCTYPE html><html><head><title>Pocket Export</title></head><body><h1>Unread</h1><a href=\"https://example.com/a\" time_added=\"1\" tags=\"\">A</a>" to
                listOf(ImportSource.Pocket, 1, 0, 0),
            "URL,Title,Selection,Folder,Timestamp\nhttps://example.com/a,A,,Unread,1\nhttps://example.com/b,B,,Later,1" to
                listOf(ImportSource.Instapaper, 2, 0, 1),
            "<!DOCTYPE NETSCAPE-Bookmark-file-1><DL><DT><H3>News</H3><DL><DT><A HREF=\"https://example.com/a\" ADD_DATE=\"1\">A</A></DL></DL>" to
                listOf(ImportSource.Bookmarks, 1, 0, 1),
            """[{"slug":"a","title":"A","url":"https://example.com/a","state":"Active","labels":["x"],"savedAt":"2024-10-29T16:30:11.000Z"}]""" to
                listOf(ImportSource.Omnivore, 1, 0, 1),
            "id,url,title\n1,https://example.com/a,A" to listOf(ImportSource.Text, 1, 0, 0),
            "Read https://example.com/a and https://example.com/b" to listOf(ImportSource.Text, 2, 0, 0),
            """{"roots":{"other":{"url":"https://example.com/a"}}}""" to listOf(ImportSource.Text, 1, 0, 0),
        )
        val data = TestData(this)
        for ((text, expected) in files) {
            val content = data.content(text)
            assertEquals(expected, listOf(content.source, content.linkCount, content.skipped, content.droppedLabels), text)
            assertEquals(null, content.exportedAt, text)
        }
        assertEquals(emptyList(), data.itemIds(), "a check writes nothing")
    }

    @Test
    fun aByteOrderMarkAndInvalidUtf8AreRead() = runTest {
        val file = "\uFEFFurl,time_added,title\nhttps://example.com/a,1600000000,caf".encodeToByteArray() + byteArrayOf(0xE9.toByte())
        val here = TestData(this)
        here.transfer.import(assertIs<ImportCheck.Ready>(here.check(file)).content)
        assertEquals("caf\uFFFD", here.item(here.itemIds().single())?.title)
    }

    /** [size] bytes that start with [head]; [read] counts what was handed over, in pieces of 64 KB. */
    private class LargeFile(private val head: ByteArray, private val size: Int) : PickedFile {
        override val name = null
        var read = 0

        override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
            read = 0
            while (read < size) {
                val piece = ByteArray(minOf(64 * 1024, size - read)) { 'x'.code.toByte() }
                if (read == 0) head.copyInto(piece)
                read += piece.size
                onBytes(piece)
            }
        }
    }

    @Test
    fun aFileOverTheLimitIsReadNoFurther() = runTest {
        val limit = 24 * 1024 * 1024
        val tooLarge = LargeFile("https://example.com/a ".encodeToByteArray(), 100 * 1024 * 1024)
        assertEquals(ImportCheck.TooLarge, TestData(this).transfer.check(tooLarge))
        assertEquals(limit + 64 * 1024, tooLarge.read)

        val largest = LargeFile("https://example.com/a ".encodeToByteArray(), limit)
        assertIs<ImportCheck.Ready>(TestData(this).transfer.check(largest))
    }

    @Test
    fun aZipOfAnySizeIsKnownFromItsFirstBytes() = runTest {
        val data = TestData(this)
        assertEquals(ImportCheck.Zip, data.check(zip + "part_000000.csv".encodeToByteArray()))
        val large = LargeFile(zip, 100 * 1024 * 1024)
        assertEquals(ImportCheck.Zip, data.transfer.check(large))
        assertEquals(64 * 1024, large.read)
        val byteByByte = object : PickedFile {
            override val name = null
            override suspend fun read(onBytes: suspend (ByteArray) -> Unit) = zip.forEach { onBytes(byteArrayOf(it)) }
        }
        assertEquals(ImportCheck.Zip, data.transfer.check(byteByByte))
    }

    @Test
    fun aFileThatFailsOnTheSecondReadIsUnreadable() = runTest {
        for (failure in listOf(IOException("the provider is gone"), CancellationException("the provider timed out"))) {
            var reads = 0
            val file = object : PickedFile {
                override val name = null
                override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
                    reads++
                    onBytes("url\n".encodeToByteArray())
                    if (reads == 2) throw failure
                }
            }
            assertEquals(ImportCheck.Unreadable, TestData(this).transfer.check(file), "$failure")
        }
    }

    // ---- check and import ----------------------------------------------------------------------------------------

    @Test
    fun aPocketFileMergesIntoTheShelf() = runTest {
        val here = TestData(this)
        val requested = CompletableDeferred<String>()
        here.network = { request ->
            requested.complete(request.url.toString())
            throw IOException("offline")
        }
        val mine = savedItem("mine", url = "https://example.com/mine", title = "My title", addedAt = FIXTURE_NOW - 2.days)
        val alsoMine = savedItem("alsoMine", url = "https://example.com/also", addedAt = FIXTURE_NOW - 2.days)
        here.insert(mine, alsoMine)
        val content = here.content(
            "title,url,time_added,tags,status\n" +
                "Zebracorn news,https://example.com/new?utm_source=pocket,1600000000,kotlin,unread\n" +
                "Zebracorn news again,https://example.com/new,1600000009,,unread\n" +
                "\"Zebracorn, archived\",https://example.com/old,1500000000,,archive\n" +
                "Another title,https://example.com/mine/,1400000000,,archive\n" +
                "Another title,https://example.com/also,1400000000,,unread\n",
        )
        assertEquals(4, content.linkCount, "the repeat is not counted")

        assertEquals(ImportResult.Done(imported = 2, alreadyThere = 2), here.transfer.import(content))
        here.settle()

        val items = here.itemIds().map { here.item(it)!! }.associateBy { it.normalizedUrl }
        assertEquals(4, items.size)
        with(items.getValue("https://example.com/new")) {
            assertEquals("Zebracorn news", title)
            assertEquals("https://example.com/new", url)
            assertEquals(Instant.fromEpochSeconds(1_600_000_000), addedAt)
            assertEquals(ItemLifecycle.Unread, lifecycle)
            assertEquals(FetchStatus.Pending, fetchStatus)
        }
        with(items.getValue("https://example.com/old")) {
            assertEquals("Zebracorn, archived", title)
            assertEquals(Instant.fromEpochSeconds(1_500_000_000), addedAt)
            assertEquals(ItemLifecycle.Archived, lifecycle)
            assertEquals(addedAt, readAt)
            assertEquals(addedAt, archivedAt, "the archive keeps Pocket's order")
            assertEquals(FetchStatus.Fetched, fetchStatus)
        }
        assertEquals(mine, items.getValue("https://example.com/mine"), "archived in Pocket, still unread here")
        assertEquals(alsoMine, items.getValue("https://example.com/also"))

        assertEquals(2, here.items.observeSearchChips("zebra").first().all)
        assertEquals("Zebracorn news", here.items.observeShelfSearch("news", SearchFilter.All).asSnapshot().single().item.title)
        assertEquals(1, here.scheduler.applyCount, "one re-plan")
        assertEquals(1, here.widget.published.size, "one widget update")
        assertEquals(emptyList<BackgroundJob>(), here.jobs.scheduled)
        // The fetchers keep their real dispatcher, which virtual time does not move.
        val first = withContext(Dispatchers.Default) { withTimeout(20.seconds) { requested.await() } }
        assertEquals("https://example.com/new", first, "the new unread link gets its details")
        assertTrue(here.requests.all { it == first }, "nothing is downloaded for the archive or for links that were here")

        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 4), here.transfer.import(content), "the links can be collected again")
    }

    @Test
    fun anUnreadLinkThatPocketArchivedLongAgoStaysOnTheShelf() = runTest {
        val here = TestData(this)
        val unread = savedItem("mine", url = "https://example.com/mine", addedAt = FIXTURE_NOW - 2.days)
        here.insert(unread)
        val content = here.content("title,url,time_added,tags,status\nPocket title,https://example.com/mine,1400000000,,archive\n")

        assertEquals(ImportResult.Done(imported = 0, alreadyThere = 1), here.transfer.import(content))
        here.bus.dispatch(Command.ApplyAutoArchive(AutoArchivePeriod.Days30))

        assertEquals(listOf("mine"), here.itemIds())
        assertEquals(unread, here.item("mine"))
    }

    @Test
    fun aLinkBothUnreadAndArchivedInOneFileIsArchivedInEitherOrder() = runTest {
        val rows = listOf("First,https://example.com/a,1500000000,,unread", "Second,https://example.com/a?utm_source=x,1400000000,,archive")
        for (order in listOf(rows, rows.reversed())) {
            val here = TestData(this)
            val content = here.content("title,url,time_added,tags,status\n" + order.joinToString("\n"))
            assertEquals(ImportResult.Done(imported = 1, alreadyThere = 0), here.transfer.import(content), "$order")
            val item = here.item(here.itemIds().single())!!
            assertEquals(ItemLifecycle.Archived, item.lifecycle, "$order")
            assertEquals(order.first().substringBefore(','), item.title, "the first listing gives the title")
        }
    }
}
