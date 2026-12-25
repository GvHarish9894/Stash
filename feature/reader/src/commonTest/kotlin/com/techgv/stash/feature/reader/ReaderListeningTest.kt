package com.techgv.stash.feature.reader

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.domain.SpokenText
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.RichText
import com.techgv.stash.core.model.SpeechResult
import com.techgv.stash.core.model.UserPreferences
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.FakeReaderRepository
import com.techgv.stash.core.testing.FakeSettingsRepository
import com.techgv.stash.core.testing.FakeSpeaker
import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** "Listen" in the reader's view model: which paragraph is read, and everything that pauses or ends it. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderListeningTest {
    private val dispatcher = StandardTestDispatcher()
    private val speaker = FakeSpeaker()
    private val items = FakeItemRepository(listOf(savedItem("a")))

    private fun paragraph(text: String) = ReaderBlock.Paragraph(RichText(text))

    // Parts 0, 2, 4 and 5: there is no standfirst, and the picture (3) is not read.
    private val article = ReaderArticle(
        "Title", "example.com", null, 5,
        listOf(paragraph("First"), ReaderBlock.Image("https://example.com/a.png", "A chart"), paragraph("Second"), paragraph("Third")),
    )

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.reader(result: ReaderResult = ReaderResult.Ready(article)): ReaderViewModel {
        val bus = FakeCommandBus(items, FakeSettingsRepository(UserPreferences(readerModeDefault = true)))
        val viewModel = ReaderViewModel(ItemId("a"), false, null, items, FakeReaderRepository(result), bus, bus.settings, speaker::speak)
        advanceUntilIdle()
        return viewModel
    }

    private fun test(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }

    private val ReaderViewModel.listening get() = state.value.listening

    /** The voice reaches the end of what it says. */
    private fun TestScope.finish(result: SpeechResult = SpeechResult.Spoken) {
        speaker.finish(result)
        runCurrent()
    }

    /** What closing the reader and picking another item in the tablet's pane do. */
    private fun ReaderViewModel.clear() {
        val store = ViewModelStore()
        ViewModelProvider.create(store, viewModelFactory { initializer { this@clear } })[ReaderViewModel::class]
        store.clear()
    }

    // ---- order ----------------------------------------------------------------------------------------------------

    @Test
    fun theArticleIsReadToItsEndAndThenStopsByItself() = test {
        val viewModel = reader()
        assertNull(viewModel.listening)
        viewModel.onIntent(ReaderIntent.Listen(0))
        for ((part, text) in listOf(0 to "Title", 2 to "First", 4 to "Second", 5 to "Third")) {
            assertEquals(Listening(part), viewModel.listening)
            assertEquals(text, speaker.speaking)
            assertEquals("Title\nFirst\nSecond\nThird", speaker.languageOf, "the language is the article's")
            finish()
        }
        assertNull(viewModel.listening)
        assertNull(speaker.speaking)
        assertNull(viewModel.state.value.toast)
    }

    @Test
    fun itStartsAtTheFirstParagraphOnTheScreen() = test {
        val viewModel = reader()
        // The picture is the first on the screen, then a paragraph, then nothing but pictures.
        for ((first, text) in listOf(3 to "Second", 5 to "Third", 6 to "Third")) {
            viewModel.onIntent(ReaderIntent.Listen(first))
            runCurrent()
            assertEquals(text, speaker.speaking, "part $first")
        }
    }

    @Test
    fun aLongParagraphIsReadInPiecesAndPlayStartsItAgain() = test {
        val long = "A slow reader keeps a shelf of links. ".repeat(250)
        val pieces = SpokenText.pieces(long)
        val viewModel = reader(ReaderResult.Ready(article.copy(blocks = listOf(paragraph(long), paragraph("After it")))))
        viewModel.onIntent(ReaderIntent.Listen(2))
        assertEquals(pieces[0], speaker.speaking)
        finish()
        assertEquals(pieces[1], speaker.speaking)
        assertEquals(Listening(2), viewModel.listening)

        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        runCurrent()
        assertEquals(pieces[0], speaker.speaking)
        repeat(pieces.size) { finish() }
        assertEquals("After it", speaker.speaking)
    }

    @Test
    fun withoutAnArticleOrAWordInItNothingIsRead() = test {
        val pictures = article.copy(title = "", blocks = listOf(article.blocks[1]))
        for (result in listOf(ReaderResult.Offline, ReaderResult.Ready(pictures))) {
            val viewModel = reader(result)
            viewModel.onIntent(ReaderIntent.Listen(0))
            for (intent in listOf(ReaderIntent.PauseOrPlay, ReaderIntent.NextParagraph, ReaderIntent.PreviousParagraph)) viewModel.onIntent(intent)
            advanceUntilIdle()
            assertNull(viewModel.listening)
            assertEquals(emptyList(), speaker.spoken)
        }
    }

    // ---- the bar --------------------------------------------------------------------------------------------------

    @Test
    fun pauseSilencesTheVoiceInTheMiddleAndPlayStartsTheParagraphAgain() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Listen(2))
        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        advanceUntilIdle()
        assertEquals(Listening(2, paused = true), viewModel.listening)
        assertNull(speaker.speaking)

        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        runCurrent()
        assertEquals(Listening(2), viewModel.listening)
        assertEquals(listOf("First", "First"), speaker.spoken)
        finish()
        assertEquals("Second", speaker.speaking)
    }

    @Test
    fun nextAndPreviousMoveByAParagraphAndEndAtBothEnds() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Listen(4))
        for ((intent, part) in listOf(ReaderIntent.PreviousParagraph to 2, ReaderIntent.PreviousParagraph to 0, ReaderIntent.PreviousParagraph to 0, ReaderIntent.NextParagraph to 2)) {
            viewModel.onIntent(intent)
            runCurrent()
            assertEquals(Listening(part), viewModel.listening)
        }
        assertEquals(listOf("Second", "First", "Title", "Title", "First"), speaker.spoken, "before the title there is only the title")

        // Quick taps, before the voice has followed the first one.
        repeat(2) { viewModel.onIntent(ReaderIntent.NextParagraph) }
        runCurrent()
        assertEquals("Third", speaker.speaking)
        viewModel.onIntent(ReaderIntent.NextParagraph)
        runCurrent()
        assertNull(viewModel.listening, "after the last paragraph it is over")
        assertNull(speaker.speaking)
    }

    @Test
    fun nextAndPreviousWhilePausedOnlyMoveTheMark() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Listen(2))
        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        viewModel.onIntent(ReaderIntent.NextParagraph)
        viewModel.onIntent(ReaderIntent.NextParagraph)
        viewModel.onIntent(ReaderIntent.PreviousParagraph)
        advanceUntilIdle()
        assertEquals(Listening(4, paused = true), viewModel.listening)
        assertNull(speaker.speaking)
        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        runCurrent()
        assertEquals("Second", speaker.speaking)
    }

    // ---- what ends it ---------------------------------------------------------------------------------------------

    @Test
    fun stopReaderModeOffADeletedItemAndClosingTheReaderEndIt() = test {
        val ends = mapOf<String, (ReaderViewModel) -> Unit>(
            "stop" to { it.onIntent(ReaderIntent.StopListening) },
            "reader mode off" to { it.onIntent(ReaderIntent.ToggleReaderMode) },
            "the reader closes, or another item opens in the pane" to { it.clear() },
            "the item is deleted" to { items.items.value = emptyList() },
        )
        for ((name, end) in ends) {
            val viewModel = reader()
            viewModel.onIntent(ReaderIntent.Listen(2))
            runCurrent()
            assertEquals("First", speaker.speaking, name)
            end(viewModel)
            advanceUntilIdle()
            assertNull(speaker.speaking, name)
            if (!name.startsWith("the reader closes")) assertNull(viewModel.listening, name)
        }
    }

    @Test
    fun aMissingVoiceAndABrokenEngineEndItWithAMessage() = test {
        for ((result, toast) in listOf(SpeechResult.NoVoice to ReaderToast.NoVoice, SpeechResult.Failed to ReaderToast.ListenFailed)) {
            val viewModel = reader()
            viewModel.onIntent(ReaderIntent.Listen(0))
            runCurrent()
            finish(result)
            assertNull(viewModel.listening)
            assertEquals(toast, viewModel.state.value.toast)
            assertEquals("Title", speaker.spoken.last(), "nothing more is tried")
        }
    }

    // ---- what pauses it -------------------------------------------------------------------------------------------

    @Test
    fun aCallOrUnpluggedHeadphonesPauseItUntilTheUserPlaysAgain() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Listen(2))
        runCurrent()
        finish(SpeechResult.Interrupted)
        advanceUntilIdle()
        assertEquals(Listening(2, paused = true), viewModel.listening)
        assertNull(viewModel.state.value.toast)
        assertEquals(listOf("First"), speaker.spoken)
        viewModel.onIntent(ReaderIntent.PauseOrPlay)
        runCurrent()
        assertEquals("First", speaker.speaking)
    }

    @Test
    fun aTappedLinkAndAnotherReaderOverThisOnePauseIt() = test {
        val viewModel = reader()
        for (intent in listOf(ReaderIntent.OpenLink("https://example.com/more"), ReaderIntent.Covered)) {
            viewModel.onIntent(ReaderIntent.Listen(4))
            runCurrent()
            // Nothing opens for this one.
            viewModel.onIntent(ReaderIntent.OpenLink("mailto:someone@example.com"))
            runCurrent()
            assertEquals("Second", speaker.speaking)
            viewModel.onIntent(intent)
            runCurrent()
            assertEquals(Listening(4, paused = true), viewModel.listening, "$intent")
            assertNull(speaker.speaking, "$intent")
        }
    }

    @Test
    fun theBackgroundPausesItAndComingBackDoesNotStartIt() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Shown)
        viewModel.onIntent(ReaderIntent.Listen(4))
        viewModel.onIntent(ReaderIntent.Hidden)
        advanceTimeBy(ReaderViewModel.TURNED_WITHIN_MILLIS + 1)
        assertEquals(Listening(4, paused = true), viewModel.listening)
        assertNull(speaker.speaking)
        viewModel.onIntent(ReaderIntent.Shown)
        advanceUntilIdle()
        assertEquals(Listening(4, paused = true), viewModel.listening)
    }

    @Test
    fun turningTheScreenDoesNotInterruptTheVoice() = test {
        val viewModel = reader()
        viewModel.onIntent(ReaderIntent.Listen(4))
        viewModel.onIntent(ReaderIntent.Hidden)
        advanceTimeBy(ReaderViewModel.TURNED_WITHIN_MILLIS - 1)
        viewModel.onIntent(ReaderIntent.Shown)
        advanceUntilIdle()
        assertEquals(Listening(4), viewModel.listening)
        assertEquals(listOf("Second"), speaker.spoken)
        assertEquals("Second", speaker.speaking)
    }
}
