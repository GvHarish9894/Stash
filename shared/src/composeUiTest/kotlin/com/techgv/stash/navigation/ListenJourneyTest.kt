package com.techgv.stash.navigation

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.platform.Speaker
import com.techgv.stash.core.testing.FakeSpeaker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Listen" through the whole app: the navigation host hands the speaker to the reader, and closing the reader silences it. */
@OptIn(ExperimentalTestApi::class)
class ListenJourneyTest {
    private val listen = labelled("Listen")
    private val pause = labelled("Pause")
    private val play = labelled("Play")

    private val Journey.speaker get() = koin.get<Speaker>() as FakeSpeaker

    private fun Journey.open(id: ItemId, title: String) {
        waitFor(cardMatcher(id))
        card(id).performClick()
        waitForText("Paragraph 1 of $title", substring = true)
        test.waitForIdle()
    }

    /** The article [id] is open in reader mode and its headline is being read. */
    private fun Journey.openAndListen(id: ItemId, title: String) {
        open(id, title)
        test.onNode(listen).performClick()
        waitFor(pause)
        assertEquals(title, speaker.speaking)
    }

    private fun journey(width: Dp, height: Dp = PhoneHeight, block: suspend Journey.(ItemId, ItemId) -> Unit) {
        var first = ItemId("")
        var second = ItemId("")
        journeyTest(width, height, seed = {
            settings { it.copy(readerModeDefault = true) }
            first = saveFetched("https://example.org/First-pick")
            second = saveFetched("https://example.org/Second-pick")
            // Today's read already happened, so no celebration stands between the reader and the shelf.
            bus.dispatch(Command.OpenItem(first))
        }) { block(first, second) }
    }

    @Test
    fun anArticleIsReadParagraphByParagraphAndBackSilencesIt() = journey(PhoneWidth) { id, _ ->
        openAndListen(id, "First-pick")
        speaker.finish()
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking?.startsWith("Paragraph 1 of First-pick") == true }
        assertTrue("Paragraph 5 of First-pick" in checkNotNull(speaker.languageOf), "the language comes from the article")

        test.onNode(pause).performClick()
        waitFor(play)
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
        test.onNode(play).performClick()
        waitFor(pause)
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking?.startsWith("Paragraph 1 of") == true }

        pressBack()
        waitGone(pause)
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
    }

    @Test
    fun anotherItemInTheTabletsPaneAndAnEmptyPaneSilenceIt() = journey(TabletWidth) { first, second ->
        openAndListen(first, "First-pick")
        card(second).performClick()
        waitForText("Paragraph 1 of Second-pick", substring = true)
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
        test.onNode(pause).assertDoesNotExist()

        openAndListen(second, "Second-pick")
        pressBack()
        waitForText("Nothing open yet")
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
        assertNull(speaker.speaking)
    }

    @Test
    fun anArticleInThePaneDoesNotReadOnBehindOneOpenedFromSearch() = journey(TabletWidth) { first, second ->
        openAndListen(first, "First-pick")
        test.onNode(hasText("Search your shelf")).performClick()
        test.onNodeWithContentDescription("Search saved items").performTextInput("second")
        waitFor(cardMatcher(second))
        assertEquals("First-pick", speaker.speaking, "over Search it reads on")
        open(second, "Second-pick")
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }

        test.onNode(listen).performClick()
        waitFor(pause)
        assertEquals(listOf("First-pick", "Second-pick"), speaker.spoken)
        for (paragraph in 1..2) {
            speaker.finish()
            test.waitUntil(timeoutMillis = 5_000) { speaker.speaking?.startsWith("Paragraph $paragraph of Second-pick") == true }
        }
        pressBack()
        waitFor(cardMatcher(second))
        pressBack()
        // Back at the pane: paused where it was.
        waitFor(play)
        test.waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
        test.onNodeWithText("Paragraph 1 of First-pick", substring = true).assertExists()
    }

    @Test
    fun turningThePhoneDoesNotInterruptTheVoice() = journey(423.dp, 941.dp) { id, _ ->
        openAndListen(id, "First-pick")
        rotate(941.dp, 423.dp)
        waitFor(pause)
        test.waitForIdle()
        assertEquals("First-pick", speaker.speaking)
        assertEquals(1, speaker.spoken.size, "it is not started anew: ${speaker.spoken}")
    }
}
