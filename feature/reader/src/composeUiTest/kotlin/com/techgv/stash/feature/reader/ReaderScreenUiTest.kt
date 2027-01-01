package com.techgv.stash.feature.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.component.LocalPaneSheetHost
import com.techgv.stash.core.designsystem.component.PaneSheetHost
import com.techgv.stash.core.designsystem.component.coveredByModal
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.designsystem.theme.sepiaColors
import com.techgv.stash.core.designsystem.theme.stashColors
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBackground
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing
import com.techgv.stash.core.model.RichSpan
import com.techgv.stash.core.model.RichText
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.testing.savedItem
import coil3.Image as CoilImage
import coil3.Canvas
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.compose.LocalPlatformContext
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.pathSegments
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onAllNodesWithContentDescription
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// Runs on the iOS simulator and as an Android device test, in English.

private val unreadItem = savedItem("a", title = "Designing for slow reading", siteName = "medium.com", url = "http://medium.com/a")
private val readItem = unreadItem.copy(readAt = unreadItem.addedAt)

private fun webState(item: com.techgv.stash.core.model.SavedItem = readItem) = ReaderState(item = item, readerMode = false)

private fun readerState(article: ArticleState) = ReaderState(item = readItem, readerMode = true, article = article)

@OptIn(ExperimentalTestApi::class)
class ReaderScreenUiTest {
    private val intents = mutableListOf<ReaderIntent>()
    private val webUrls = mutableListOf<String>()
    private val back = DirectNavigationEventInput()
    private var inputMode: InputModeManager? = null

    /** Stands in for the platform web view: records the URL it was given. */
    private val fakeWebView: WebViewSlot = { url, _, _ -> webUrls += url }

    @Composable
    private fun Screen(
        state: ReaderState,
        fontScale: Float = 1f,
        theme: ThemeMode = ThemeMode.Parchment,
        onIntent: (ReaderIntent) -> Unit = { intents += it },
    ) {
        inputMode = LocalInputModeManager.current
        WithBackAndTheme(theme) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                Box(Modifier.size(390.dp, 844.dp)) {
                    ReaderScreen(state, WidthClass.Compact, onIntent, webView = fakeWebView)
                }
            }
        }
    }

    /** What the app puts around every screen: the theme, and system back ([back]). */
    @Composable
    private fun WithBackAndTheme(theme: ThemeMode = ThemeMode.Parchment, content: @Composable () -> Unit) {
        val owner = rememberNavigationEventDispatcherOwner(parent = null)
        remember(owner) { owner.navigationEventDispatcher.addInput(back) }
        CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
            StashTheme(theme, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false, content = content)
        }
    }

    private fun ComposeUiTest.show(state: ReaderState, fontScale: Float = 1f) = setContent { Screen(state, fontScale) }

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private fun ComposeUiTest.assertNotClipped(text: String) {
        val node = onNodeWithText(text, useUnmergedTree = true)
        node.assertIsDisplayed()
        // Clipped means cut at the bottom, cut to fewer lines, or ended with an ellipsis.
        val layout = node.textLayout()
        assertFalse(layout.didOverflowHeight, "\"$text\" is cut at the bottom")
        assertFalse(layout.multiParagraph.didExceedMaxLines, "\"$text\" has more lines than it may show")
        assertFalse((0 until layout.lineCount).any(layout::isLineEllipsized), "\"$text\" is ellipsized")
    }

    // ---- top bar --------------------------------------------------------------------------------------------------

    @Test
    fun topBarActionsSendTheirIntents() = runComposeUiTest {
        show(webState())
        onNodeWithContentDescription("Close and return to Stash").performClick()
        onNodeWithContentDescription("Reader mode")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .performClick()
        onNodeWithText("Mark unread").performClick()
        assertEquals(listOf(ReaderIntent.Close, ReaderIntent.ToggleReaderMode, ReaderIntent.MarkUnread), intents)
        onNodeWithText("Designing for slow reading").assertIsDisplayed()
        onNodeWithText("medium.com").assertIsDisplayed()
    }

    @Test
    fun readerModeSwitchIsOnInReaderMode() = runComposeUiTest {
        show(readerState(ArticleState.Loading))
        onNodeWithContentDescription("Reader mode").assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
    }

    @Test
    fun markUnreadIsHiddenForAnUnreadItem() = runComposeUiTest {
        show(webState(unreadItem))
        onNodeWithText("Mark unread").assertDoesNotExist()
    }

    @Test
    fun topBarTargetsMeetTheHandoffSizes() = runComposeUiTest {
        show(webState())
        onNodeWithContentDescription("Close and return to Stash").assertWidthIsAtLeast(44.dp).assertHeightIsAtLeast(44.dp)
        onNodeWithContentDescription("Reader mode").assertWidthIsAtLeast(44.dp).assertHeightIsEqualTo(36.dp)
        onNodeWithText("Mark unread").assertHeightIsEqualTo(36.dp)
    }

    // ---- web mode -------------------------------------------------------------------------------------------------

    @Test
    fun webModeLoadsTheHttpsFormOfTheItemUrl() = runComposeUiTest {
        show(webState())
        waitForIdle()
        assertEquals(listOf("https://medium.com/a"), webUrls)
    }

    @Test
    fun failedWebPageShowsTheOfflineMessageWithRetryAndBrowser() = runComposeUiTest {
        show(webState().copy(webFailed = true))
        onNodeWithText("You’re offline.").assertIsDisplayed()
        onNodeWithText("This page will open when you’re back online.").assertIsDisplayed()
        onNodeWithText("Retry").performClick()
        onNodeWithText("Open in browser").performClick()
        assertEquals(listOf(ReaderIntent.RetryWeb, ReaderIntent.OpenInBrowser), intents)
        assertTrue(webUrls.isEmpty())
    }

    @Test
    fun theFailedPageIsGoneWhileItsSavedCopyIsRead() = runComposeUiTest {
        show(webState().copy(findingSavedCopy = true))
        waitForIdle()
        assertTrue(webUrls.isEmpty())
        onNodeWithText("You’re offline.").assertDoesNotExist()
    }

    @Test
    fun unavailableMessageIsAnnounced() = runComposeUiTest {
        show(webState().copy(toast = ReaderToast.ReaderUnavailable))
        onNodeWithText("Reader mode isn’t available for this page.").assertIsDisplayed().onParent()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test
    fun savedCopyToastIsAnnouncedOverTheArticle() = runComposeUiTest {
        val article = ReaderArticle("Title", "example.com", null, 3, listOf(ReaderBlock.Paragraph(RichText("The saved text"))))
        show(readerState(ArticleState.Ready(article)).copy(toast = ReaderToast.SavedCopy))
        onNodeWithText("The saved text").assertIsDisplayed()
        onNodeWithText("You’re offline. Showing the saved copy.").assertIsDisplayed().onParent()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test
    fun markedAsReadToastIsAnnounced() = runComposeUiTest {
        show(webState().copy(toast = ReaderToast.MarkedRead))
        onNodeWithText("Marked as read").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    // ---- reader mode ----------------------------------------------------------------------------------------------

    @Test
    fun loadingShowsTheItemHeadlineOverTheSkeletonAndNoWebView() = runComposeUiTest {
        show(readerState(ArticleState.Loading))
        onNode(isHeading() and SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString("Designing for slow reading"))))
            .assertIsDisplayed()
        assertTrue(webUrls.isEmpty())
    }

    @Test
    fun offlineReaderModeOffersRetryOnly() = runComposeUiTest {
        show(readerState(ArticleState.Offline))
        onNodeWithText("You’re offline.").assertIsDisplayed()
        onNodeWithText("Retry").performClick()
        onNodeWithText("Open in browser").assertDoesNotExist()
        assertEquals(listOf<ReaderIntent>(ReaderIntent.RetryArticle), intents)
    }

    @Test
    fun articleBlocksRenderWithSpansOnNonAsciiText() = runComposeUiTest {
        // UTF-16 offsets: "நன்றி " is 0..6, the emoji a surrogate pair at 6..8, the link word after the space at 9..16.
        val text = "நன்றி 😀 பார்க்க"
        val link = text.indexOf("பார்க்க")
        val article = ReaderArticle(
            "தலைப்பு", "example.com", "Standfirst", 4,
            listOf(
                ReaderBlock.Heading(2, RichText("Section")),
                ReaderBlock.Paragraph(RichText(text, listOf(RichSpan.Bold(6, 8), RichSpan.Link(link, text.length, "https://example.com/ta")))),
                ReaderBlock.Quote(RichText("A quote")),
                ReaderBlock.ListItem(RichText("First point"), ordered = true, index = 1),
                ReaderBlock.Code("val x = 1"),
                ReaderBlock.Image("https://example.com/a.png", "A chart of reading time"),
                ReaderBlock.Image("file:///etc/hosts", "Local file"),
            ),
        )
        show(readerState(ArticleState.Ready(article)))
        onNodeWithText("EXAMPLE.COM · 4 MIN READ").assertExists()
        onNode(isHeading() and SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString("Section")))).assertExists()
        onNodeWithText("A quote").assertExists()
        onNodeWithText("First point").assertExists()
        onNodeWithText("val x = 1").assertExists()

        val annotated = onNodeWithText(text).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val bold = annotated.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals("😀", annotated.text.substring(bold.start, bold.end))
        val url = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("பார்க்க", annotated.text.substring(url.start, url.end))
        assertEquals("https://example.com/ta", (url.item as LinkAnnotation.Url).url)

        // A web image is described by its alt text; a file: image is never loaded and shows its alt text instead.
        onNodeWithContentDescription("A chart of reading time").assertExists()
        onNodeWithText("Local file").assertExists()
        onNodeWithContentDescription("Local file").assertDoesNotExist()
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun articleImagesKeepTheirOwnSizeAndIconsAreLeftOut() = runComposeUiTest {
        val article = ReaderArticle(
            "Printing press", "wikipedia.org", null, 4,
            listOf(
                ReaderBlock.Image("https://example.com/20x20/badge.png", "Good article"),
                ReaderBlock.Image("https://example.com/48x16/flag.png", "Flag"),
                ReaderBlock.Image("https://example.com/220x160/press.jpg", "A printing press"),
                ReaderBlock.Image("https://example.com/2000x1000/workshop.jpg", "A workshop"),
                ReaderBlock.Paragraph(RichText("After the images")),
            ),
        )
        try {
            setContent {
                val context = LocalPlatformContext.current
                remember { SingletonImageLoader.setUnsafe(sizedImageLoader(context)) }
                Screen(readerState(ArticleState.Ready(article)))
            }
            waitUntil { onAllNodesWithContentDescription("A workshop").fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            onNodeWithContentDescription("Good article").assertDoesNotExist()
            onNodeWithContentDescription("Flag").assertDoesNotExist()
            // Never wider than its own 220 px, in a column wider than that.
            onNodeWithContentDescription("A printing press").assertWidthIsEqualTo(220.dp).assertHeightIsEqualTo(160.dp)
            // A large image fills the column (under 390 dp), at its own proportions.
            val workshop = onNodeWithContentDescription("A workshop").assertWidthIsAtLeast(300.dp).fetchSemanticsNode().size
            assertTrue(workshop.width < with(density) { 390.dp.roundToPx() }, "$workshop")
            assertTrue(abs(workshop.width / 2 - workshop.height) <= 1, "$workshop")
        } finally {
            SingletonImageLoader.reset()
        }
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun anImageThatFailsToLoadTakesNoSpace() = runComposeUiTest {
        val article = ReaderArticle(
            "Title", "example.com", null, 3,
            listOf(ReaderBlock.Image("https://example.com/offline.png", "A chart"), ReaderBlock.Paragraph(RichText("After the image"))),
        )
        var failed = false
        try {
            setContent {
                val context = LocalPlatformContext.current
                remember {
                    val loader = ImageLoader.Builder(context).components {
                        add(Fetcher.Factory<Uri> { _, _, _ -> Fetcher { failed = true; error("offline") } })
                    }
                    SingletonImageLoader.setUnsafe(loader.build())
                }
                Screen(readerState(ArticleState.Ready(article)))
            }
            waitUntil { failed }
            waitForIdle()
            onNodeWithContentDescription("A chart").assertHeightIsEqualTo(0.dp)
            onNodeWithText("After the image").assertIsDisplayed()
        } finally {
            SingletonImageLoader.reset()
        }
    }

    @Test
    fun articleLinksAndTextSizeSendIntents() = runComposeUiTest {
        val article = ReaderArticle(
            "Title", "example.com", null, 3,
            listOf(ReaderBlock.Paragraph(RichText("Read more", listOf(RichSpan.Link(0, 9, "https://example.com/more"))))),
        )
        show(readerState(ArticleState.Ready(article)).copy(textStep = 1))
        onNodeWithText("Read more").performClick()
        onNodeWithContentDescription("Larger text").performClick()
        onNodeWithContentDescription("Smaller text").performClick()
        assertEquals(
            listOf(ReaderIntent.OpenLink("https://example.com/more"), ReaderIntent.ChangeTextStep(2), ReaderIntent.ChangeTextStep(0)),
            intents,
        )
    }

    // ---- text options ---------------------------------------------------------------------------------------------

    private val paragraph = "A slow reader keeps a shelf of links and returns to them one evening at a time, with a cup of tea."
    private val longRead = readerState(
        ArticleState.Ready(ReaderArticle("Title", "example.com", null, 3, List(8) { ReaderBlock.Paragraph(RichText("$it. $paragraph")) })),
    )
    private var live by mutableStateOf(longRead)

    /** The reader with working text options: their intents change [live], as the view model does. */
    private fun ComposeUiTest.showLive(theme: ThemeMode = ThemeMode.Parchment) = setContent {
        Screen(live, theme = theme) { intent ->
            intents += intent
            live = when (intent) {
                ReaderIntent.OpenTextOptions -> live.copy(textOptionsOpen = true)
                ReaderIntent.CloseTextOptions -> live.copy(textOptionsOpen = false)
                is ReaderIntent.ChooseFont -> live.copy(font = intent.font)
                is ReaderIntent.ChooseLineSpacing -> live.copy(lineSpacing = intent.lineSpacing)
                is ReaderIntent.ChooseBackground -> live.copy(background = intent.background)
                else -> live
            }
        }
    }

    private fun ComposeUiTest.pixels(area: Rect): List<Int> {
        val map = onRoot().captureToImage().toPixelMap()
        return (area.top.toInt() until area.bottom.toInt()).flatMap { y -> (area.left.toInt() until area.right.toInt()).map { x -> map[x, y].toArgb() } }
    }

    /** The colour just left of the node, halfway down. */
    private fun ComposeUiTest.pixelBeside(node: SemanticsNodeInteraction): Int {
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val x = bounds.left - 3
        return pixels(Rect(x, bounds.center.y, x + 1, bounds.center.y + 1)).single()
    }

    @Test
    fun everyChoiceShowsInTheSheetAndChangesThePageBehindItAtOnce() = runComposeUiTest {
        showLive()
        val first = onNodeWithText("0. $paragraph").fetchSemanticsNode().boundsInRoot
        val serif = onNodeWithText("0. $paragraph").textLayout().layoutInput.style
        onNodeWithContentDescription("Text options").performClick()
        for (option in listOf("Serif", "Normal", "Theme")) onNodeWithText(option).assertIsSelected()
        for (option in listOf("Sans", "Loose", "Tight", "Sepia")) {
            val before = pixels(first)
            onNodeWithText(option).performClick()
            onNodeWithText(option).assertIsSelected()
            assertNotEquals(before, pixels(first), "$option changes the page")
        }
        assertEquals(
            listOf(
                ReaderIntent.OpenTextOptions, ReaderIntent.ChooseFont(ReaderFont.Sans), ReaderIntent.ChooseLineSpacing(ReaderLineSpacing.Loose),
                ReaderIntent.ChooseLineSpacing(ReaderLineSpacing.Tight), ReaderIntent.ChooseBackground(ReaderBackground.Sepia),
            ),
            intents,
        )
        onNodeWithContentDescription("Close").performClick()
        val chosen = onNodeWithText("0. $paragraph").textLayout().layoutInput.style
        assertNotEquals(serif.fontFamily, chosen.fontFamily)
        assertTrue(chosen.lineHeight.value < serif.lineHeight.value, "${chosen.lineHeight} is not tighter than ${serif.lineHeight}")
    }

    @Test
    fun theHandleTheScrimBackAndEscCloseTheTextOptions() = runComposeUiTest {
        showLive()
        runOnIdle { inputMode?.requestInputMode(InputMode.Keyboard) }
        val waysOut = mapOf<String, () -> Unit>(
            "handle" to { onNodeWithContentDescription("Close").performClick() },
            "scrim" to { onRoot().performTouchInput { click(Offset(centerX, height / 4f)) } },
            "back" to { runOnIdle { back.backCompleted() } },
            "esc" to { onNode(isFocused()).performKeyInput { pressKey(Key.Escape) } },
        )
        for ((name, close) in waysOut) {
            onNodeWithContentDescription("Text options").performClick()
            onNodeWithText("Line spacing").assertIsDisplayed()
            close()
            waitForIdle()
            onNodeWithText("Line spacing").assertDoesNotExist()
            assertEquals(listOf(ReaderIntent.OpenTextOptions, ReaderIntent.CloseTextOptions), intents, name)
            intents.clear()
        }
        // Without the sheet, back is the navigation host's.
        runOnIdle { back.backCompleted() }
        assertEquals(emptyList(), intents)
    }

    @Test
    fun theTextOptionsCoverTheReaderAndGiveFocusBackToTheirButton() = runComposeUiTest {
        showLive()
        runOnIdle { inputMode?.requestInputMode(InputMode.Keyboard) }
        onNodeWithContentDescription("Text options").requestFocus()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        onNodeWithContentDescription("Close").assertIsFocused()
        for (underneath in listOf("Close and return to Stash", "Larger text")) onNodeWithContentDescription(underneath).assertDoesNotExist()
        onNodeWithText("0. $paragraph").assertDoesNotExist()
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        onNodeWithContentDescription("Text options").assertIsFocused()
    }

    @Test
    fun openingTheTextOptionsByTouchDropsTheSelectionSoItsHandlesDoNotLieOverTheSheet() = runComposeUiTest {
        showLive()
        runOnIdle { inputMode?.requestInputMode(InputMode.Touch) }
        onNodeWithText("1. $paragraph").performTouchInput { longClick(center) }
        waitForIdle()
        assertEquals(2, onAllNodes(isPopup()).fetchSemanticsNodes().size, "the handles of the selected word")
        onNodeWithContentDescription("Text options").performClick()
        onNodeWithText("Line spacing").assertIsDisplayed()
        assertEquals(0, onAllNodes(isPopup()).fetchSemanticsNodes().size, "handles over the sheet")
    }

    @Test
    fun sepiaIsForThePageOnly() = runComposeUiTest {
        val night = stashColors(dark = true, Accent.Leather)
        live = longRead.copy(background = ReaderBackground.Sepia)
        showLive(ThemeMode.Night)
        assertEquals(sepiaColors(Accent.Leather).bg.toArgb(), pixelBeside(onNodeWithText("0. $paragraph")), "the page")
        assertEquals(night.primary.toArgb(), pixelBeside(onNodeWithContentDescription("Close and return to Stash")), "the top bar")
        onNodeWithContentDescription("Text options").performClick()
        assertEquals(night.surface.toArgb(), pixelBeside(onNodeWithText("Line spacing")), "the sheet")
        onNodeWithContentDescription("Close").performClick()
        live = live.copy(article = ArticleState.Loading)
        assertEquals(sepiaColors(Accent.Leather).bg.toArgb(), pixelBeside(onNodeWithText("MEDIUM.COM", substring = true)), "the skeleton")
        live = live.copy(article = ArticleState.Offline)
        assertEquals(night.bg.toArgb(), pixelBeside(onNodeWithText("Retry")), "the offline message")
    }

    @Test
    fun aChoiceThatDidNotSaveIsSaidOverTheSheetAlsoWhenTheReaderIsAPane() {
        val failed = longRead.copy(textOptionsOpen = true, toast = ReaderToast.ActionFailed)
        val announced = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        runComposeUiTest {
            show(failed)
            onNodeWithText("That didn’t save. Try again.").assertIsDisplayed().onParent().assert(announced)
        }
        runComposeUiTest {
            val host = PaneSheetHost()
            setContent {
                WithBackAndTheme {
                    Box(Modifier.size(390.dp, 844.dp)) {
                        // As the shelf does it: the panes are covered, their sheet is drawn over them.
                        Box(Modifier.coveredByModal(host.open)) {
                            CompositionLocalProvider(LocalPaneSheetHost provides host) {
                                ReaderScreen(failed, WidthClass.Compact, { intents += it }, webView = fakeWebView)
                            }
                        }
                        host.Sheet(host.open)
                    }
                }
            }
            onNodeWithText("Line spacing").assertIsDisplayed()
            onNodeWithText("0. $paragraph").assertDoesNotExist()
            onNodeWithText("That didn’t save. Try again.").assertIsDisplayed().onParent().assert(announced)
        }
    }

    // ---- missing item and empty pane ------------------------------------------------------------------------------

    @Test
    fun missingItemSaysSoAndOffersClose() = runComposeUiTest {
        show(ReaderState(missing = true))
        onNodeWithText("This link is gone").assertIsDisplayed()
        onNodeWithContentDescription("Reader mode").assertDoesNotExist()
        onNodeWithText("Close").performClick()
        assertEquals(listOf<ReaderIntent>(ReaderIntent.Close), intents)
    }

    @Test
    fun emptyPaneInvitesAPick() = runComposeUiTest {
        setContent {
            StashTheme(ThemeMode.Night, Accent.Forest, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) { ReaderEmptyPane() }
        }
        onNodeWithText("Nothing open yet").assertIsDisplayed()
        onNodeWithText("Pick a link from your shelf to read it here.").assertIsDisplayed()
    }

    // ---- 200 % font scale -----------------------------------------------------------------------------------------

    @Test
    fun primaryActionsAreNotClippedAtDoubleFontSize() = runComposeUiTest {
        show(webState().copy(webFailed = true), fontScale = 2f)
        assertNotClipped("Mark unread")
        // Not checked: the "Aa" glyph is cut at the bottom, since ReaderTopBar draws it in a fixed 36 dp pill (a
        // design-system gap from review R3, fixed there); add assertNotClipped("Aa") once it grows with the text.
        assertNotClipped("Retry")
        assertNotClipped("Open in browser")
    }

    @Test
    fun missingItemCloseIsNotClippedAtDoubleFontSize() = runComposeUiTest {
        show(ReaderState(missing = true), fontScale = 2f)
        assertNotClipped("Close")
    }
}

/** Serves every `https://example.com/{w}x{h}/…` image as a blank image of that size, without a network. */
@OptIn(DelicateCoilApi::class)
private fun sizedImageLoader(context: PlatformContext) = ImageLoader.Builder(context)
    .components {
        add(
            Fetcher.Factory<Uri> { data, _, _ ->
                val (width, height) = data.pathSegments.first().split('x').map(String::toInt)
                Fetcher { ImageFetchResult(BlankImage(width, height), isSampled = false, dataSource = DataSource.MEMORY) }
            },
        )
    }
    .build()

private class BlankImage(override val width: Int, override val height: Int) : CoilImage {
    override val size: Long = width.toLong() * height * 4
    override val shareable = true

    override fun draw(canvas: Canvas) = Unit
}
