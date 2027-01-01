package com.techgv.stash.navigation

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.ItemRepository
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.OpenLinksIn
import com.techgv.stash.core.platform.BrowserLauncher
import com.techgv.stash.core.platform.Clipboard
import com.techgv.stash.core.testing.FakeBrowserLauncher
import com.techgv.stash.core.testing.FakeClipboard
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ADD = "stash://add"
private const val SEARCH = "stash://search"
private const val READ_SHORT = "stash-shortcut://read-short"

/**
 * The links behind the app icon's shortcuts, from wherever the user is, on a phone and on an expanded window. Links to one
 * item are in [StashJourneyTest].
 */
@OptIn(ExperimentalTestApi::class)
class LinkJourneyTest {
    private val searchPill = hasText("Search your shelf")
    private val keepReading = hasText("Keep reading")
    private val addSheet = hasText("Save to shelf")
    private val streakSheet = hasText("Reminders")
    private val searchField = hasContentDescription("Search saved items")
    private val readerClose = labelled("Close and return to Stash")
    private val nothingUnread = hasText("Nothing unread on your shelf")

    private fun Journey.open(url: String) = test.runOnIdle { assertTrue(DeepLinks.open(url), url) }

    private fun Journey.toSettings() {
        test.onNodeWithContentDescription("Settings").performClick()
        waitGone(searchPill)
    }

    private fun Journey.toStreakSheet() {
        test.onNode(labelled("reading streak")).performClick()
        waitFor(streakSheet)
    }

    /** Where a link can find the user. */
    private val places: List<Journey.() -> Unit> = listOf({ }, { toSettings() }, { toStreakSheet() })

    private fun inEachWindow(seed: suspend Journey.() -> Unit = {}, block: suspend Journey.() -> Unit) {
        for (width in listOf(PhoneWidth, TabletWidth)) journeyTest(width = width, seed = seed, block = block)
    }

    /** Copies a link to the clipboard and returns it. */
    private fun Journey.copyLink(): String = "https://example.org/Copied".also { (koin.get<Clipboard>() as FakeClipboard).url = it }

    private suspend fun Journey.unread() = koin.get<ItemRepository>().observeChipCounts().first().unread

    @Test
    fun addOpensTheSheetWithTheClipboardsLinkOverTheShelf() = inEachWindow(seed = { saveFetched("https://example.org/Here") }) {
        val copied = copyLink()
        for (goThere in places) {
            waitFor(searchPill)
            goThere()
            open(ADD)
            waitFor(addSheet)
            waitForText(copied)
            waitGone(streakSheet)
            assertNull(DeepLinks.pending.value)

            // Under the sheet is the shelf, not the screen that the link interrupted.
            pressBack()
            waitGone(addSheet)
            waitFor(searchPill)
        }
    }

    @Test
    fun searchOpensTheSearchScreenOverTheShelfWithTheFieldFocused() = inEachWindow(seed = { saveFetched("https://example.org/Here") }) {
        for (goThere in places) {
            waitFor(searchPill)
            goThere()
            open(SEARCH)
            waitFor(searchField)
            waitGone(streakSheet)
            test.onNode(searchField).assertIsFocused()

            pressBack()
            waitFor(searchPill)
        }
    }

    @Test
    fun readSomethingShortOpensOneUnreadItemEachTimeOverTheShelf() = inEachWindow(seed = {
        settings { it.copy(readerModeDefault = true) }
        // All take the same time to read, so the newest comes first.
        for (title in listOf("Third-pick", "Second-pick", "First-pick")) saveFetched("https://example.org/$title")
    }) {
        for ((goThere, title) in places zip listOf("First-pick", "Second-pick", "Third-pick")) {
            waitFor(searchPill)
            goThere()
            val before = unread()
            open(READ_SHORT)
            waitForText("Paragraph 1 of $title", substring = true)
            waitGone(streakSheet)
            assertEquals(before - 1, unread())

            // The first read of the day celebrates once its reader closes.
            test.onNode(keepReading).assertDoesNotExist()
            test.onNode(readerClose).performClick()
            if (title == "First-pick") {
                waitFor(keepReading)
                test.onNode(keepReading).performClick()
            }
            waitGone(keepReading)
            waitFor(searchPill)
        }

        // Everything is read now: the shelf, and a message.
        toSettings()
        open(READ_SHORT)
        waitFor(nothingUnread)
        waitFor(searchPill)
    }

    @Test
    fun everyLinkWorksOnAnEmptyShelf() = inEachWindow {
        waitForText("Your shelf is empty")
        open(ADD)
        waitFor(addSheet)
        pressBack()
        waitGone(addSheet)

        open(SEARCH)
        waitFor(searchField)
        pressBack()
        waitFor(searchPill)

        open(READ_SHORT)
        waitFor(nothingUnread)
        waitForText("Your shelf is empty")
    }

    @Test
    fun readSomethingShortFollowsOpenLinksInBrowser() = journeyTest(seed = {
        settings { it.copy(openLinksIn = OpenLinksIn.Browser) }
        save("https://example.org/In-the-browser")
    }) {
        waitFor(searchPill)
        toSettings()
        open(READ_SHORT)
        waitForText("Opened in your browser")
        assertEquals(listOf("https://example.org/In-the-browser"), (koin.get<BrowserLauncher>() as FakeBrowserLauncher).opened.map { it.url })
        waitFor(keepReading)
        test.onNode(keepReading).performClick()
        waitFor(searchPill)
    }

    @Test
    fun addKeepsWhatIsTypedInASheetThatIsOpen() = journeyTest {
        open(ADD)
        waitFor(addSheet)
        test.onNodeWithContentDescription("URL").performTextInput("https://example.org/Half-ty")
        val copied = copyLink()
        open(ADD)
        waitForText(copied)
        test.onNode(hasSetTextAction() and hasText("https://example.org/Half-ty")).assertIsDisplayed()
    }

    @Test
    fun searchThatIsOpenKeepsItsQueryAndTheFieldTakesTheFocusBack() {
        var id = ItemId("")
        journeyTest(seed = { id = saveFetched("https://example.org/Stay-there") }) {
            waitFor(searchPill)
            open(SEARCH)
            waitFor(searchField)
            val field = test.onNode(searchField)
            field.performTextInput("stay")
            waitFor(cardMatcher(id))
            // The keyboard's Search key closes the keyboard.
            field.performImeAction()
            field.assertIsNotFocused()

            open(SEARCH)
            test.waitForIdle()
            field.assertIsFocused()
            test.onNode(hasSetTextAction() and hasText("stay")).assertIsDisplayed()
            pressBack()
            waitFor(searchPill)
        }
    }

    @Test
    fun aCelebrationThatWaitsForTheReaderShowsWhenALinkClosesIt() {
        var id = ItemId("")
        for ((url, opened) in listOf(ADD to addSheet, SEARCH to searchField, READ_SHORT to hasText("Paragraph 1 of Next-one", substring = true))) {
            journeyTest(seed = {
                settings { it.copy(readerModeDefault = true) }
                saveFetched("https://example.org/Next-one")
                id = saveFetched("https://example.org/First-read")
            }) {
                waitFor(cardMatcher(id))
                card(id).performClick()
                waitForText("Paragraph 1 of First-read", substring = true)
                test.onNode(keepReading).assertDoesNotExist()

                open(url)
                waitFor(keepReading)
                test.onNode(keepReading).performClick()
                waitGone(keepReading)
                waitFor(opened)
                test.waitForIdle()
                if (url == SEARCH) test.onNode(searchField).assertIsFocused()
            }
        }
    }

    @Test
    fun anItemsLinkOpensOverASheetOnAnExpandedWindowTooAndWhatIsTypedStays() {
        var id = ItemId("")
        for (link in listOf<() -> String>({ READ_SHORT }, { "stash://reader/${id.value}" })) {
            journeyTest(width = TabletWidth, seed = {
                settings { it.copy(readerModeDefault = true) }
                // Today's read already happened, so no celebration covers the reader.
                bus.dispatch(Command.OpenItem(save("https://example.org/Read-already")))
                id = saveFetched("https://example.org/Over-the-sheet")
            }) {
                waitFor(cardMatcher(id))
                open(ADD)
                waitFor(addSheet)
                test.onNodeWithContentDescription("URL").performTextInput("https://example.org/Half-ty")

                open(link())
                waitForText("Paragraph 1 of Over-the-sheet", substring = true)
                test.onNode(addSheet).assertDoesNotExist()

                // Back closes the reader on top, then the sheet is there as it was.
                pressBack()
                waitGone(readerClose)
                waitFor(addSheet)
                test.onNode(hasSetTextAction() and hasText("https://example.org/Half-ty")).assertIsDisplayed()
            }
        }
    }

    @Test
    fun theReaderPaneStaysOpenBesideTheAddLinkSheetAndKeepsItsCelebration() {
        var id = ItemId("")
        journeyTest(width = TabletWidth, seed = {
            settings { it.copy(readerModeDefault = true) }
            id = saveFetched("https://example.org/In-the-pane")
        }) {
            waitFor(cardMatcher(id))
            card(id).performClick()
            waitForText("Paragraph 1 of In-the-pane", substring = true)
            open(ADD)
            waitFor(addSheet)
            pressBack()
            waitForText("Paragraph 1 of In-the-pane", substring = true)
            test.onNode(keepReading).assertDoesNotExist()
            pressBack()
            waitFor(keepReading)
        }
    }

    @Test
    fun aRotationDoesNotOpenTheLinkAgainAndTheSameLinkComingAgainDoes() = journeyTest(seed = {
        settings { it.copy(readerModeDefault = true) }
        val read = saveFetched("https://example.org/Read-already")
        // Today's read already happened, so no celebration covers the shelf.
        bus.dispatch(Command.OpenItem(read))
        save("https://example.org/One")
        save("https://example.org/Two")
    }) {
        waitFor(searchPill)
        repeat(2) {
            open(ADD)
            waitFor(addSheet)
            pressBack()
            waitGone(addSheet)
            recreate()
            waitFor(searchPill)
            test.onNode(addSheet).assertDoesNotExist()
        }

        open(READ_SHORT)
        waitFor(readerClose)
        recreate()
        waitFor(readerClose)
        test.waitForIdle()
        assertEquals(1, unread(), "one item read, not two")
    }

    @Test
    fun aLinkThatStartsTheAppIsOpenedOnceTheWindowIsInFront() {
        for ((url, opened) in listOf(ADD to hasText("https://example.org/Copied"), SEARCH to searchField, READ_SHORT to nothingUnread)) {
            journeyTest(seed = {
                windowFocused = false
                copyLink()
                assertTrue(DeepLinks.open(url))
            }) {
                waitFor(searchPill)
                test.waitForIdle()
                // Too early for the clipboard and the browser, and perhaps an activity that a new one is replacing.
                test.onNode(searchPill).assertIsDisplayed()
                test.onNode(addSheet).assertDoesNotExist()
                test.onNode(nothingUnread).assertDoesNotExist()
                assertTrue(DeepLinks.pending.value != null, "still there for the window that comes to the front")

                windowFocused = true
                waitFor(opened)
                assertNull(DeepLinks.pending.value)
            }
        }
    }
}
