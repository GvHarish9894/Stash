package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.OperationType
import com.techgv.stash.core.model.SavedItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/** What a selection covers, and the bulk archive and Undo decided on it. */
class ShelfSelectionTest {
    private val unread = item("unread", T0 - 3.days, sourceKey = "Medium")
    private val read = item("read", T0 - 4.days, readAt = T0 - 1.days, sourceKey = "Medium")
    private val other = item("other", T0 - 5.days, sourceKey = "YouTube")
    private val archived = item("archived", T0 - 6.days, archivedAt = T0 - 2.days, sourceKey = "Medium")
    private val deleted = item("deleted", T0 - 7.days, deletedAt = T0 - 2.days, sourceKey = "Medium")
    private val items = listOf(unread, read, other, archived, deleted)

    private fun ShelfSelection.names(from: List<SavedItem> = items) = from.filter(::covers).map { it.id.value }

    private fun all(filter: ShelfFilter = ShelfFilter.All) = ShelfSelection(all = SelectAll(filter, T0))

    @Test
    fun tappedLinksAreSelectedUntilTheyAreTappedAgainOrLeaveTheShelf() {
        val two = ShelfSelection().with(unread.id, true).with(other.id, true)
        assertEquals(listOf("unread", "other"), two.names())
        assertEquals(listOf("other"), two.with(unread.id, false).names())
        assertEquals(two, two.with(unread.id, false).with(unread.id, true))
        assertEquals(emptyList(), ShelfSelection(ids = setOf(archived.id, deleted.id)).names(), "no longer on the shelf")
        assertEquals(listOf("unread", "other"), two.names(items.map { if (it == unread) it.copy(readAt = T0) else it }), "still the same link when it was read")
    }

    @Test
    fun selectAllCoversWhatTheFilterShows() {
        assertEquals(listOf("unread", "read", "other"), all().names())
        assertEquals(listOf("unread", "other"), all(ShelfFilter.Unread).names())
        assertEquals(listOf("unread", "read"), all(ShelfFilter.Source("Medium")).names())
        // The same links the shelf lists under each filter.
        for (filter in listOf(ShelfFilter.All, ShelfFilter.Unread, ShelfFilter.Source("Medium"))) {
            val shown = ShelfQuery.shelf(items, ShelfQuerySpec(filter), T0, KOLKATA).rows.filterIsInstance<ShelfRow.Card>().map { it.item.id.value }
            assertEquals(shown, all(filter).names(), "$filter")
            assertEquals(shown.size, ShelfQuery.chipCounts(items.filter { it.isOnShelf }).count(filter), "$filter")
        }
        assertEquals(0, ShelfQuery.chipCounts(items).count(ShelfFilter.Source("no chip")))
    }

    @Test
    fun cardsAreTakenOutOfSelectAllAndPutBack() {
        val without = all().with(read.id, false).with(other.id, false)
        assertEquals(listOf("unread"), without.names())
        assertEquals(setOf(read.id, other.id), without.except, "named are the exceptions, not the rest")
        assertEquals(listOf("unread", "read"), without.with(read.id, true).names())
    }

    @Test
    fun linksThatArriveAfterSelectAllAreNotPartOfItButCanBeTapped() {
        val saved = item("saved", T0 + 1.minutes)
        val sharedAgain = other.copy(addedAt = T0 + 1.minutes)
        val now = listOf(unread, read, sharedAgain, saved)
        assertEquals(listOf("unread", "read"), all().names(now))
        assertEquals(listOf("unread", "read", "saved"), all().with(saved.id, true).names(now))
        assertEquals(listOf("unread", "read"), all().with(saved.id, true).with(saved.id, false).names(now))
        // One taken out and then shared again stays out.
        assertEquals(listOf("unread", "read"), all().with(other.id, false).names(now))
    }

    @Test
    fun aLinkThatNoLongerPassesTheFilterLeavesSelectAll() {
        val readMeanwhile = unread.copy(readAt = T0 + 1.minutes)
        assertEquals(emptyList(), all(ShelfFilter.Unread).names(listOf(readMeanwhile)))
        assertEquals(listOf("unread"), all(ShelfFilter.Unread).with(unread.id, true).names(listOf(readMeanwhile)), "unless it was tapped")
    }

    // ---- the bulk archive and its Undo -------------------------------------------------------------------------

    private val decider = CommandDecider(SequentialIds())

    private fun archive(selection: ShelfSelection, from: List<SavedItem> = items) =
        assertIs<Decision.Applied>(decider.archiveSelection(from, selection, T0 + 1.minutes))

    @Test
    fun theArchiveTakesWhatTheSelectionCoversWithOneOperationEach() {
        val done = archive(all().with(read.id, false))
        assertEquals(listOf(unread, other).map { it.copy(archivedAt = T0 + 1.minutes, updatedAt = T0 + 1.minutes) }, done.items)
        assertEquals(listOf(unread.id, other.id), done.operations.map { it.itemId })
        assertEquals(setOf(OperationType.Archive), done.operations.map { it.type }.toSet())
        assertEquals(DispatchResult.Done(affected = 2, undoBatch = OperationBatch("op-1", "op-2")), DispatchResult.ofBulk(listOf(done)))
    }

    @Test
    fun anArchiveOverSeveralChunksIsOneBatch() {
        val chunks = listOf(listOf(unread), listOf(archived), listOf(read, other)).map { decider.archiveSelection(it, all(), T0 + 1.minutes) }
        assertEquals(DispatchResult.Done(affected = 3, undoBatch = OperationBatch("op-1", "op-3")), DispatchResult.ofBulk(chunks))
    }

    @Test
    fun aSelectionThatIsGoneArchivesNothing() {
        val gone = decider.archiveSelection(items, ShelfSelection(ids = setOf(archived.id, deleted.id, ItemId("never there"))), T0 + 1.minutes)
        assertEquals(Decision.Rejected(Rejection.NothingToApply), gone)
    }

    @Test
    fun undoingTheBatchPutsEveryStampBack() {
        val done = archive(all())
        val back = assertIs<Decision.Applied>(decider.undoBatch(done.operations, done.items, T0 + 2.minutes))
        assertEquals(listOf(unread, read, other).map { it.copy(updatedAt = T0 + 2.minutes) }, back.items)
        assertEquals(setOf(OperationType.Undo), back.operations.map { it.type }.toSet())
        assertNull((DispatchResult.ofBulk(listOf(back)) as DispatchResult.Done).undoBatch, "an Undo is not undone")
    }

    @Test
    fun undoingTheBatchLeavesAChangedADeletedAndAMissingItemAlone() {
        val fourth = item("fourth", T0 - 8.days)
        val done = archive(all(), items + fourth)
        val byId = done.items.associateBy { it.id }
        val now = listOf(
            byId.getValue(unread.id).copy(readAt = T0 + 90.minutes), // opened in the archive since
            byId.getValue(read.id).copy(deletedAt = T0 + 90.minutes),
            byId.getValue(fourth.id),
            // `other` is no longer in the database.
        )
        val back = assertIs<Decision.Applied>(decider.undoBatch(done.operations, now, T0 + 2.minutes))
        assertEquals(listOf(fourth.copy(updatedAt = T0 + 2.minutes)), back.items)
        assertEquals(ItemLifecycle.Unread, back.items.single().lifecycle)

        assertEquals(Decision.Rejected(Rejection.UndoConflict), decider.undoBatch(done.operations, now.take(2), T0 + 2.minutes))
        assertEquals(Decision.Rejected(Rejection.UndoConflict), decider.undoBatch(done.operations, back.items, T0 + 3.minutes), "not twice")
    }
}
