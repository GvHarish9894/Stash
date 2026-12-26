package com.techgv.stash.feature.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.ItemRepository
import com.techgv.stash.core.domain.ReaderRepository
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing
import com.techgv.stash.core.model.RichText
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.model.UserPreferences
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.FakeReaderRepository
import com.techgv.stash.core.testing.FakeSettingsRepository
import com.techgv.stash.core.testing.FakeSpeaker
import com.techgv.stash.core.testing.savedItem
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Listen" on the reader's screen. Runs on the iOS simulator and as an Android device test, in English. */
@OptIn(ExperimentalTestApi::class)
class ReaderListeningUiTest {
    private val intents = mutableListOf<ReaderIntent>()
    private var inputMode: InputModeManager? = null
    private val item = savedItem("a", title = "The headline", siteName = "example.com", url = "https://example.com/a")

    /** Part n of the article is "Paragraph n."; part 0 is the headline, and there is no standfirst. */
    private fun text(part: Int) = "Paragraph $part." + " A slow reader returns to a page one evening at a time, with a cup of tea.".repeat(sentences)
    private var sentences = 1
    private val article get() = ReaderArticle("The headline", "example.com", null, 9, List(40) { ReaderBlock.Paragraph(RichText(text(it + 2))) })

    private var state by mutableStateOf(ReaderState(item = item, readerMode = true, article = ArticleState.Ready(article)))

    /** The window's size; null: as [show] says. */
    private var otherWidth by mutableStateOf<Dp?>(null)
    private var otherHeight by mutableStateOf<Dp?>(null)

    private fun listen(part: Int, paused: Boolean = false) {
        state = state.copy(listening = Listening(part, paused))
    }

    @Composable
    private fun Screen(width: Dp, height: Dp, fontScale: Float, reduceMotion: Boolean, direction: LayoutDirection) {
        val owner = rememberNavigationEventDispatcherOwner(parent = null)
        inputMode = LocalInputModeManager.current
        StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion, systemReduceMotion = false) {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale), LocalLayoutDirection provides direction,
                LocalNavigationEventDispatcherOwner provides owner,
            ) {
                Box(Modifier.size(otherWidth ?: width, otherHeight ?: height)) { ReaderScreen(state, WidthClass.Compact, { intents += it }, webView = { _, _, _, _ -> }) }
            }
        }
    }

    private fun ComposeUiTest.show(
        width: Dp = 390.dp,
        height: Dp = 844.dp,
        fontScale: Float = 1f,
        reduceMotion: Boolean = true,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) = setContent { Screen(width, height, fontScale, reduceMotion, direction) }

    private fun ComposeUiTest.boundsOf(label: String): Rect = onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot

    /** Where the paragraph is in the window, also when it is scrolled out of it. */
    private fun ComposeUiTest.placeOf(part: Int) =
        onNodeWithText(text(part)).fetchSemanticsNode().let { Rect(it.positionInRoot, Offset(it.positionInRoot.x + it.size.width, it.positionInRoot.y + it.size.height)) }

    private fun ComposeUiTest.scrollingText() = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
    private fun ComposeUiTest.length(): Float = scrollingText().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
    private fun ComposeUiTest.offset(): Float = scrollingText().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** The lower edge of the top bar, where the text begins. */
    private fun ComposeUiTest.top() = scrollingText().boundsInRoot.top

    /** Where the space begins that the text leaves to the floating buttons. */
    private fun ComposeUiTest.bottom() = scrollingText().boundsInRoot.bottom - with(density) { 90.dp.toPx() }

    private fun ComposeUiTest.assertInView(part: Int, message: String = "") {
        waitForIdle()
        val place = placeOf(part)
        assertTrue(place.top >= top() && place.bottom <= bottom(), "$message part $part at $place, room from ${top()} to ${bottom()}")
        assertTrue(bottom() <= boundsOf("Larger text").top, "the floating buttons fit into their space")
    }

    // ---- the button -----------------------------------------------------------------------------------------------

    @Test
    fun listenIsThereOnlyInReaderModeWithAnArticle() = runComposeUiTest {
        show()
        val ready = state
        val button = onNodeWithContentDescription("Listen")
        button.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        assertEquals(listOf<ReaderIntent>(ReaderIntent.Listen(0)), intents, "at the top: from the headline")
        for (without in listOf(ready.copy(readerMode = false), ready.copy(article = ArticleState.Loading), ready.copy(article = ArticleState.Offline))) {
            state = without
            waitForIdle()
            button.assertDoesNotExist()
        }
    }

    @Test
    fun listenStartsAtTheFirstParagraphOnTheScreen() = runComposeUiTest {
        show()
        repeat(3) {
            onRoot().performTouchInput { swipe(Offset(centerX, 600.dp.toPx()), Offset(centerX, 380.dp.toPx()), durationMillis = 900) }
            waitForIdle()
            intents.clear()
            onNodeWithContentDescription("Listen").performClick()
            val part = (intents.single() as ReaderIntent.Listen).part
            val line = with(density) { 24.dp.toPx() }
            assertTrue(placeOf(part).bottom >= top() + line, "part $part is on the screen")
            assertTrue(part == 2 || placeOf(part - 1).bottom < top() + line, "part ${part - 1} is above it")
        }
    }

    // ---- the bar --------------------------------------------------------------------------------------------------

    @Test
    fun theBarShowsWhileListeningAndItsButtonsSendTheirIntents() = runComposeUiTest {
        show()
        for (label in listOf("Previous paragraph", "Pause", "Next paragraph", "Stop listening")) onNodeWithContentDescription(label).assertDoesNotExist()
        listen(2)
        waitForIdle()
        for (label in listOf("Previous paragraph", "Pause", "Next paragraph", "Stop listening")) {
            val button = onNodeWithContentDescription(label).assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            val target = with(density) { button.fetchSemanticsNode().touchBoundsInRoot.let { it.width.toDp() to it.height.toDp() } }
            assertTrue(target.first >= 48.dp && target.second >= 48.dp, "$label: touch target $target")
            button.performClick()
        }
        listen(2, paused = true)
        onNodeWithContentDescription("Pause").assertDoesNotExist()
        onNodeWithContentDescription("Play").performClick()
        assertEquals(
            listOf(ReaderIntent.PreviousParagraph, ReaderIntent.PauseOrPlay, ReaderIntent.NextParagraph, ReaderIntent.StopListening, ReaderIntent.PauseOrPlay),
            intents.filter { it !is ReaderIntent.Scrolled },
        )
    }

    @Test
    fun theKeyboardReachesTheBarAndGetsBackToListenWhenItGoes() = runComposeUiTest {
        listen(2)
        show()
        runOnIdle { inputMode?.requestInputMode(InputMode.Keyboard) }
        onNodeWithContentDescription("Listen").requestFocus()
        for (label in listOf("Smaller text", "Larger text", "Text options", "Previous paragraph", "Pause", "Next paragraph", "Stop listening")) {
            onRoot().performKeyInput { pressKey(Key.Tab) }
            onNodeWithContentDescription(label).assertIsFocused()
        }
        onRoot().performKeyInput { pressKey(Key.Enter) }
        assertEquals(ReaderIntent.StopListening, intents.last())
        state = state.copy(listening = null)
        waitForIdle()
        onNodeWithContentDescription("Listen").assertIsFocused()

        // The article ends by itself while the focus is on something else, which keeps it.
        listen(2)
        waitForIdle()
        onNodeWithContentDescription("Larger text").requestFocus()
        state = state.copy(listening = null)
        waitForIdle()
        onNodeWithContentDescription("Larger text").assertIsFocused()
    }

    @Test
    fun theBarKeepsItsOrderFromRightToLeft() = runComposeUiTest {
        listen(2)
        show(direction = LayoutDirection.Rtl)
        val order = listOf("Previous paragraph", "Pause", "Next paragraph", "Stop listening").map { boundsOf(it).left }
        assertEquals(order.sorted(), order)
    }

    @Test
    fun everythingFitsOnASmallPhoneAt200Percent() = runComposeUiTest {
        listen(0)
        show(width = 320.dp, height = 568.dp, fontScale = 2f)
        val window = with(density) { Rect(0f, 0f, 320.dp.toPx(), 568.dp.toPx()) }
        val bar = listOf("Previous paragraph", "Pause", "Next paragraph", "Stop listening").map { boundsOf(it) }
        val floating = listOf("Listen", "Smaller text", "Larger text", "Text options").map { boundsOf(it) }
        for (group in listOf(bar, floating)) {
            assertTrue(group.all { it.left >= window.left && it.right <= window.right && it.bottom <= window.bottom }, "$group in $window")
            assertTrue(group.maxOf { it.top } < group.minOf { it.bottom }, "in one row: $group")
        }
        assertTrue(floating.maxOf { it.bottom } < bar.minOf { it.top }, "the floating buttons are above the bar")
    }

    @Test
    fun messagesStayClearOfTheBarAndTheTextOptionsCoverIt() = runComposeUiTest {
        listen(2)
        state = state.copy(toast = ReaderToast.MarkedRead)
        show()
        assertTrue(onNodeWithText("Marked as read").fetchSemanticsNode().boundsInRoot.bottom < boundsOf("Pause").top)
        state = state.copy(toast = null, textOptionsOpen = true)
        waitForIdle()
        onNodeWithText("Line spacing").assertIsDisplayed()
        onNodeWithContentDescription("Pause").assertDoesNotExist()
    }

    @Test
    fun whyItCannotBeReadIsSaid() = runComposeUiTest {
        show()
        for ((toast, text) in listOf(ReaderToast.NoVoice to "This device has no voice for this language.", ReaderToast.ListenFailed to "This device can’t read aloud right now.")) {
            state = state.copy(toast = toast)
            onNodeWithText(text).assertIsDisplayed()
        }
    }

    // ---- the paragraph that is read -------------------------------------------------------------------------------

    /** The colour beside the paragraph's first line, between the text and the screen's edge. */
    private fun ComposeUiTest.beside(part: Int, pixels: PixelMap) =
        with(density) { placeOf(part).let { pixels[(it.left - 6.dp.toPx()).toInt(), (it.top + 6.dp.toPx()).toInt()] } }

    @Test
    fun onlyTheParagraphThatIsReadIsMarked() = runComposeUiTest {
        show()
        val page = beside(2, onRoot().captureToImage().toPixelMap())
        for (part in 2..4) {
            listen(part, paused = part == 4)
            waitForIdle()
            val pixels = onRoot().captureToImage().toPixelMap()
            for (other in 2..5) {
                val colour = beside(other, pixels)
                if (other == part) assertNotEquals(page, colour, "part $part is marked") else assertEquals(page, colour, "part $other is not, only $part")
            }
        }
        state = state.copy(listening = null)
        waitForIdle()
        assertEquals(page, beside(4, onRoot().captureToImage().toPixelMap()))
    }

    @Test
    fun theTextFollowsTheVoiceOnlyWhenItHasTo() = runComposeUiTest {
        show()
        listen(2)
        waitForIdle()
        assertEquals(0f, offset(), "the paragraph is on the screen already")
        listen(20)
        assertInView(20)
        val there = offset()
        assertTrue(there > 0f)
        listen(21)
        assertInView(21)
        assertEquals(there, offset(), "still on the screen: the text rests")
        for (part in listOf(41, 0, 12)) {
            listen(part)
            if (part == 0) waitForIdle().also { assertEquals(0f, offset()) } else assertInView(part)
        }
        // The new place is the user's place in the article.
        assertTrue(intents.last() is ReaderIntent.Scrolled)
    }

    @Test
    fun aParagraphUnderTheFloatingButtonsIsBroughtAboveThem() = runComposeUiTest {
        show()
        listen(2)
        waitForIdle()
        // The window ends so that paragraph 6 is above the bar as a whole, but behind the floating buttons.
        otherHeight = with(density) { (placeOf(6).bottom + 20.dp.toPx() + boundsOf("Pause").height).toDp() } + 12.dp
        waitForIdle()
        assertEquals(0f, offset())
        assertTrue(placeOf(6).bottom < boundsOf("Pause").top && placeOf(6).bottom > boundsOf("Larger text").top)
        listen(6)
        assertInView(6)
    }

    /** Reads the lowest paragraph that is wholly on the screen, somewhere in the middle of the article. */
    private fun ComposeUiTest.listenToALowParagraph(): Int {
        listen(18)
        waitForIdle()
        val low = (19..41).last { placeOf(it).bottom <= bottom() }
        listen(low)
        waitForIdle()
        return low
    }

    @Test
    fun theParagraphStaysInViewWhenTheScreenIsTurned() = runComposeUiTest {
        show()
        for ((width, height) in listOf(844.dp to 390.dp, 390.dp to 844.dp)) {
            val part = listenToALowParagraph()
            otherWidth = width
            otherHeight = height
            assertInView(part)
        }
    }

    @Test
    fun theParagraphStaysInViewWhenTheLinesBreakAnew() = runComposeUiTest {
        val height = 700.dp // less than the test's own window
        show(height = height)
        val smallest = state.copy(textStep = 0)
        val changes = mapOf(
            "larger text" to { state = state.copy(textStep = 1) },
            "loose lines" to { state = state.copy(lineSpacing = ReaderLineSpacing.Loose) },
            "sans" to { state = state.copy(font = ReaderFont.Sans) },
            "a narrower window" to { otherWidth = 320.dp },
        )
        for ((name, change) in changes) {
            sentences = 5 // long enough for the two fonts to need another number of lines
            state = smallest.copy(article = ArticleState.Ready(article))
            otherHeight = height
            val part = listenToALowParagraph()
            // The window ends right below it: the least growth of the text pushes it behind the floating buttons. In steps,
            // because the text moves a little with the window's height.
            repeat(8) {
                otherHeight = checkNotNull(otherHeight) - with(density) { (bottom() - placeOf(part).bottom - 4f).toDp() }
                waitForIdle()
            }
            assertEquals(4f, bottom() - placeOf(part).bottom, 2f, name)
            val length = length()
            change()
            waitForIdle()
            assertTrue(length() > length * 1.05f, "$name makes the text longer, from $length to ${length()}")
            assertInView(part, name)
        }
    }

    @Test
    fun aPausedReadingDoesNotMoveTheTextWhenTheLinesBreakAnew() = runComposeUiTest {
        show()
        listen(30)
        assertInView(30)
        listen(30, paused = true)
        onRoot().performTouchInput { swipe(Offset(centerX, 300.dp.toPx()), Offset(centerX, 700.dp.toPx()), durationMillis = 200) }
        waitForIdle()
        fun share() = scrollingText().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() / it.maxValue() }
        val left = share()
        otherWidth = 844.dp
        otherHeight = 390.dp
        waitForIdle()
        assertEquals(left, share(), 0.005f)
        state = state.copy(textStep = 3)
        waitForIdle()
        assertEquals(left, share(), 0.005f)
    }

    @Test
    fun theFirstTimeOnASmallScreenWithLargeTextTheParagraphIsBroughtIntoView() = runComposeUiTest {
        listen(3)
        show(width = 320.dp, height = 568.dp, fontScale = 2f)
        waitForIdle()
        val place = placeOf(3)
        assertTrue(place.top in top()..top() + with(density) { 20.dp.toPx() }, "at $place, the text begins at ${top()}")
    }

    @Test
    fun theVoiceDoesNotPullTheTextAwayFromAUserWhoScrolls() = runComposeUiTest {
        show()
        listen(2)
        waitForIdle()
        onRoot().performTouchInput {
            down(Offset(centerX, 600.dp.toPx()))
            moveBy(Offset(0f, -300.dp.toPx()))
        }
        val held = offset()
        assertTrue(held > 0f)
        listen(30) // the finger is still down
        waitForIdle()
        assertEquals(held, offset())
        onRoot().performTouchInput { up() }
        waitForIdle()

        listen(2)
        waitForIdle()
        mainClock.autoAdvance = false
        onRoot().performTouchInput { swipe(Offset(centerX, 600.dp.toPx()), Offset(centerX, 400.dp.toPx()), durationMillis = 80) }
        mainClock.advanceTimeByFrame()
        val flung = offset()
        listen(41) // the finger is gone, but the text still moves
        mainClock.autoAdvance = true
        waitForIdle()
        assertTrue(offset() > flung && placeOf(41).top > boundsOf("Pause").top, "from $flung to ${offset()}, part 41 at ${placeOf(41)}")

        listen(31)
        assertInView(31)
    }

    @Test
    fun pausingLeavesTheTextAloneAndPlayAndTheNextParagraphBringItBack() = runComposeUiTest {
        show()
        listen(20)
        assertInView(20)
        fun scrollAway(): Float {
            onRoot().performTouchInput { swipe(Offset(centerX, 300.dp.toPx()), Offset(centerX, 700.dp.toPx()), durationMillis = 200) }
            waitForIdle()
            return offset()
        }

        val away = scrollAway()
        listen(20, paused = true)
        waitForIdle()
        assertEquals(away, offset(), "paused")
        listen(20)
        assertInView(20)

        listen(20, paused = true)
        scrollAway()
        listen(21, paused = true)
        assertInView(21)
    }

    @Test
    fun theTextGlidesThereUnlessMotionIsReduced() {
        for (reduceMotion in listOf(false, true)) runComposeUiTest {
            state = state.copy(listening = null)
            show(reduceMotion = reduceMotion)
            waitForIdle()
            mainClock.autoAdvance = false
            listen(30)
            val offsets = List(60) {
                mainClock.advanceTimeByFrame()
                offset()
            }.distinct()
            mainClock.autoAdvance = true
            assertInView(30)
            if (reduceMotion) assertEquals(2, offsets.size, "a jump: $offsets") else assertTrue(offsets.size > 5 && offsets == offsets.sorted(), "$offsets")
        }
    }

    // ---- the app in the background --------------------------------------------------------------------------------

    @Test
    fun theVoicePausesWhenTheAppLeavesTheScreenButNotForSomethingOnTopOfIt() = runComposeUiTest {
        val speaker = FakeSpeaker()
        val bus = FakeCommandBus(FakeItemRepository(listOf(item)), FakeSettingsRepository(UserPreferences(readerModeDefault = true)))
        val app = koinApplication {
            modules(
                module {
                    single<ItemRepository> { bus.items }
                    single<CommandBus> { bus }
                    single<SettingsRepository> { bus.settings }
                    single<ReaderRepository> { FakeReaderRepository(ReaderResult.Ready(article)) }
                },
                readerFeatureModule,
            )
        }
        val activity = object : LifecycleOwner, ViewModelStoreOwner {
            override val lifecycle = LifecycleRegistry(this)
            override val viewModelStore = ViewModelStore()
        }
        fun becomes(state: Lifecycle.State) = runOnIdle { activity.lifecycle.currentState = state }
        becomes(Lifecycle.State.RESUMED)
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                KoinIsolatedContext(app) {
                    CompositionLocalProvider(LocalLifecycleOwner provides activity, LocalViewModelStoreOwner provides activity) {
                        Box(Modifier.size(390.dp, 844.dp)) { ReaderRoute(ItemId("a"), ReaderOrigin.Home, false, WidthClass.Compact, {}, {}, speaker::speak) }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithContentDescription("Listen").performClick()
        assertEquals("The headline", speaker.speaking)

        // A permission dialog, or the iPhone's control centre. A wrong pause gets a second to come.
        becomes(Lifecycle.State.STARTED)
        assertFailsWith<ComposeTimeoutException> { waitUntil(timeoutMillis = 1_000) { speaker.speaking == null } }

        becomes(Lifecycle.State.CREATED)
        waitUntil(timeoutMillis = 5_000) { speaker.speaking == null }
        becomes(Lifecycle.State.RESUMED)
        waitForIdle()
        onNodeWithContentDescription("Play").assertIsDisplayed()
        assertNull(speaker.speaking, "it does not start again by itself")
        activity.viewModelStore.clear()
    }
}
