package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ContentType
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

class ImportMergeTest {
    private val device = item("device", addedAt = T0 - 5.days).copy(title = "Device copy", updatedAt = T0 - 2.days)
    private val older = item("file", addedAt = T0 - 5.days).copy(title = "File copy", updatedAt = T0 - 3.days)
    private val newer = older.copy(updatedAt = T0 - 1.days)

    private fun merge(existing: SavedItem, incoming: SavedItem) = ImportMerge.merge(existing, ImportLink.Full(incoming), incoming)

    @Test
    fun theCopyUpdatedLastWinsUnderTheDevicesId() {
        assertSame(device, merge(device, older))
        assertEquals(newer.copy(id = device.id), merge(device, newer))
    }

    @Test
    fun equallyNewCopiesKeepTheDevices() {
        assertSame(device, merge(device, older.copy(updatedAt = device.updatedAt)))
    }

    @Test
    fun readWinsOverUnreadWhicheverCopyIsNewer() {
        val readAt = T0 - 4.days
        assertEquals(device.copy(readAt = readAt), merge(device, older.copy(readAt = readAt)))
        assertEquals(newer.copy(id = device.id, readAt = readAt), merge(device.copy(readAt = readAt), newer))
        // Both read: the kept copy's own time stays.
        val both = device.copy(readAt = readAt)
        assertSame(both, merge(both, older.copy(readAt = readAt - 1.hours)))
    }

    @Test
    fun theKeptCopysProgressWinsAndTheOthersFillsAGap() {
        // The device's copy is kept.
        assertEquals(0.4f, merge(device.copy(readProgress = 0.4f), older.copy(readProgress = 0.8f)).readProgress)
        assertEquals(device.copy(readProgress = 0.8f), merge(device, older.copy(readProgress = 0.8f)))
        assertSame(device, merge(device, older))
        // The file's copy is kept.
        assertEquals(0.8f, merge(device.copy(readProgress = 0.4f), newer.copy(readProgress = 0.8f)).readProgress)
        assertEquals(newer.copy(id = device.id, readProgress = 0.4f), merge(device.copy(readProgress = 0.4f), newer))
        // Both rules at once.
        val readAt = T0 - 4.days
        assertEquals(device.copy(readAt = readAt, readProgress = 0.8f), merge(device, older.copy(readAt = readAt, readProgress = 0.8f)))
    }

    @Test
    fun aLinkFromAnotherAppHasNoProgress() {
        assertNull(assertNotNull(ImportMerge.newItem(ImportLink.Partial("https://example.com/a"), SequentialIds(), T0)).readProgress)
    }

    @Test
    fun aNewerTombstoneRemovesTheItemAndAnOlderOneDoesNot() {
        val removed = merge(device, newer.copy(deletedAt = newer.updatedAt))
        assertEquals(ItemLifecycle.Deleted, removed.lifecycle)
        assertEquals(device.id, removed.id)
        assertSame(device, merge(device, older.copy(deletedAt = older.updatedAt, readAt = older.updatedAt)), "a losing tombstone adds nothing, not even its read")
    }

    @Test
    fun aLinkRemovedHereStaysRemovedUnlessTheFileIsNewer() {
        val tombstone = device.copy(deletedAt = device.updatedAt)
        assertSame(tombstone, merge(tombstone, older.copy(readAt = older.updatedAt)))
        assertEquals(ItemLifecycle.Unread, merge(tombstone, newer).lifecycle)
    }

    @Test
    fun aPartialLinkNeverChangesAnItemTheDeviceHas() {
        val at = device.updatedAt
        val states = listOf(device, device.copy(readAt = at), device.copy(archivedAt = at), device.copy(readAt = at, archivedAt = at), device.copy(deletedAt = at))
        for (existing in states) for (archived in listOf(false, true)) {
            val link = ImportLink.Partial(device.url, "Pocket title", addedAt = T0, archived = archived)
            val incoming = assertNotNull(ImportMerge.newItem(link, SequentialIds("new"), T0))
            assertSame(existing, ImportMerge.merge(existing, link, incoming), "${existing.lifecycle}, archived there: $archived")
        }
    }

    @Test
    fun aFullItemIsAddedAsItIs() {
        assertEquals(older, ImportMerge.newItem(ImportLink.Full(older), SequentialIds(), T0))
    }

    @Test
    fun aPartialLinkIsBuiltLikeASave() {
        val link = ImportLink.Partial("https://youtu.be/dQw4w9WgXcQ?si=AbC", title = "  Spring physics ", addedAt = T0 - 400.days)
        val item = assertNotNull(ImportMerge.newItem(link, SequentialIds("new"), T0))

        val saved = CommandDecider(SequentialIds("new")).saveLink(
            existing = null,
            command = Command.SaveLink(assertNotNull(LinkCapturePolicy.captureUrl(link.url, link.title)), sourceApp = null),
            at = T0,
        ) as Decision.Applied
        assertEquals(saved.items.single().copy(addedAt = T0 - 400.days), item)
        assertEquals("https://youtu.be/dQw4w9WgXcQ", item.url)
        assertEquals("Spring physics", item.title)
        assertEquals("YouTube", item.sourceKey)
        assertEquals(ContentType.Video, item.contentType)
        assertEquals(FetchStatus.Pending, item.fetchStatus)
    }

    @Test
    fun aTimeInTheFutureCountsAsNow() {
        val later = T0 + 400.days
        val item = older.copy(addedAt = later, readAt = later, archivedAt = later, deletedAt = later, updatedAt = later)
        assertEquals(
            older.copy(addedAt = T0, readAt = T0, archivedAt = T0, deletedAt = T0, updatedAt = T0),
            ImportMerge.newItem(ImportLink.Full(item), SequentialIds(), T0),
        )
        val partial = assertNotNull(ImportMerge.newItem(ImportLink.Partial(older.url, addedAt = later, archived = true), SequentialIds(), T0))
        assertEquals(listOf<Instant?>(T0, T0, T0, T0), listOf(partial.addedAt, partial.readAt, partial.archivedAt, partial.updatedAt))
    }

    @Test
    fun anArchivedPartialLinkIsArchivedWhenItWasAdded() {
        val added = T0 - 400.days
        val item = assertNotNull(ImportMerge.newItem(ImportLink.Partial(older.url, addedAt = added, archived = true), SequentialIds(), T0))
        assertEquals(listOf<Instant?>(added, added, added), listOf(item.addedAt, item.readAt, item.archivedAt))
        assertEquals(T0, item.updatedAt)
    }

    @Test
    fun anArchivedPartialLinkIsReadAndFetchesNothing() {
        val item = assertNotNull(ImportMerge.newItem(ImportLink.Partial("http://example.com/a", archived = true), SequentialIds("new"), T0))
        assertEquals(ItemLifecycle.Archived, item.lifecycle)
        assertEquals(T0, item.readAt)
        assertEquals(T0, item.addedAt, "no date in the file: now")
        assertEquals("http://example.com/a", item.title, "no title in the file: the URL, as a save shows it")
        assertEquals(FetchStatus.Fetched, item.fetchStatus)
        assertEquals(ItemId("new-1"), item.id)
    }

    @Test
    fun aPartialLinkThatIsNotAWebAddressIsSkipped() {
        for (url in listOf("javascript:alert(1)", "about:blank", "file:///etc/hosts", "", "example.com/no-scheme")) {
            assertNull(ImportMerge.newItem(ImportLink.Partial(url), SequentialIds(), T0), url)
        }
    }

    @Test
    fun streakDaysOfBothShelvesAreKeptAndAReadBeatsARestDay() {
        fun day(n: Int) = LocalDate(2026, 11, n)
        val here = listOf(StreakDay(day(1), T0), StreakDay(day(2), null), StreakDay(day(3), T0), StreakDay(day(4), null))
        val file = listOf(StreakDay(day(2), T0 - 1.days), StreakDay(day(3), T0 - 2.days), StreakDay(day(1), null), StreakDay(day(5), null))
        assertEquals(
            listOf(StreakDay(day(1), T0), StreakDay(day(2), T0 - 1.days), StreakDay(day(3), T0), StreakDay(day(4), null), StreakDay(day(5), null)),
            ImportMerge.streakDays(here, file, today = day(6)).sortedBy { it.date },
        )
    }

    @Test
    fun streakDaysOfTheFileThatHaveNotComeYetAreDropped() {
        val today = LocalDate(2026, 11, 12)
        val file = (11..15).map { StreakDay(LocalDate(2026, 11, it), T0) }
        // Tomorrow can be a read made before travelling west, as in StreakEngine.
        assertEquals(file.take(3), ImportMerge.streakDays(emptyList(), file, today))
    }
}
