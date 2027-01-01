package com.techgv.stash.feature.shelf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.testing.asPagingSourceFactory
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.component.ItemMenuAction
import com.techgv.stash.core.designsystem.component.Txt
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.domain.ChipCounts
import com.techgv.stash.core.domain.OperationBatch
import com.techgv.stash.core.domain.ShelfSelection
import com.techgv.stash.core.domain.SourceCount
import com.techgv.stash.core.domain.SwipeOutcome
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.OperationType
import com.techgv.stash.core.model.ReminderLevel
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.testing.FIXTURE_NOW
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.TestClock
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Selecting several links on the shelf: the bar, the cards, the Archive button, and everything else being off. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class SelectSeveralUiTest {
    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val a = savedItem("a")
    private val b = savedItem("b", lifecycle = ItemLifecycle.Read, addedAt = FIXTURE_NOW - 1.minutes)
    private val many = List(40) { savedItem("m$it", addedAt = FIXTURE_NOW - it.minutes) }

    private val normal = ShelfState(
        now = FIXTURE_NOW,
        zone = TimeZone.UTC,
        chips = ChipCounts(all = 2, unread = 1, sources = listOf(SourceCount("example.com", 2))),
        nudge = ShelfNudge(ReminderLevel.Daily, 3, ItemId("a"), "Title a", 5),
        archiveCount = 4,
        firstLoad = false,
    )
    private val onlyA = normal.copy(selection = ShelfSelection(ids = setOf(ItemId("a"))), selectedCount = 1)

    /** As with a screen reader on: the undo bar stays (the test clock skips timeouts). */
    private val undoTimeout = { Duration.INFINITE }

    private class Harness(initial: ShelfState) {
        val state = mutableStateOf(initial)
        val intents = mutableListOf<ShelfIntent>()
        var refreshes = 0
        var paged: LazyPagingItems<ShelfListRow>? = null
        var paneBack: NavigationEventDispatcherOwner? = null
        lateinit var inputModes: InputModeManager
    }

    private fun selectionTest(
        state: ShelfState = onlyA,
        items: List<SavedItem> = listOf(a, b),
        widthClass: WidthClass = WidthClass.Compact,
        fontScale: Float = 1f,
        /** The screen's width in dp; the whole test window when null. */
        width: Int? = null,
        withDetailPane: Boolean = false,
        block: ComposeUiTest.(Harness) -> Unit,
    ) = runComposeUiTest {
        val harness = Harness(state)
        val rows: List<ShelfListRow> = items.map { ShelfListRow.Card(it, SwipeOutcome.Remove, SwipeOutcome.MarkRead) }
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                val density = LocalDensity.current
                harness.inputModes = LocalInputModeManager.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                    val paged = remember { Pager(PagingConfig(pageSize = 30), pagingSourceFactory = rows.asPagingSourceFactory()).flow }
                        .collectAsLazyPagingItems()
                    harness.paged = paged
                    Box(if (width != null) Modifier.width(width.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
                        ShelfScreen(
                            harness.state.value, "", paged, widthClass, undoTimeout, { harness.refreshes++ }, { harness.intents += it },
                            detailPane = if (withDetailPane) {
                                {
                                    harness.paneBack = LocalNavigationEventDispatcherOwner.current
                                    Txt("The open article", Stash.type.body)
                                }
                            } else {
                                null
                            },
                            selectedItemId = ItemId("b").takeIf { withDetailPane },
                        )
                    }
                }
            }
        }
        // The pager loads on its own threads.
        waitUntil(timeoutMillis = 5_000) { (harness.paged?.itemCount ?: 0) > 0 }
        waitForIdle()
        block(harness)
    }

    private fun card(id: String) = SemanticsMatcher.expectValue(SemanticsProperties.TestTag, "item-$id")

    private fun ComposeUiTest.show(harness: Harness, state: ShelfState) {
        harness.state.value = state
        waitForIdle()
    }

    private fun ComposeUiTest.bounds(id: String) = onNodeWithTag("item-$id").fetchSemanticsNode().boundsInRoot

    @Test
    fun theItemMenuOffersSelectBeforeWhatTakesTheLinkAway() = selectionTest(normal.copy(menuItem = a)) { h ->
        val rows = listOf("Copy link", "Select", "Archive", "Remove from shelf").map { onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(rows.sorted(), rows)
        onNodeWithText("Select").performClick()
        assertEquals(listOf<ShelfIntent>(ShelfIntent.MenuAction(ItemMenuAction.Select)), h.intents)
    }

    @Test
    fun theBarSaysHowManyLeavesAndSelectsAll() = selectionTest { h ->
        onNodeWithText("1 selected").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        onNodeWithContentDescription("Stop selecting").performClick()
        onNodeWithText("Select all").assertIsOff().performClick()
        assertEquals(listOf(ShelfIntent.LeaveSelection, ShelfIntent.SelectAll), h.intents)

        show(h, normal.copy(selection = ShelfSelection(allUntil = FIXTURE_NOW), selectedCount = 2))
        onNodeWithText("2 selected").assertExists()
        onNodeWithText("Select all").assertIsOn()
        onNodeWithTag("item-a").assertIsSelected()
        onNodeWithTag("item-b").assertIsSelected()

        show(h, normal.copy(chips = ChipCounts(50_000, 1, emptyList()), selection = ShelfSelection(), selectedCount = 12_345))
        onNodeWithText("12,345 selected").assertExists()
    }

    @Test
    fun cardsAreTogglesWithoutSwipes() = selectionTest { h ->
        onNodeWithTag("item-a").assertIsSelected()
        onNodeWithTag("item-b").assertIsNotSelected()
        onNodeWithTag("item-a").performClick()
        onNodeWithTag("item-b").performTouchInput { longClick(durationMillis = 600) }
        waitForIdle()
        onNodeWithTag("item-b").performTouchInput { swipeRight(startX = 20f, endX = 20f + 200.dp.toPx(), durationMillis = 300) }
        waitForIdle()
        assertEquals(listOf<ShelfIntent>(ShelfIntent.Select(ItemId("a"), selected = false), ShelfIntent.Select(ItemId("b"), selected = true)), h.intents)
    }

    @Test
    fun theArchiveButtonTakesThePlaceOfAddLink() = selectionTest { h ->
        onNodeWithText("Add link").assertDoesNotExist()
        onNodeWithText("Archive").assertIsEnabled().performClick()
        assertEquals(listOf<ShelfIntent>(ShelfIntent.ArchiveSelection), h.intents)
        for (off in listOf(onlyA.copy(archiving = true), onlyA.copy(undoing = true), onlyA.copy(selection = ShelfSelection(), selectedCount = 0), normal.copy(justArchived = true))) {
            show(h, off)
            onNodeWithText("Add link").assertDoesNotExist()
            onNodeWithText("Archive").assertIsNotEnabled().performTouchInput { click() }
        }
        assertEquals(1, h.intents.size)
        show(h, normal)
        onNodeWithText("Archive").assertDoesNotExist()
        onNodeWithText("Add link").assertIsEnabled()
    }

    @Test
    fun theRestOfTheShelfTakesNoTapsAndIsHiddenFromScreenReaders() = selectionTest(normal) { h ->
        val controls = listOf(
            hasText("Search your shelf"), hasText("Unread · 1"), hasText("Read now"), hasText("Archive · 4 items"),
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Dismiss tip")),
        )
        val centers = controls.map { onNode(it).fetchSemanticsNode().boundsInRoot.center }
        show(h, onlyA)
        for ((control, center) in controls.zip(centers)) {
            onNode(control).assertDoesNotExist()
            onRoot().performTouchInput { click(center) }
        }
        onNodeWithText("Stash").assertDoesNotExist()
        onNodeWithContentDescription("Settings").assertDoesNotExist()
        waitForIdle()
        assertEquals(emptyList(), h.intents)

        show(h, normal)
        for (center in centers) onRoot().performTouchInput { click(center) }
        waitForIdle()
        assertEquals(controls.size, h.intents.size, "the same taps work again: ${h.intents}")
    }

    @Test
    fun theListDoesNotMoveWhenSelectingStartsAndEnds() = selectionTest(normal, many) { h ->
        val atTheTop = bounds("m0")
        show(h, onlyA)
        assertEquals(atTheTop, bounds("m0"))
        // A drag that starts on the header still scrolls the list.
        onRoot().performTouchInput { swipe(Offset(center.x, atTheTop.top - 30f), Offset(center.x, 10f), durationMillis = 300) }
        waitForIdle()
        assertTrue(onAllNodes(card("m0")).fetchSemanticsNodes().firstOrNull()?.let { it.boundsInRoot.top < atTheTop.top } ?: true, "scrolled")

        onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        waitForIdle()
        val scrolled = bounds("m20")
        show(h, normal)
        assertEquals(scrolled, bounds("m20"))
        show(h, onlyA)
        assertEquals(scrolled, bounds("m20"))
    }

    @Test
    fun pullToRefreshIsOff() = selectionTest { h ->
        fun pull() {
            onNodeWithTag("item-a").performTouchInput { swipeDown(startY = 10f, endY = 10f + 300.dp.toPx(), durationMillis = 400) }
            waitForIdle()
        }
        pull()
        assertEquals(0, h.refreshes)
        show(h, normal)
        pull()
        assertEquals(1, h.refreshes)
    }

    @Test
    fun theUndoBarAndTheToastsCountTheLinks() = selectionTest(
        normal.copy(undo = UndoOffer("op-1", OperationType.Archive, itemId = null, OperationBatch("op-1", "op-37"), count = 37)),
    ) { h ->
        onNodeWithText("Archived 37 links").assertExists()
        onNodeWithText("Undo").performClick()
        assertEquals(listOf<ShelfIntent>(ShelfIntent.Undo), h.intents)
        show(h, normal.copy(undo = UndoOffer("op-2", OperationType.Archive, itemId = null, OperationBatch("op-2", "op-2"), count = 1)))
        onNodeWithText("Archived 1 link").assertExists()
        show(h, normal.copy(toast = ShelfToast.PartlyBack(back = 34, count = 1_037)))
        onNodeWithText("34 of 1,037 links are back").assertExists()
        show(h, onlyA.copy(archiving = true, working = ShelfToast.Archiving))
        onNodeWithText("Archiving…").assertExists()
        show(h, normal.copy(working = ShelfToast.BringingBack))
        onNodeWithText("Bringing them back…").assertExists()
    }

    @Test
    fun onATabletTheBarStaysInTheShelfPaneAndTheReaderPaneAsItIs() = selectionTest(widthClass = WidthClass.Compact, withDetailPane = true) { h ->
        onNodeWithText("The open article").assertExists()
        val pane = 400.dp.value * density.density
        assertTrue(onNodeWithText("Select all").fetchSemanticsNode().boundsInRoot.right <= pane)
        assertTrue(onNodeWithText("Archive").fetchSemanticsNode().boundsInRoot.right <= pane)
        // The card of the article in the pane says whether it is selected, not that it is open.
        onNodeWithTag("item-b").assertIsNotSelected()
        // Back leaves selecting first, whichever handler the platform would ask first.
        assertEquals(false, h.paneBack?.navigationEventDispatcher?.isEnabled)
        show(h, normal)
        onNodeWithTag("item-b").assertIsSelected()
        assertEquals(true, h.paneBack?.navigationEventDispatcher?.isEnabled)
    }

    /** The bar lies over the list: a card that gets focus on the way up must not stop under it. Enter toggles the card with focus. */
    @Test
    fun aKeyboardReachesTheBarAndEveryCardInSight() = selectionTest(items = many) { h ->
        fun press(key: Key, shift: Boolean = false) = onRoot().performKeyInput { if (shift) withKeyDown(Key.ShiftLeft) { pressKey(key) } else pressKey(key) }
        runOnIdle { h.inputModes.requestInputMode(InputMode.Keyboard) }
        val leave = onNodeWithContentDescription("Stop selecting").requestFocus()
        press(Key.Tab)
        press(Key.Enter)
        assertEquals<ShelfIntent>(ShelfIntent.SelectAll, h.intents.last())

        val bar = leave.fetchSemanticsNode().boundsInRoot.bottom + 8.dp.value * density.density
        for (step in 0..60) {
            // Thirty cards down, then up again past the first one that was in sight.
            press(Key.Tab, shift = step > 30)
            press(Key.Enter)
            val card = assertIs<ShelfIntent.Select>(h.intents.last()).id.value
            assertEquals("m${if (step > 30) 60 - step else step}", card)
            assertTrue(bounds(card).top >= bar, "$card is under the bar: ${bounds(card)}, bar to $bar")
        }
        press(Key.Tab, shift = true)
        press(Key.Enter)
        assertEquals<ShelfIntent>(ShelfIntent.SelectAll, h.intents.last())
    }

    @Test
    fun everythingFitsAt200PercentTextOnAPhone() = assertFits(width = 390)

    @Test
    fun everythingFitsAt200PercentTextOnASmallPhone() = assertFits(width = 320)

    private fun assertFits(width: Int) = selectionTest(onlyA.copy(selectedCount = 12_345), fontScale = 2f, width = width) {
        for (text in listOf("12,345 selected", "Select all", "Archive")) {
            val node = onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
            val layout = mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.single()
            assertFalse(layout.didOverflowHeight || (0 until layout.lineCount).any { layout.isLineEllipsized(it) }, "\"$text\" is cut")
            for (line in 0 until layout.lineCount - 1) assertEquals(' ', text[layout.getLineEnd(line) - 1], "\"$text\" breaks inside a word")
        }
        val bar = listOf(onNodeWithContentDescription("Stop selecting"), onNodeWithText("12,345 selected"), onNodeWithText("Select all"))
            .map { it.fetchSemanticsNode().boundsInRoot }
        assertTrue(bar.none { one -> bar.any { other -> other !== one && other.overlaps(one) } }, "no overlap: $bar")
        assertTrue(bar.all { it.left >= 0f && it.right <= width * density.density }, "inside the window: $bar")
    }

    /** The real [ShelfViewModel] over the repository fakes, with link a selected. */
    private class RealShelf(val test: ComposeUiTest, val repo: FakeItemRepository) {
        // The view model's scheduler is its own, as in AddLinkFlowUiTest.
        val viewModelWork = TestCoroutineScheduler()

        fun waitFor(matcher: SemanticsMatcher, shown: Boolean = true) = test.waitUntil(timeoutMillis = 5_000) {
            viewModelWork.runCurrent()
            test.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() == shown
        }
    }

    private fun realShelfTest(block: ComposeUiTest.(RealShelf) -> Unit) = runComposeUiTest {
        val clock = TestClock()
        val repo = FakeItemRepository(listOf(a, b, savedItem("c")), clock)
        val shelf = RealShelf(this, repo)
        Dispatchers.setMain(StandardTestDispatcher(shelf.viewModelWork))
        val bus = FakeCommandBus(repo)
        val vm = ShelfViewModel(repo, bus, bus.settings, bus.streak, clock, repo.zones)
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                val state by vm.state.collectAsState()
                ShelfScreen(state, vm.addLinkUrl, vm.rows.collectAsLazyPagingItems(), WidthClass.Compact, undoTimeout, {}, vm::onIntent)
            }
        }
        shelf.waitFor(card("a"))
        onNodeWithTag("item-a").performTouchInput { longClick(durationMillis = 600) }
        shelf.waitFor(hasText("Select"))
        onNodeWithText("Select").performClick()
        shelf.waitFor(hasText("1 selected"))
        block(shelf)
    }

    @Test
    fun aSecondTapOnArchiveDoesNotOpenAddLink() = realShelfTest { shelf ->
        val button = onNodeWithText("Archive").fetchSemanticsNode().boundsInRoot.center
        fun tap() {
            onRoot().performTouchInput { click(button) }
            shelf.viewModelWork.runCurrent()
            waitForIdle()
        }
        tap()
        onNodeWithText("Archived 1 link").assertExists()
        tap()
        onNodeWithText("Save to shelf").assertDoesNotExist()

        shelf.viewModelWork.advanceTimeBy(ShelfViewModel.SECOND_TAP_MILLIS + 1)
        shelf.waitFor(hasText("Add link"))
        tap()
        onNodeWithText("Save to shelf").assertExists()
    }

    @Test
    fun twoLinksAreSelectedArchivedAndBroughtBack() = realShelfTest { shelf ->
        onNodeWithTag("item-b").performClick()
        shelf.waitFor(hasText("2 selected"))
        onNodeWithText("Archive").performClick()
        shelf.waitFor(hasText("Archived 2 links"))
        shelf.waitFor(card("a"), shown = false)
        onNodeWithTag("item-c").assertExists()
        onAllNodesWithText("2 selected").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }

        onAllNodesWithText("Undo").onFirst().performClick()
        shelf.waitFor(card("a"))
        shelf.waitFor(card("b"))
        assertEquals(listOf(null, null, null), shelf.repo.items.value.map { it.archivedAt })
    }
}
