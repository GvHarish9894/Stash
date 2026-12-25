package com.techgv.stash.core.data

import androidx.room.Room
import app.cash.turbine.test
import com.techgv.stash.core.database.StashDatabase
import com.techgv.stash.core.database.buildStashDatabase
import com.techgv.stash.core.database.toEntity
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandDecider
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.IdGenerator
import com.techgv.stash.core.domain.Rejection
import com.techgv.stash.core.domain.ShelfFilter
import com.techgv.stash.core.domain.ShelfSelection
import com.techgv.stash.core.domain.UuidV7Generator
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.Operation
import com.techgv.stash.core.model.OperationPayload
import com.techgv.stash.core.model.OperationType
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import com.techgv.stash.core.model.lifecycleStamps
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.savedItem
import com.techgv.stash.core.testing.scaleItems
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** The bulk archive of a selection, its count and its Undo, over the real database. */
class ArchiveSelectionTest {
    private val earlier = FIXTURE_NOW - 10.days

    /** The bus with the ids the app uses: a batch relies on them rising, which the sequential test ids do not ("id-10" < "id-2"). */
    private fun TestData.bus(ids: IdGenerator = UuidV7Generator) =
        StashCommandBus(database, settings, CommandDecider(ids), clock, zones, effects)

    private suspend fun StashCommandBus.archive(selection: ShelfSelection) =
        assertIs<DispatchResult.Done>(dispatch(Command.ArchiveSelection(selection)))

    private suspend fun StashCommandBus.undo(done: DispatchResult.Done) = dispatch(Command.UndoBatch(assertNotNull(done.undoBatch)))

    private fun selected(vararg ids: String) = ShelfSelection(ids = ids.map(::ItemId).toSet())

    private fun all(filter: ShelfFilter = ShelfFilter.All) = ShelfSelection(filter, allUntil = FIXTURE_NOW)

    private suspend fun TestData.onShelf() = strings("SELECT id FROM saved_item WHERE deleted_at IS NULL AND archived_at IS NULL ORDER BY id")

    @Test
    fun theTappedLinksGoToTheArchiveWithOneOperationEachAndOneRefresh() = runTest {
        val data = TestData(this)
        val a = savedItem("a", addedAt = earlier)
        val b = savedItem("b", ItemLifecycle.Read, addedAt = earlier)
        val gone = savedItem("gone", ItemLifecycle.Archived, addedAt = earlier)
        val kept = savedItem("kept", addedAt = earlier)
        data.insert(a, b, gone, kept)

        val done = data.bus().archive(selected("a", "b", "gone", "never-there"))
        data.settle()

        assertEquals(2, done.affected)
        assertEquals(a.copy(archivedAt = FIXTURE_NOW, updatedAt = FIXTURE_NOW), data.item("a"))
        assertEquals(b.copy(archivedAt = FIXTURE_NOW, updatedAt = FIXTURE_NOW), data.item("b"))
        assertEquals(gone, data.item("gone"), "already in the archive: its date stays")
        assertEquals(kept, data.item("kept"))
        assertEquals(
            listOf(a, b).map { it.id to OperationPayload.Lifecycle(it.lifecycleStamps, it.copy(archivedAt = FIXTURE_NOW).lifecycleStamps) },
            data.operations().map { it.itemId to it.payload },
        )
        assertEquals(setOf(OperationType.Archive), data.operations().map { it.type }.toSet())
        assertEquals(1, data.scheduler.applyCount, "one re-plan for the whole batch")
        assertEquals(1, data.widget.published.size)
        assertEquals(DispatchResult.Rejected(Rejection.NothingToApply), data.bus().dispatch(Command.ArchiveSelection(selected("a", "gone"))))
    }

    @Test
    fun selectAllTakesWhatEachFilterShowsExceptWhatWasTakenOut() = runTest(timeout = 5.minutes) {
        val items = scaleItems(1_500)
        val source = items.groupingBy { it.sourceKey }.eachCount().maxBy { it.value }.key
        for (filter in listOf(ShelfFilter.All, ShelfFilter.Unread, ShelfFilter.Source(source))) {
            val data = TestData(this)
            data.insert(*items.toTypedArray())
            // Some taken out, one put back, and tapped ones that the filter does not show any more.
            val covered = items.filter(all(filter)::covers)
            val others = items.filter { it.isOnShelf && it !in covered }.take(3)
            var selection = all(filter)
            for (item in covered.take(7)) selection = selection.with(item.id, false)
            for (item in others + covered.first()) selection = selection.with(item.id, true)
            val expected = items.filter(selection::covers).map { it.id.value }.sorted()
            assertEquals(covered.size - 6, expected.size, "$filter")

            assertEquals(expected.size, data.items.observeSelectedCount(selection).first(), "$filter: the count")
            val done = data.bus().archive(selection)

            assertEquals(expected.size, done.affected, "$filter")
            assertEquals(items.filter { it.isOnShelf }.map { it.id.value }.sorted() - expected.toSet(), data.onShelf(), "$filter: what stays")
            assertEquals(expected, data.operations().map { it.itemId.value }.sorted(), "$filter")
            assertEquals(0, data.items.observeSelectedCount(selection).first(), "$filter: nothing of it is left")
            data.close()
        }
    }

    @Test
    fun linksThatArriveAfterSelectAllStayOnTheShelf() = runTest {
        for (filter in listOf(ShelfFilter.All, ShelfFilter.Unread, ShelfFilter.Source("example.com"))) {
            val data = TestData(this)
            data.insert(savedItem("a", addedAt = earlier), savedItem("b", addedAt = earlier, url = "https://example.com/b"), savedItem("c", addedAt = FIXTURE_NOW))
            val selection = all(filter)
            data.clock.advanceBy(1.minutes)
            data.save("https://example.com/new") // id-1
            data.save("https://example.com/b") // already there: moved to the top, unread
            assertEquals(4, data.items.observeSelectedCount(selection.copy(allUntil = data.clock.now)).first(), "$filter shows all four")

            assertEquals(2, data.items.observeSelectedCount(selection).first(), "$filter")
            assertEquals(2, data.bus().archive(selection).affected, "$filter")

            assertEquals(listOf("b", "id-1"), data.onShelf(), "$filter")
            data.close()
        }
    }

    @Test
    fun moreTappedLinksThanSqliteBindsAreCountedAndArchived() = runTest {
        val data = TestData(this)
        data.insert(*List(40) { savedItem("item-$it", addedAt = earlier) }.toTypedArray())
        // SQLite binds at most 32,766 values. The first and last of these are on the shelf, those between never were.
        val many = List(20) { ItemId("item-$it") } + List(33_000) { ItemId("other-$it") } + List(10) { ItemId("item-${it + 20}") }

        val tapped = ShelfSelection(ids = many.toSet())
        assertEquals(30, data.items.observeSelectedCount(tapped).first())
        val takenOut = all().copy(except = many.toSet())
        assertEquals(10, data.items.observeSelectedCount(takenOut).first())

        assertEquals(10, data.bus().archive(takenOut).affected)
        assertEquals(30, data.bus().archive(tapped).affected)
        assertEquals(emptyList(), data.onShelf())
    }

    @Test
    fun theCountFollowsTheShelf() = runTest {
        val data = TestData(this)
        data.insert(savedItem("a", addedAt = earlier), savedItem("b", addedAt = earlier), savedItem("c", ItemLifecycle.Read, addedAt = earlier))
        val tapped = selected("a", "c")
        val unread = all(ShelfFilter.Unread)
        data.items.observeSelectedCount(tapped).test {
            assertEquals(2, awaitItem())
            data.bus.dispatch(Command.Archive(ItemId("c")))
            assertEquals(1, awaitItem())
            data.bus.dispatch(Command.Archive(ItemId("b"))) // not selected: no news
            data.bus.dispatch(Command.Remove(ItemId("a")))
            assertEquals(0, awaitItem())
        }
        data.items.observeSelectedCount(unread).test {
            assertEquals(0, awaitItem())
            data.clock.advanceBy(1.minutes)
            data.save("https://example.com/later")
            data.settle()
            expectNoEvents()
        }
    }

    @Test
    fun undoBringsBackEveryLinkWithItsDates() = runTest {
        val data = TestData(this)
        // Three chunks, each with its own dates, read and unread.
        val items = List(1_300) { n ->
            savedItem("item-${n.toString().padStart(4, '0')}", if (n % 3 == 0) ItemLifecycle.Read else ItemLifecycle.Unread, addedAt = earlier - n.minutes)
        }
        data.insert(*items.toTypedArray())
        val bus = data.bus()

        val done = bus.archive(all())
        data.settle()
        assertEquals(1_300, done.affected)
        assertEquals(emptyList(), data.onShelf())

        data.clock.advanceBy(5.minutes)
        val plans = data.scheduler.applyCount
        val published = data.widget.published.size
        assertEquals(DispatchResult.Done(affected = 1_300), bus.undo(done))
        data.settle()

        for (item in items) assertEquals(item.copy(updatedAt = data.clock.now), data.item(item.id.value))
        assertEquals(1_300, data.operations().count { it.type == OperationType.Undo })
        assertEquals(plans + 1, data.scheduler.applyCount)
        assertEquals(published + 1, data.widget.published.size)
        assertEquals(DispatchResult.Rejected(Rejection.UndoConflict), bus.undo(done), "not twice")
    }

    @Test
    fun undoLeavesLinksThatChangedSinceAndSaysHowManyCameBack() = runTest {
        val data = TestData(this)
        val items = listOf("back", "deleted", "opened", "restored", "shared").map { savedItem(it, addedAt = earlier, url = "https://example.com/$it") }
        data.insert(*items.toTypedArray())
        val bus = data.bus()
        val done = bus.archive(all())
        data.clock.advanceBy(1.minutes)
        bus.dispatch(Command.Delete(ItemId("deleted")))
        bus.dispatch(Command.OpenItem(ItemId("opened")))
        bus.dispatch(Command.Restore(ItemId("restored")))
        data.save("https://example.com/shared")
        val changed = listOf("deleted", "opened", "restored", "shared").map { data.item(it) }
        data.clock.advanceBy(1.minutes)

        assertEquals(DispatchResult.Done(affected = 1), bus.undo(done))

        assertEquals(items.first().copy(updatedAt = data.clock.now), data.item("back"))
        assertEquals(changed, listOf("deleted", "opened", "restored", "shared").map { data.item(it) })
    }

    @Test
    fun undoLeavesArchivesFromJustBeforeAndAfterTheBatch() = runTest {
        val data = TestData(this)
        // The clock stands still: every operation has the same time.
        data.insert(*List(6) { savedItem("item-$it", addedAt = earlier) }.toTypedArray())
        val bus = data.bus()
        bus.dispatch(Command.Archive(ItemId("item-0")))
        val done = bus.archive(selected("item-1", "item-2", "item-3"))
        bus.dispatch(Command.Archive(ItemId("item-4")))
        val after = bus.archive(selected("item-5"))

        assertEquals(DispatchResult.Done(affected = 3), bus.undo(done))

        assertEquals(listOf("item-1", "item-2", "item-3"), data.onShelf())
        assertEquals(DispatchResult.Done(affected = 1), bus.undo(after), "a batch of one")
    }

    @Test
    fun undoLeavesAnOperationThatAnEarlierRunMadeWithItsClockAhead() = runTest {
        val data = TestData(this)
        data.insert(savedItem("a", addedAt = earlier), savedItem("b", addedAt = earlier))
        val bus = data.bus()
        val done = bus.archive(all())
        // Yesterday the clock was a day ahead: that archive's id, made of its time, sorts between the batch's.
        val then = FIXTURE_NOW - 1.days
        val before = savedItem("old", addedAt = earlier)
        val old = before.copy(archivedAt = then, updatedAt = then)
        val between = done.undoBatch!!.firstOpId + "0"
        data.insert(old)
        data.database.operationDao().insert(
            listOf(Operation(between, old.id, OperationType.Archive, OperationPayload.Lifecycle(before.lifecycleStamps, old.lifecycleStamps), then).toEntity()),
        )
        assertTrue(between > done.undoBatch!!.firstOpId && between < done.undoBatch!!.lastOpId)

        assertEquals(DispatchResult.Done(affected = 2), bus.undo(done))

        assertEquals(old, data.item("old"))
    }

    @Test
    fun undoLeavesArchivesThatRacedWithTheBatch() = runTest(timeout = 5.minutes) {
        repeat(10) { round ->
            // Real threads and the IO dispatcher, so the commands genuinely race. Not closed, as in StashCommandBusTest.
            val data = TestData(this, Room.inMemoryDatabaseBuilder<StashDatabase>().buildStashDatabase())
            val ids = List(60) { "item-${it.toString().padStart(2, '0')}" }
            data.insert(*ids.map { savedItem(it, addedAt = earlier) }.toTypedArray())
            val bus = data.bus()

            val (batch, singles) = withContext(Dispatchers.Default) {
                val singles = ids.filterIndexed { n, _ -> n % 5 == 0 }.map { id -> async { id.takeIf { bus.dispatch(Command.Archive(ItemId(id))) is DispatchResult.Done } } }
                val batch = async { bus.archive(all()) }
                batch.await() to singles.awaitAll().filterNotNull()
            }
            assertEquals(ids.size, batch.affected + singles.size, "round $round: each link archived once")

            assertEquals(DispatchResult.Done(affected = batch.affected), bus.undo(batch), "round $round")

            assertEquals(ids - singles.toSet(), data.onShelf(), "round $round")
        }
    }

    @Test
    fun aFailureHalfwayArchivesNothing() = runTest {
        val data = TestData(this)
        val items = List(1_300) { savedItem("item-${it.toString().padStart(4, '0')}", addedAt = earlier) }
        data.insert(*items.toTypedArray())
        var made = 0
        // The 900th operation, in the second chunk, takes an id that is in the log already.
        val bus = data.bus { "op-${(if (++made == 900) 1 else made).toString().padStart(4, '0')}" }

        assertEquals(DispatchResult.Rejected(Rejection.StorageFailure), bus.dispatch(Command.ArchiveSelection(all())))
        data.settle()

        assertEquals(1_300, data.onShelf().size)
        assertEquals(emptyList(), data.operations())
        assertTrue(data.widget.published.isEmpty(), "no refresh for a rejected command")
    }

    /** Decision D13, like every other command that changes the unread count. */
    @Test
    fun theUnreadCountReachingZeroIsRememberedAndTheUndoTakesItBack() = runTest {
        suspend fun TestData.since() = database.appStateDao().unreadZeroSince()
        suspend fun TestData.days() = database.streakDayDao().all()
        for ((undoneAfter, restDays) in listOf(1.hours to emptyList(), 1.days to listOf(StreakDay(LocalDate(2026, 11, 12), null)))) {
            val data = TestData(this)
            data.insert(savedItem("a", addedAt = earlier), savedItem("b", addedAt = earlier), savedItem("read", ItemLifecycle.Read, addedAt = earlier))
            val bus = data.bus()
            bus.archive(selected("a", "read"))
            assertNull(data.since(), "one unread is left")
            val done = bus.archive(all())
            assertEquals(FIXTURE_NOW, data.since())

            data.clock.advanceBy(undoneAfter)
            bus.undo(done)

            assertNull(data.since(), "something is unread again")
            assertEquals(restDays, data.days(), "a day that ended with nothing unread was a rest day")
            data.close()
        }
    }
}
