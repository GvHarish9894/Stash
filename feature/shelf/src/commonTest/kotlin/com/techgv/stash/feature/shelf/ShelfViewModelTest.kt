package com.techgv.stash.feature.shelf

import kotlin.time.Duration.Companion.seconds
import androidx.paging.testing.asSnapshot
import app.cash.turbine.test
import com.techgv.stash.core.designsystem.HapticKind
import com.techgv.stash.core.designsystem.component.ClipboardSuggestion
import com.techgv.stash.core.designsystem.component.ItemMenuAction
import com.techgv.stash.core.domain.Celebration
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.GroupLabel
import com.techgv.stash.core.domain.ItemRepository
import com.techgv.stash.core.domain.LinkCapturePolicy
import com.techgv.stash.core.domain.ManualLink
import com.techgv.stash.core.domain.Rejection
import com.techgv.stash.core.domain.ShelfFilter
import com.techgv.stash.core.domain.ShelfSelection
import com.techgv.stash.core.domain.SourceCount
import com.techgv.stash.core.domain.SwipeOutcome
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.OpenLinksIn
import com.techgv.stash.core.model.OperationType
import com.techgv.stash.core.model.ReminderLevel
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.StreakDay
import com.techgv.stash.core.model.SwipeAction
import com.techgv.stash.core.model.UserPreferences
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.FakeSettingsRepository
import com.techgv.stash.core.testing.TestClock
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class ShelfViewModelTest {
    private val scheduler = TestCoroutineScheduler()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher(scheduler))

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** A view model on the fakes; [state] and [effects] are collected from the start. Time is FIXTURE_NOW (10:00 UTC). */
    private class Shelf(
        val scope: TestScope,
        items: List<SavedItem>,
        preferences: UserPreferences = UserPreferences(),
        /** False when the test reads [vm]'s effects with Turbine: the effect channel has one consumer. */
        collectEffects: Boolean = true,
        /** How long the view model waits for each command. */
        commandTime: Duration = Duration.ZERO,
        /** How long after a change the count of the selection arrives. */
        countTime: Duration = Duration.ZERO,
    ) {
        val clock = TestClock()
        val repo = FakeItemRepository(items, clock)
        val settings = FakeSettingsRepository(preferences)
        val bus = FakeCommandBus(repo, settings)
        private val busyBus = object : CommandBus {
            override suspend fun dispatch(command: Command): DispatchResult {
                delay(commandTime)
                return bus.dispatch(command)
            }
        }
        private val lateCounts = object : ItemRepository by repo {
            override fun observeSelectedCount(selection: ShelfSelection) = repo.observeSelectedCount(selection).onEach { delay(countTime) }
        }
        val vm = ShelfViewModel(lateCounts, busyBus, settings, bus.streak, clock, repo.zones)
        val effects = mutableListOf<ShelfEffect>()

        init {
            scope.backgroundScope.launch { vm.state.collect {} }
            if (collectEffects) scope.backgroundScope.launch { vm.effects.collect { effects += it } }
            scope.runCurrent()
        }

        val state: ShelfState get() = vm.state.value

        fun send(intent: ShelfIntent) {
            vm.onIntent(intent)
            scope.runCurrent()
        }

        /** Lets the one-minute ticker run once. */
        fun tick() {
            scope.advanceTimeBy(1.minutes)
            scope.runCurrent()
        }

        fun item(id: String) = repo.items.value.single { it.id.value == id }
    }

    private fun shelfTest(
        items: List<SavedItem> = listOf(savedItem("a"), savedItem("b", addedAt = FIXTURE_NOW - 1.hours)),
        preferences: UserPreferences = UserPreferences(),
        commandTime: Duration = Duration.ZERO,
        countTime: Duration = Duration.ZERO,
        block: suspend TestScope.(Shelf) -> Unit,
    ) = runTest(scheduler) { block(Shelf(this, items, preferences, commandTime = commandTime, countTime = countTime)) }

    private fun at(time: String) = Instant.parse("2026-11-12T$time:00Z")

    // ---- state from the repositories -----------------------------------------------------------------------------

    @Test
    fun stateCarriesCountsSettingsAndStreak() = shelfTest(
        items = listOf(savedItem("a"), savedItem("b", lifecycle = ItemLifecycle.Read), savedItem("c", lifecycle = ItemLifecycle.Archived)),
    ) { shelf ->
        assertEquals(2, shelf.state.chips.all)
        assertEquals(1, shelf.state.chips.unread)
        assertEquals(1, shelf.state.archiveCount)
        assertNotNull(shelf.state.streak)
        assertTrue(shelf.state.showGestureTip)
        shelf.settings.preferences.value = UserPreferences(gestureTipDismissed = true)
        runCurrent()
        assertFalse(shelf.state.showGestureTip)
    }

    @Test
    fun rowsHaveHeadersAndSwipeOutcomesFromTheSettings() = shelfTest(
        items = listOf(savedItem("a"), savedItem("b", lifecycle = ItemLifecycle.Read, addedAt = FIXTURE_NOW - 30.hours)),
    ) { shelf ->
        val rows = shelf.vm.rows.asSnapshot()
        assertEquals(
            listOf(
                ShelfListRow.Header(GroupLabel.Today),
                ShelfListRow.Card(shelf.item("a"), startAction = SwipeOutcome.Remove, endAction = SwipeOutcome.MarkRead),
                ShelfListRow.Header(GroupLabel.Yesterday),
                ShelfListRow.Card(shelf.item("b"), startAction = SwipeOutcome.Remove, endAction = SwipeOutcome.MarkUnread),
            ),
            rows,
        )
        shelf.settings.preferences.value = UserPreferences(swipeStartAction = SwipeAction.Nothing, swipeEndAction = SwipeAction.Share)
        val changed = shelf.vm.rows.asSnapshot().filterIsInstance<ShelfListRow.Card>().first()
        assertEquals(SwipeOutcome.RubberBand, changed.startAction)
        assertEquals(SwipeOutcome.Share, changed.endAction)
    }

    // ---- chips (decision D5) -------------------------------------------------------------------------------------

    /** Sources s01..s14 with 2 items each, s01 newest; s15 has 1 item and gets no chip. */
    private val manySources = (1..14).flatMap { n ->
        val key = "s" + n.toString().padStart(2, '0')
        List(2) { k -> savedItem("$key-$k", sourceKey = key, addedAt = FIXTURE_NOW - (n * 2 + k).minutes) }
    } + savedItem("lonely", sourceKey = "s15", addedAt = FIXTURE_NOW - 1.hours)

    @Test
    fun twelveSourceChipsThenMoreAndASourceFromMoreFilters() = shelfTest(items = manySources) { shelf ->
        val chips = shelf.state.chips
        assertEquals((1..12).map { SourceCount("s" + it.toString().padStart(2, '0'), 2) }, chips.sources)
        assertEquals(listOf(SourceCount("s13", 2), SourceCount("s14", 2)), chips.more)

        shelf.send(ShelfIntent.OpenMoreSources)
        assertTrue(shelf.state.moreSourcesOpen)
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Source("s14")))
        assertFalse(shelf.state.moreSourcesOpen)
        assertEquals(ShelfFilter.Source("s14"), shelf.state.filter)
        val cards = shelf.vm.rows.asSnapshot().filterIsInstance<ShelfListRow.Card>()
        assertEquals(listOf("s14-0", "s14-1"), cards.map { it.item.id.value })
    }

    @Test
    fun aSelectedSourceThatDisappearsFallsBackToAll() = shelfTest(
        items = listOf(savedItem("a", sourceKey = "x"), savedItem("b", sourceKey = "x"), savedItem("c", sourceKey = "y")),
    ) { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Source("x")))
        assertEquals(ShelfFilter.Source("x"), shelf.state.filter)
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Remove))
        assertEquals(ShelfFilter.All, shelf.state.filter)
        assertEquals(listOf("b", "c"), shelf.vm.rows.asSnapshot().filterIsInstance<ShelfListRow.Card>().map { it.item.id.value }.sorted())
    }

    // ---- opening ---------------------------------------------------------------------------------------------------

    @Test
    fun openingRecordsTheReadOpensTheReaderAndCelebratesOncePerDay() = runTest(scheduler) {
        val shelf = Shelf(this, listOf(savedItem("a"), savedItem("b")), collectEffects = false)
        shelf.vm.effects.test {
            shelf.vm.onIntent(ShelfIntent.Open(ItemId("a")))
            assertEquals(ShelfEffect.OpenReader(ItemId("a"), markedRead = true), awaitItem())
            assertEquals(ShelfEffect.Celebrate(Celebration(from = 0, to = 1, milestone = null)), awaitItem())
            shelf.vm.onIntent(ShelfIntent.Open(ItemId("b")))
            assertEquals(ShelfEffect.OpenReader(ItemId("b"), markedRead = true), awaitItem())
            runCurrent()
            expectNoEvents()
        }
        assertEquals(listOf<Command>(Command.OpenItem(ItemId("a")), Command.OpenItem(ItemId("b"))), shelf.bus.dispatched)
        assertEquals(ItemLifecycle.Read, shelf.item("a").lifecycle)
    }

    @Test
    fun openingInTheBrowserToastsOnlyWhenTheBrowserShowedIt() = shelfTest(
        preferences = UserPreferences(openLinksIn = OpenLinksIn.Browser),
    ) { shelf ->
        shelf.send(ShelfIntent.Open(ItemId("a")))
        assertEquals(ShelfEffect.OpenInBrowser(shelf.item("a").url), shelf.effects.first())
        assertEquals(ItemId("a"), shelf.state.struckItemId)
        assertNull(shelf.state.toast)

        shelf.send(ShelfIntent.BrowserOpened(opened = true))
        assertEquals(ShelfToast.OpenedInBrowser, shelf.state.toast)
        advanceTimeBy(ShelfViewModel.TOAST_MILLIS + 1)
        assertNull(shelf.state.toast)
        assertNull(shelf.state.struckItemId)

        shelf.send(ShelfIntent.BrowserOpened(opened = false))
        assertEquals(ShelfToast.BrowserFailed, shelf.state.toast)
    }

    @Test
    fun aFailedReadStillOpensThePage() = shelfTest { shelf ->
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.Open(ItemId("a")))
        assertEquals(listOf<ShelfEffect>(ShelfEffect.OpenReader(ItemId("a"), markedRead = false)), shelf.effects)
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
    }

    @Test
    fun openingAMissingItemDoesNothing() = shelfTest { shelf ->
        shelf.send(ShelfIntent.Open(ItemId("gone")))
        assertEquals(emptyList<ShelfEffect>(), shelf.effects)
        assertEquals(emptyList<Command>(), shelf.bus.dispatched)
    }

    // ---- swipes, accessibility actions and undo -------------------------------------------------------------------

    @Test
    fun removingOffersUndoAndUndoBringsTheItemBack() = shelfTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Remove))
        val offer = assertNotNull(shelf.state.undo)
        assertEquals(OperationType.Remove, offer.type)
        assertEquals(ItemLifecycle.Deleted, shelf.item("a").lifecycle)

        shelf.send(ShelfIntent.Undo)
        assertNull(shelf.state.undo)
        assertEquals(Command.Undo(offer.opId), shelf.bus.dispatched.last())
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
    }

    @Test
    fun aNewerUndoableActionReplacesTheOfferAndAStaleDismissIsIgnored() = shelfTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Archive))
        val first = assertNotNull(shelf.state.undo)
        assertEquals(OperationType.Archive, first.type)
        shelf.send(ShelfIntent.Act(ItemId("b"), SwipeOutcome.Remove))
        val second = assertNotNull(shelf.state.undo)
        assertEquals(OperationType.Remove, second.type)

        shelf.send(ShelfIntent.DismissUndo(first.opId))
        assertEquals(second, shelf.state.undo)
        shelf.send(ShelfIntent.DismissUndo(second.opId))
        assertNull(shelf.state.undo)
    }

    @Test
    fun aRefusedActionShowsAToastAndOffersNoUndo() = shelfTest(preferences = UserPreferences(gestureTipDismissed = true)) { shelf ->
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Remove))
        assertNull(shelf.state.undo)
        assertEquals(ShelfToast.ActionFailed, shelf.state.toast)
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
    }

    @Test
    fun aRefusedUndoShowsAToast() = shelfTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Remove))
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.Undo)
        assertEquals(ShelfToast.ActionFailed, shelf.state.toast)
        assertEquals(ItemLifecycle.Deleted, shelf.item("a").lifecycle)
    }

    @Test
    fun markingReadStrikesCelebratesAndRetiresTheGestureTip() = shelfTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.MarkRead))
        assertEquals(ItemLifecycle.Read, shelf.item("a").lifecycle)
        assertEquals(ItemId("a"), shelf.state.struckItemId)
        assertEquals(listOf<ShelfEffect>(ShelfEffect.Celebrate(Celebration(0, 1, null))), shelf.effects)
        assertTrue(shelf.settings.preferences.value.gestureTipDismissed)
        assertNull(shelf.state.undo)

        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.MarkUnread))
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
        // The tip was already dismissed: no second settings write.
        assertEquals(1, shelf.bus.dispatched.count { it is Command.ChangeSetting })
    }

    @Test
    fun sharingAndRubberBandWriteNothing() = shelfTest { shelf ->
        shelf.send(ShelfIntent.DismissGestureTip)
        shelf.bus.dispatched.clear()
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.Share))
        shelf.send(ShelfIntent.Act(ItemId("a"), SwipeOutcome.RubberBand))
        val item = shelf.item("a")
        assertEquals(listOf<ShelfEffect>(ShelfEffect.Share(item.url, item.title)), shelf.effects)
        assertEquals(emptyList<Command>(), shelf.bus.dispatched)
    }

    @Test
    fun retryAsksForTheDetailsAgain() = shelfTest(items = listOf(savedItem("a", fetchStatus = FetchStatus.Failed))) { shelf ->
        shelf.send(ShelfIntent.Retry(ItemId("a")))
        assertEquals(listOf<Command>(Command.RetryMetadata(ItemId("a"))), shelf.bus.dispatched)
        assertEquals(FetchStatus.Pending, shelf.item("a").fetchStatus)
    }

    // ---- item menu ----------------------------------------------------------------------------------------------

    @Test
    fun menuActionsRunAndCloseTheMenu() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        assertEquals(shelf.item("a"), shelf.state.menuItem)
        assertTrue(shelf.settings.preferences.value.gestureTipDismissed)

        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.CopyLink))
        assertNull(shelf.state.menuItem)
        assertEquals(ShelfEffect.Copy(shelf.item("a").url), shelf.effects.last())
        assertEquals(ShelfToast.LinkCopied, shelf.state.toast)

        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Archive))
        assertEquals(ItemLifecycle.Archived, shelf.item("a").lifecycle)
        assertEquals(OperationType.Archive, shelf.state.undo?.type)

        shelf.send(ShelfIntent.OpenMenu(ItemId("b")))
        shelf.send(ShelfIntent.CloseMenu)
        assertNull(shelf.state.menuItem)
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Remove))
        assertEquals(ItemLifecycle.Unread, shelf.item("b").lifecycle)
    }

    // ---- selecting several links --------------------------------------------------------------------------------

    private val tipSeen = UserPreferences(gestureTipDismissed = true)

    /** Three on the shelf, `read` read, and one in the archive. */
    private val fewItems = listOf(
        savedItem("a"), savedItem("b", addedAt = FIXTURE_NOW - 1.hours), savedItem("read", ItemLifecycle.Read, addedAt = FIXTURE_NOW - 2.hours),
        savedItem("archived", ItemLifecycle.Archived, addedAt = FIXTURE_NOW - 60.hours),
    )

    private fun selectionTest(
        commandTime: Duration = Duration.ZERO, countTime: Duration = Duration.ZERO, items: List<SavedItem> = fewItems, block: suspend TestScope.(Shelf) -> Unit,
    ) = shelfTest(items, tipSeen, commandTime, countTime, block)

    private fun Shelf.startSelecting(id: String) {
        send(ShelfIntent.OpenMenu(ItemId(id)))
        send(ShelfIntent.MenuAction(ItemMenuAction.Select))
    }

    private fun Shelf.select(id: String, selected: Boolean = true) = send(ShelfIntent.Select(ItemId(id), selected))

    /** A change that did not come from this screen. */
    private suspend fun Shelf.elsewhere(command: Command) {
        bus.dispatch(command)
        scope.runCurrent()
    }

    private val Shelf.selected: List<String>? get() = state.selection?.let { s -> repo.items.value.filter(s::covers).map { it.id.value } }

    @Test
    fun selectInTheItemMenuStartsSelectingWithThatLink() = selectionTest { shelf ->
        shelf.startSelecting("b")
        assertNull(shelf.state.menuItem)
        assertEquals(listOf("b"), shelf.selected)
        assertEquals(1, shelf.state.selectedCount)
        assertEquals(emptyList<Command>(), shelf.bus.dispatched)
    }

    @Test
    fun cardsJoinAndLeaveTheSelectionWhichMayBeEmpty() = selectionTest { shelf ->
        shelf.select("a")
        assertNull(shelf.state.selection, "not while the user is not selecting")
        shelf.startSelecting("a")
        shelf.select("read")
        assertEquals(listOf("a", "read"), shelf.selected)
        assertEquals(2, shelf.state.selectedCount)
        shelf.select("a", selected = false)
        shelf.select("read", selected = false)
        assertEquals(emptyList(), shelf.selected)
        assertEquals(0, shelf.state.selectedCount)
        shelf.send(ShelfIntent.LeaveSelection)
        assertNull(shelf.state.selection)
    }

    @Test
    fun selectAllTakesWhatTheFilterShowsAndTappedAgainNothing() = selectionTest { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Unread))
        shelf.startSelecting("a")
        assertFalse(shelf.state.allSelected)

        shelf.send(ShelfIntent.SelectAll)
        assertEquals(listOf("a", "b"), shelf.selected)
        assertEquals(2, shelf.state.selectedCount)
        assertTrue(shelf.state.allSelected)

        shelf.select("a", selected = false)
        assertEquals(listOf("b"), shelf.selected)
        assertFalse(shelf.state.allSelected)
        shelf.send(ShelfIntent.SelectAll)
        assertEquals(2, shelf.state.selectedCount, "not all were selected: now they are")

        shelf.send(ShelfIntent.SelectAll)
        assertEquals(ShelfSelection(ShelfFilter.Unread), shelf.state.selection)
        assertEquals(0, shelf.state.selectedCount)
    }

    @Test
    fun archivingEndsSelectingAndOffersOneUndoForAll() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.select("read")
        shelf.send(ShelfIntent.ArchiveSelection)

        assertNull(shelf.state.selection)
        assertFalse(shelf.state.archiving)
        assertEquals(listOf(ItemLifecycle.Archived, ItemLifecycle.Unread, ItemLifecycle.Archived), listOf("a", "b", "read").map { shelf.item(it).lifecycle })
        val offer = assertNotNull(shelf.state.undo)
        assertEquals(OperationType.Archive, offer.type)
        assertEquals(2, offer.count)

        shelf.send(ShelfIntent.Undo)
        assertNull(shelf.state.undo)
        assertEquals(listOf(ItemLifecycle.Unread, ItemLifecycle.Unread, ItemLifecycle.Read), listOf("a", "b", "read").map { shelf.item(it).lifecycle })
        assertEquals(fewItems.map { it.readAt }, fewItems.map { shelf.item(it.id.value).readAt })
        assertNull(shelf.state.toast, "all came back: nothing to say")
    }

    @Test
    fun anUndoThatCannotBringAllBackSaysHowManyItDid() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.SelectAll)
        shelf.send(ShelfIntent.ArchiveSelection)
        shelf.elsewhere(Command.Delete(ItemId("b")))
        shelf.send(ShelfIntent.Undo)
        assertEquals(ShelfToast.PartlyBack(back = 2, count = 3), shelf.state.toast)
        assertEquals(ItemLifecycle.Deleted, shelf.item("b").lifecycle)

        shelf.startSelecting("a")
        shelf.send(ShelfIntent.ArchiveSelection)
        shelf.elsewhere(Command.Restore(ItemId("a")))
        shelf.send(ShelfIntent.Undo)
        assertEquals(ShelfToast.ActionFailed, shelf.state.toast, "none came back")
    }

    @Test
    fun aRefusedArchiveKeepsTheSelection() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.select("b")
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.ArchiveSelection)
        assertEquals(ShelfToast.ActionFailed, shelf.state.toast)
        assertEquals(listOf("a", "b"), shelf.selected)
        assertEquals(2, shelf.state.selectedCount)
        assertTrue(shelf.state.canArchive)
        assertNull(shelf.state.undo)

        shelf.send(ShelfIntent.ArchiveSelection)
        assertNull(shelf.state.selection)
        assertEquals(ItemLifecycle.Archived, shelf.item("b").lifecycle)
    }

    @Test
    fun aLongBatchStartsOnceTakesNoMoreTapsAndSaysWhatItDoes() = selectionTest(commandTime = 5.seconds) { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.ArchiveSelection)
        assertTrue(shelf.state.archiving)
        assertNull(shelf.state.working)
        shelf.send(ShelfIntent.ArchiveSelection)
        shelf.select("b")
        shelf.send(ShelfIntent.SelectAll)
        assertEquals(listOf("a"), shelf.selected)
        advanceTimeBy(ShelfViewModel.WORKING_MILLIS + 1)
        assertEquals(ShelfToast.Archiving, shelf.state.working)

        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, shelf.bus.dispatched.size)
        assertFalse(shelf.state.archiving)
        assertNull(shelf.state.working)
        assertNull(shelf.state.selection)

        shelf.send(ShelfIntent.Undo)
        advanceTimeBy(ShelfViewModel.WORKING_MILLIS + 1)
        assertEquals(ShelfToast.BringingBack, shelf.state.working)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertNull(shelf.state.working)
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
    }

    @Test
    fun aQuickBatchSaysNothing() = selectionTest(commandTime = 100.milliseconds) { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.ArchiveSelection)
        repeat(10) {
            advanceTimeBy(100.milliseconds)
            runCurrent()
            assertNull(shelf.state.working)
        }
        assertEquals(ItemLifecycle.Archived, shelf.item("a").lifecycle)
    }

    @Test
    fun leavingWhileTheBatchRunsKeepsItsUndoAndTheNextSelection() = selectionTest(commandTime = 5.seconds) { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.ArchiveSelection)
        shelf.send(ShelfIntent.LeaveSelection)
        assertNull(shelf.state.selection)
        shelf.startSelecting("b")
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, shelf.state.undo?.count)
        assertEquals(listOf("b"), shelf.selected)
        assertFalse(shelf.state.justArchived)
        shelf.select("read")
        assertEquals(2, shelf.state.selectedCount)
    }

    /** The second tap of a double tap arrives when a small batch is done. */
    @Test
    fun theButtonStaysArchiveForAMomentAfterSelectingEnded() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.ArchiveSelection)
        assertNull(shelf.state.selection)
        assertTrue(shelf.state.justArchived)
        assertFalse(shelf.state.canArchive)
        advanceTimeBy(ShelfViewModel.SECOND_TAP_MILLIS + 1)
        assertFalse(shelf.state.justArchived)
    }

    /** The Undo of thousands of links takes seconds, and they come back with their old dates. */
    @Test
    fun whileAnUndoRunsNothingIsArchivedAndSelectAllEndsWithIt() = selectionTest(
        commandTime = 5.seconds, countTime = 1.seconds, items = fewItems + savedItem("c", addedAt = FIXTURE_NOW - 3.hours),
    ) { shelf ->
        shelf.startSelecting("a")
        shelf.select("b")
        shelf.send(ShelfIntent.ArchiveSelection)
        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(ItemLifecycle.Archived, shelf.item("b").lifecycle)

        shelf.send(ShelfIntent.Undo)
        shelf.startSelecting("read")
        shelf.send(ShelfIntent.SelectAll)
        assertEquals(listOf("read", "c"), shelf.selected)
        assertFalse(shelf.state.canArchive)
        shelf.send(ShelfIntent.ArchiveSelection)
        advanceTimeBy(5.seconds)
        runCurrent()
        // They are back, but the count of what is selected is not there yet.
        assertEquals(ItemLifecycle.Unread, shelf.item("b").lifecycle)
        assertEquals(ShelfSelection(), shelf.state.selection)
        shelf.send(ShelfIntent.ArchiveSelection)
        advanceTimeBy(20.seconds)
        runCurrent()
        assertEquals(1, shelf.bus.dispatched.count { it is Command.ArchiveSelection })
        assertTrue(listOf("a", "b", "read", "c").all { shelf.item(it).isOnShelf })

        shelf.send(ShelfIntent.SelectAll)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(4, shelf.state.selectedCount)
        assertTrue(shelf.state.canArchive, "the Undo is done")
        shelf.send(ShelfIntent.ArchiveSelection)
        assertTrue(shelf.state.archiving)
    }

    @Test
    fun anUndoKeepsWhatWasTappedMeanwhile() = selectionTest(commandTime = 5.seconds) { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("b"), SwipeOutcome.Archive))
        advanceTimeBy(6.seconds)
        runCurrent()
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.Undo)
        assertFalse(shelf.state.canArchive)
        shelf.select("read")
        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(ItemLifecycle.Unread, shelf.item("b").lifecycle)
        assertEquals(listOf("a", "read"), shelf.selected)
        assertEquals(2, shelf.state.selectedCount)
        assertTrue(shelf.state.canArchive)
    }

    @Test
    fun selectingEndsWhenTheLastLinkLeavesTheShelfByAnotherRoute() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.elsewhere(Command.Archive(ItemId("a")))
        assertEquals(0, shelf.state.selectedCount)
        assertNotNull(shelf.state.selection, "others can still be selected")
        shelf.elsewhere(Command.Remove(ItemId("b")))
        shelf.elsewhere(Command.ClearRead)
        assertNull(shelf.state.selection)

        val capture = (LinkCapturePolicy.validateManual("example.com/new") as ManualLink.Valid).capture
        shelf.elsewhere(Command.SaveLink(capture, sourceApp = null))
        assertNull(shelf.state.selection, "a new link does not bring it back")
    }

    @Test
    fun selectingEndsWhenTheFilterShowsNothingAnymore() = selectionTest { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Unread))
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.SelectAll)
        shelf.elsewhere(Command.MarkRead(ItemId("a")))
        assertEquals(1, shelf.state.selectedCount)
        shelf.elsewhere(Command.MarkRead(ItemId("b")))
        assertNull(shelf.state.selection)
    }

    @Test
    fun aTappedLinkThatIsReadMeanwhileLeavesTheSelectionWhenItsCardLeavesUnread() = selectionTest { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Unread))
        shelf.startSelecting("a")
        shelf.elsewhere(Command.MarkRead(ItemId("a")))
        assertEquals(0, shelf.state.selectedCount)
        assertFalse(shelf.state.allSelected, "b is there and not selected")
        shelf.send(ShelfIntent.ArchiveSelection)
        assertEquals(ItemLifecycle.Read, shelf.item("a").lifecycle)
    }

    /** A chip needs two links: with the last but one its filter gives way to All. */
    @Test
    fun whenTheSourceIsGoneTappedLinksStaySelectedButNotSelectAll() = selectionTest(
        items = fewItems + listOf("m1", "m2").map { savedItem(it, siteName = "medium.com") },
    ) { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Source("medium.com")))
        shelf.startSelecting("m1")
        shelf.elsewhere(Command.Archive(ItemId("m2")))
        assertEquals(ShelfFilter.All, shelf.state.filter)
        assertEquals(1, shelf.state.selectedCount)
        shelf.select("a")
        assertEquals(listOf("a", "m1"), shelf.selected)

        shelf.elsewhere(Command.Restore(ItemId("m2")))
        shelf.send(ShelfIntent.SelectAll)
        assertEquals(listOf("m1", "m2"), shelf.selected)
        shelf.elsewhere(Command.Archive(ItemId("m2")))
        assertEquals(ShelfSelection(), shelf.state.selection)
        assertEquals(0, shelf.state.selectedCount)
    }

    @Test
    fun aLinkSavedAfterSelectAllIsNotSelected() = selectionTest { shelf ->
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.SelectAll)
        shelf.clock.advanceBy(1.minutes)
        val capture = (LinkCapturePolicy.validateManual("example.com/new") as ManualLink.Valid).capture
        shelf.elsewhere(Command.SaveLink(capture, sourceApp = null))
        assertEquals(listOf("a", "b", "read"), shelf.selected)
        assertEquals(3, shelf.state.selectedCount)
        assertFalse(shelf.state.allSelected)

        shelf.send(ShelfIntent.SelectAll)
        assertEquals(4, shelf.state.selectedCount, "tapped again it takes the new link too")
    }

    /** An import that is still running adds links with old dates, and so does an Undo. */
    @Test
    fun selectAllIsGivenUpWhenLinksComeUnderItThatTheUserDidNotSee() = selectionTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("b"), SwipeOutcome.Archive))
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.SelectAll)
        assertEquals(2, shelf.state.selectedCount)
        shelf.send(ShelfIntent.Undo)
        assertEquals(ItemLifecycle.Unread, shelf.item("b").lifecycle)
        assertEquals(ShelfSelection(), shelf.state.selection)
        assertEquals(0, shelf.state.selectedCount)

        shelf.send(ShelfIntent.SelectAll)
        assertEquals(3, shelf.state.selectedCount)
        shelf.repo.upsert(listOf(savedItem("imported", addedAt = FIXTURE_NOW - 900.hours)))
        runCurrent()
        assertEquals(ShelfSelection(), shelf.state.selection)
    }

    @Test
    fun aTappedLinkThatLeavesAndComesBackIsStillSelected() = selectionTest { shelf ->
        shelf.send(ShelfIntent.Act(ItemId("b"), SwipeOutcome.Archive))
        shelf.startSelecting("a")
        shelf.send(ShelfIntent.Undo)
        shelf.elsewhere(Command.Archive(ItemId("a")))
        assertEquals(0, shelf.state.selectedCount)
        shelf.elsewhere(Command.Restore(ItemId("a")))
        assertEquals(1, shelf.state.selectedCount)
        assertEquals(listOf("a"), shelf.selected)
    }

    // ---- Milestone 4 card motion: page tear and undo fly-back ---------------------------------------------------

    @Test
    fun removeFromTheMenuTearsTheCardFirstThenRemovesItOnce() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Remove))
        assertNull(shelf.state.menuItem)
        assertEquals(ItemId("a"), shelf.state.tearingItemId)
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)

        shelf.send(ShelfIntent.Torn(ItemId("a")))
        assertEquals(ItemLifecycle.Deleted, shelf.item("a").lifecycle)
        assertEquals(OperationType.Remove, shelf.state.undo?.type)
        shelf.send(ShelfIntent.Torn(ItemId("a")))
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(1, shelf.bus.dispatched.count { it is Command.Remove })
        assertNull(shelf.state.tearingItemId)
    }

    @Test
    fun aRefusedTearShowsTheCardInPlaceAgain() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Remove))
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.Torn(ItemId("a")))
        assertNull(shelf.state.tearingItemId)
        assertEquals(ShelfToast.ActionFailed, shelf.state.toast)
        assertEquals(ItemLifecycle.Unread, shelf.item("a").lifecycle)
    }

    @Test
    fun theRemoveStillGoesOutWhenTheTearingCardNeverReportsBack() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Remove))
        advanceTimeBy(ShelfViewModel.TEAR_FALLBACK_MILLIS + 1)
        runCurrent()
        assertEquals(ItemLifecycle.Deleted, shelf.item("a").lifecycle)
    }

    @Test
    fun anAcceptedUndoFliesTheCardBackAndARefusedOneDoesNot() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.MenuAction(ItemMenuAction.Remove))
        shelf.send(ShelfIntent.Torn(ItemId("a")))
        shelf.send(ShelfIntent.Undo)
        assertEquals(ItemId("a"), shelf.state.flyBackItemId)
        assertNull(shelf.state.tearingItemId, "the returning card does not tear again")
        advanceTimeBy(ShelfViewModel.FLY_BACK_MILLIS + 1)
        runCurrent()
        assertNull(shelf.state.flyBackItemId)

        shelf.send(ShelfIntent.Act(ItemId("b"), SwipeOutcome.Archive))
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.Undo)
        assertNull(shelf.state.flyBackItemId)
    }

    // ---- nudge ---------------------------------------------------------------------------------------------------

    @Test
    fun theNudgeEscalatesWithTheClockAndHidesOnceRead() = shelfTest(
        items = listOf(savedItem("long", readingMinutes = 20), savedItem("short", readingMinutes = 3)),
    ) { shelf ->
        // A 1-day streak from yesterday keeps the streak saver slots alive.
        shelf.bus.streak.days.value = listOf(StreakDay(LocalDate(2026, 11, 11), FIXTURE_NOW - 24.hours))
        runCurrent()
        val nudge = assertNotNull(shelf.state.nudge)
        assertEquals(ShelfNudge(ReminderLevel.Daily, 1, ItemId("short"), "Title short", 3), nudge)

        for ((time, level) in listOf("19:00" to ReminderLevel.Evening, "21:30" to ReminderLevel.Late, "23:00" to ReminderLevel.LastCall)) {
            shelf.clock.now = at(time)
            shelf.tick()
            assertEquals(level, shelf.state.nudge?.level, time)
        }

        shelf.send(ShelfIntent.ReadNudge)
        assertEquals(ShelfEffect.OpenReader(ItemId("short"), markedRead = true), shelf.effects.first())
        assertNull(shelf.state.nudge)

        // Past midnight the day is open again.
        shelf.clock.now = Instant.parse("2026-11-13T09:30:00Z")
        shelf.tick()
        assertEquals(ShelfNudge(ReminderLevel.Daily, 2, ItemId("long"), "Title long", 20), shelf.state.nudge)
    }

    @Test
    fun theNudgeNamesTheSiteWhenTheTitleIsOnlyTheLink() = shelfTest(
        items = listOf(savedItem("pending", siteName = "example.com", title = "https://example.com/pending")),
    ) { shelf ->
        shelf.bus.streak.days.value = listOf(StreakDay(LocalDate(2026, 11, 11), FIXTURE_NOW - 24.hours))
        runCurrent()
        assertEquals("example.com", shelf.state.nudge?.title)
    }

    @Test
    fun noNudgeWithNothingUnread() = shelfTest(items = listOf(savedItem("a", lifecycle = ItemLifecycle.Read))) { shelf ->
        assertNull(shelf.state.nudge)
        shelf.send(ShelfIntent.ReadNudge)
        assertEquals(emptyList<ShelfEffect>(), shelf.effects)
    }

    // ---- add link ------------------------------------------------------------------------------------------------

    @Test
    fun openingAddLinkPeeksAtTheClipboardAndUseSavesAVisibleLink() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        assertEquals(AddLinkState(), shelf.state.addLink)
        assertEquals(listOf<ShelfEffect>(ShelfEffect.PeekClipboard), shelf.effects)

        shelf.send(ShelfIntent.ClipboardPeeked(ClipboardSuggestion.Visible("https://new.example/page")))
        assertEquals(ClipboardSuggestion.Visible("https://new.example/page"), shelf.state.addLink?.clipboard)
        shelf.send(ShelfIntent.UseClipboard)

        assertNull(shelf.state.addLink)
        val saved = shelf.repo.items.value.single { it.url == "https://new.example/page" }
        assertEquals(saved.id, shelf.state.newItemId)
        assertEquals(ShelfEffect.Haptic(HapticKind.Confirm), shelf.effects.last())
        advanceTimeBy(ShelfViewModel.NEW_ITEM_MILLIS + 1)
        assertNull(shelf.state.newItemId)
    }

    @Test
    fun useOnAHiddenLinkAsksSharedToReadIt() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.ClipboardPeeked(ClipboardSuggestion.Hidden))
        shelf.send(ShelfIntent.UseClipboard)
        assertEquals(ShelfEffect.ReadClipboard, shelf.effects.last())

        // Declined: the suggestion goes, the sheet stays.
        shelf.send(ShelfIntent.ClipboardRead(null))
        assertEquals(AddLinkState(), shelf.state.addLink)

        shelf.send(ShelfIntent.ClipboardPeeked(ClipboardSuggestion.Hidden))
        shelf.send(ShelfIntent.ClipboardRead("https://hidden.example/x"))
        assertNull(shelf.state.addLink)
        assertTrue(shelf.repo.items.value.any { it.url == "https://hidden.example/x" })
    }

    @Test
    fun noClipboardLinkMeansNoSuggestion() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.ClipboardPeeked(null))
        shelf.send(ShelfIntent.UseClipboard)
        assertEquals(AddLinkState(), shelf.state.addLink)
        assertEquals(listOf<ShelfEffect>(ShelfEffect.PeekClipboard), shelf.effects)
    }

    @Test
    fun invalidInputShowsTheTwoErrorsWhichClearOnEdit() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.SaveLink)
        assertEquals(AddLinkError.Empty, shelf.state.addLink?.error)
        assertEquals(ShelfEffect.Haptic(HapticKind.Reject), shelf.effects.last())

        shelf.send(ShelfIntent.AddLinkUrlChanged("not a link"))
        assertNull(shelf.state.addLink?.error)
        shelf.send(ShelfIntent.SaveLink)
        assertEquals(AddLinkError.NotALink, shelf.state.addLink?.error)
        assertEquals("not a link", shelf.vm.addLinkUrl)

        shelf.send(ShelfIntent.AddLinkUrlChanged("example.org/ok"))
        assertNull(shelf.state.addLink?.error)
        shelf.send(ShelfIntent.SaveLink)
        assertNull(shelf.state.addLink)
        assertTrue(shelf.repo.items.value.any { it.url == "https://example.org/ok" })
    }

    @Test
    fun theTypedTextAppliesBeforeAnyCoroutineRunsAndReopeningStartsEmpty() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.vm.onIntent(ShelfIntent.AddLinkUrlChanged("exa"))
        assertEquals("exa", shelf.vm.addLinkUrl, "at once: the field is drawn again before the state flow delivers")
        runCurrent()
        assertEquals("exa", shelf.vm.addLinkUrl)

        shelf.send(ShelfIntent.CloseAddLink)
        shelf.send(ShelfIntent.OpenAddLink)
        assertEquals("", shelf.vm.addLinkUrl)
    }

    @Test
    fun askingForAddLinkWhileItIsOpenKeepsTheTypedTextAndLooksAtTheClipboardAgain() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.AddLinkUrlChanged("not a link"))
        shelf.send(ShelfIntent.SaveLink)
        val open = shelf.state.addLink
        assertEquals(AddLinkState(error = AddLinkError.NotALink), open)

        shelf.send(ShelfIntent.OpenAddLink)
        assertEquals("not a link", shelf.vm.addLinkUrl)
        assertEquals(open, shelf.state.addLink)
        assertEquals(ShelfEffect.PeekClipboard, shelf.effects.last(), "a link copied since is offered")
    }

    @Test
    fun addLinkReplacesAnotherOpenSheet() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenMenu(ItemId("a")))
        shelf.send(ShelfIntent.OpenMoreSources)
        shelf.send(ShelfIntent.OpenAddLink)
        assertNotNull(shelf.state.addLink)
        assertNull(shelf.state.menuItem, "else the first Back would close the menu underneath")
        assertFalse(shelf.state.moreSourcesOpen)
    }

    @Test
    fun useOnAClipboardWithoutALinkFillsTheFieldAndShowsTheError() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.ClipboardPeeked(ClipboardSuggestion.Hidden))
        shelf.send(ShelfIntent.ClipboardRead("not a link"))
        assertEquals("not a link", shelf.vm.addLinkUrl)
        assertEquals(AddLinkError.NotALink, shelf.state.addLink?.error)
    }

    @Test
    fun savingALinkAlreadyOnTheShelfSaysSoAndShowsAll() = shelfTest(
        items = listOf(savedItem("a", sourceKey = "x"), savedItem("b", sourceKey = "x")),
    ) { shelf ->
        shelf.send(ShelfIntent.SelectFilter(ShelfFilter.Unread))
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.AddLinkUrlChanged(shelf.item("a").url))
        shelf.send(ShelfIntent.SaveLink)
        assertNull(shelf.state.addLink)
        assertEquals(ShelfToast.AlreadyOnShelf, shelf.state.toast)
        assertEquals(ShelfFilter.All, shelf.state.filter)
        assertEquals(ItemId("a"), shelf.state.newItemId)
        assertEquals(2, shelf.repo.items.value.size)
    }

    @Test
    fun aStorageFailureKeepsTheSheetOpen() = shelfTest { shelf ->
        shelf.send(ShelfIntent.OpenAddLink)
        shelf.send(ShelfIntent.AddLinkUrlChanged("https://example.org/new"))
        shelf.bus.rejectNext(Rejection.StorageFailure)
        shelf.send(ShelfIntent.SaveLink)
        assertEquals("https://example.org/new", shelf.vm.addLinkUrl)
        assertEquals(ShelfToast.SaveFailed, shelf.state.toast)
        assertEquals(ShelfEffect.Haptic(HapticKind.Reject), shelf.effects.last())
        assertEquals(2, shelf.repo.items.value.size)

        shelf.send(ShelfIntent.CloseAddLink)
        assertNull(shelf.state.addLink)
    }

    // ---- header, navigation, tip and first load ------------------------------------------------------------------

    @Test
    fun navigationIntentsBecomeEffects() = runTest(scheduler) {
        val shelf = Shelf(this, emptyList(), collectEffects = false)
        shelf.vm.effects.test {
            shelf.vm.onIntent(ShelfIntent.OpenSearch)
            shelf.vm.onIntent(ShelfIntent.OpenArchive)
            shelf.vm.onIntent(ShelfIntent.OpenSettings)
            shelf.vm.onIntent(ShelfIntent.OpenStreak)
            assertEquals(
                listOf(ShelfEffect.OpenSearch, ShelfEffect.OpenArchive, ShelfEffect.OpenSettings, ShelfEffect.OpenStreak),
                List(4) { awaitItem() },
            )
        }
    }

    @Test
    fun dismissingTheTipPersistsIt() = shelfTest { shelf ->
        shelf.send(ShelfIntent.DismissGestureTip)
        assertFalse(shelf.state.showGestureTip)
        assertTrue(shelf.settings.preferences.value.gestureTipDismissed)
    }

    @Test
    fun theFirstLoadStaggerEnds() = shelfTest { shelf ->
        assertTrue(shelf.state.firstLoad)
        advanceTimeBy(ShelfViewModel.FIRST_LOAD_MILLIS + 1)
        assertFalse(shelf.state.firstLoad)
    }
}
