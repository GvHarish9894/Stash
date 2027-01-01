package com.techgv.stash.navigation

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.platform.A11yPrefs
import com.techgv.stash.core.testing.FakeA11yPrefs
import kotlin.test.Test
import kotlin.time.Duration

/** Selecting several links through the whole app: the real data layer, back, the tablet panes and a rotation. */
@OptIn(ExperimentalTestApi::class)
class SelectSeveralJourneyTest {
    private val searchPill = hasText("Search your shelf")

    private fun Journey.startSelecting(id: ItemId) {
        card(id).performSemanticsAction(SemanticsActions.OnLongClick)
        waitForText("Select")
        test.onNodeWithText("Select").performClick()
        waitForText("1 selected")
    }

    @Test
    fun severalLinksGoToTheArchiveTogetherAndOneUndoBringsThemBack() {
        lateinit var ids: List<ItemId>
        journeyTest(seed = { ids = listOf("First", "Second", "Third").map { saveFetched("https://example.org/$it") } }) {
            // As with a screen reader on: the undo bar stays until it is used (the test clock skips timeouts).
            (koin.get<A11yPrefs>() as FakeA11yPrefs).recommended = { Duration.INFINITE }
            waitFor(cardMatcher(ids[0]))
            startSelecting(ids[0])
            card(ids[1]).performClick()
            waitForText("2 selected")
            test.onNodeWithText("Archive").performClick()
            waitForText("Archived 2 links")
            waitGone(cardMatcher(ids[0]))
            test.onNode(searchPill).assertIsDisplayed()
            test.onNodeWithText("Undo").performClick()
            for (id in ids) waitFor(cardMatcher(id))

            startSelecting(ids[2])
            test.onNodeWithText("Select all").performClick()
            waitForText("3 selected")
            card(ids[2]).performClick()
            waitForText("2 selected")
            test.onNodeWithText("Archive").performClick()
            waitForText("Archived 2 links")
            waitGone(cardMatcher(ids[1]))
            card(ids[2]).assertIsDisplayed()

            test.onAllNodesWithContentDescription("Archive").onFirst().performClick()
            waitFor(labelled("Archived. First."))
            waitFor(labelled("Archived. Second."))
        }
    }

    @Test
    fun onATabletBackLeavesSelectingFirstAndTheReaderPaneStays() {
        var open = ItemId("")
        var other = ItemId("")
        journeyTest(width = TabletWidth, seed = {
            settings { it.copy(readerModeDefault = true) }
            open = saveFetched("https://example.org/In-the-pane")
            other = saveFetched("https://example.org/Beside-it")
            // Today's read already happened, so no celebration covers the panes.
            bus.dispatch(Command.OpenItem(open))
        }) {
            waitFor(cardMatcher(open))
            card(open).performClick()
            waitForText("Paragraph 1 of In-the-pane", substring = true)

            startSelecting(other)
            card(open).assertIsNotSelected()
            test.onNodeWithText("Paragraph 1 of In-the-pane", substring = true).assertExists()
            pressBack()
            waitGone(hasText("1 selected"))
            waitFor(searchPill)
            test.onNodeWithText("Paragraph 1 of In-the-pane", substring = true).assertExists()
            card(open).assertIsSelected()
            pressBack()
            waitForText("Nothing open yet")

            // The same when the article comes into the empty pane after selecting started, as from a notification.
            startSelecting(open)
            test.runOnIdle { DeepLinks.open("stash://reader/${other.value}") }
            waitForText("Paragraph 1 of Beside-it", substring = true)
            waitForText("1 selected")
            pressBack()
            waitGone(hasText("1 selected"))
            test.onNodeWithText("Paragraph 1 of Beside-it", substring = true).assertExists()
            pressBack()
            waitForText("Nothing open yet")
        }
    }

    /** As when it is archived with a swipe. */
    @Test
    fun onATabletAnArchivedArticleStaysInTheReaderPane() {
        var open = ItemId("")
        var other = ItemId("")
        journeyTest(width = TabletWidth, seed = {
            settings { it.copy(readerModeDefault = true) }
            open = saveFetched("https://example.org/In-the-pane")
            other = saveFetched("https://example.org/Beside-it")
            bus.dispatch(Command.OpenItem(open))
        }) {
            waitFor(cardMatcher(open))
            card(open).performClick()
            waitForText("Paragraph 1 of In-the-pane", substring = true)
            startSelecting(other)
            test.onNodeWithText("Select all").performClick()
            waitForText("2 selected")
            test.onNodeWithText("Archive").performClick()
            waitGone(cardMatcher(open))
            test.waitForIdle()
            test.onNodeWithText("Paragraph 1 of In-the-pane", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun aRotationAndTheOtherLayoutKeepTheSelectionAndBackLeavesIt() {
        lateinit var ids: List<ItemId>
        journeyTest(seed = { ids = listOf("Kept", "Other").map { saveFetched("https://example.org/$it") } }) {
            waitFor(cardMatcher(ids[0]))
            startSelecting(ids[0])

            for ((width, height) in listOf(PhoneHeight to PhoneWidth, TabletWidth to PhoneHeight, PhoneWidth to PhoneHeight)) {
                rotate(width, height)
                waitForText("1 selected")
                waitFor(cardMatcher(ids[0]))
                card(ids[0]).assertIsSelected()
                card(ids[1]).assertIsNotSelected()
            }

            pressBack()
            waitFor(searchPill)
            test.onNodeWithText("1 selected").assertDoesNotExist()
            waitForText("Add link")
        }
    }
}
