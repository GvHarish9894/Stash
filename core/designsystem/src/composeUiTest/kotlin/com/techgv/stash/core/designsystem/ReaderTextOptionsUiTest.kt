package com.techgv.stash.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.techgv.stash.core.designsystem.component.ProvideReaderColors
import com.techgv.stash.core.designsystem.component.ReaderModeView
import com.techgv.stash.core.designsystem.component.TextOptionsSheet
import com.techgv.stash.core.designsystem.component.Txt
import com.techgv.stash.core.designsystem.theme.READER_TEXT_STEPS
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.designsystem.theme.StashFonts
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.designsystem.theme.StashTypography
import com.techgv.stash.core.designsystem.theme.accentColor
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBackground
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing
import com.techgv.stash.core.model.RichText
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The reader's font, line spacing and sepia page, and the sheet that sets them. iOS simulator and Android device, in English.

private val article = ReaderArticle(
    "Headline", "medium.com", "Standfirst", 3,
    listOf(
        ReaderBlock.Heading(2, RichText("Section")),
        ReaderBlock.Paragraph(RichText("Paragraph")),
        ReaderBlock.Quote(RichText("Quote")),
        ReaderBlock.ListItem(RichText("Item"), ordered = true, index = 1),
        ReaderBlock.Code("code"),
    ),
)

@OptIn(ExperimentalTestApi::class)
class ReaderTextOptionsUiTest {
    private lateinit var fonts: StashFonts
    private lateinit var type: StashTypography

    @Composable
    private fun Themed(theme: ThemeMode = ThemeMode.Parchment, accent: Accent = Accent.Leather, fontScale: Float = 1f, content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            StashTheme(theme, accent, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                fonts = Stash.fonts
                type = Stash.type
                content()
            }
        }
    }

    private fun ComposeUiTest.styleOf(text: String): TextStyle {
        val results = mutableListOf<TextLayoutResult>()
        onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single().layoutInput.style
    }

    // ---- the page -------------------------------------------------------------------------------------------------

    @Test
    fun theFontIsForTheHeadlineAndTheTextOnly() = runComposeUiTest {
        var font by mutableStateOf(ReaderFont.Serif)
        setContent { Themed { ReaderModeView(article, 1, {}, font = font) } }
        for ((choice, family) in listOf(ReaderFont.Serif to fonts.lora, ReaderFont.Sans to fonts.inter)) {
            font = choice
            waitForIdle()
            for (part in listOf("Headline", "Standfirst", "Section", "Paragraph", "Quote", "Item", "1.")) {
                assertEquals(family, styleOf(part).fontFamily, "$choice $part")
            }
            assertEquals(fonts.inter, styleOf("MEDIUM.COM · 3 MIN READ").fontFamily, "$choice kicker")
            assertEquals(FontFamily.Monospace, styleOf("code").fontFamily, "$choice code")
        }
    }

    @Test
    fun lineSpacingScalesTheTextAtEveryStepAndLeavesTheHeadline() = runComposeUiTest {
        var step by mutableStateOf(0)
        var spacing by mutableStateOf(ReaderLineSpacing.Normal)
        setContent { Themed { ReaderModeView(article, step, {}, lineSpacing = spacing) } }
        for (s in 0 until READER_TEXT_STEPS) {
            for (choice in ReaderLineSpacing.entries) {
                step = s
                spacing = choice
                waitForIdle()
                val head = styleOf("Headline")
                assertEquals(type.readerHead[s].fontSize to type.readerHead[s].lineHeight, head.fontSize to head.lineHeight, "headline, $choice")
                val body = styleOf("Paragraph")
                assertEquals(type.readerBody[s].fontSize, body.fontSize)
                val section = styleOf("Section")
                assertTrue(section.lineHeight.value >= section.fontSize.value * 1.19f, "step $s, $choice: the lines of a heading run together")
                // Normal is the design's own line height, unchanged, for the text and its headings.
                if (choice == ReaderLineSpacing.Normal) {
                    assertEquals(type.readerBody[s].lineHeight, body.lineHeight)
                    assertEquals(type.readerBody[s].lineHeight, section.lineHeight)
                }
                val times = body.lineHeight.value / body.fontSize.value
                val expected = when (choice) {
                    ReaderLineSpacing.Tight -> 1.33f..1.36f
                    ReaderLineSpacing.Normal -> 1.52f..1.54f
                    ReaderLineSpacing.Loose -> 1.79f..1.82f
                }
                assertTrue(times in expected, "step $s, $choice: $times times the font size")
            }
        }
    }

    @Test
    fun sepiaIsTheSamePaperInBothThemesAndStaysInsideThePage() {
        for (theme in listOf(ThemeMode.Parchment, ThemeMode.Night)) runComposeUiTest {
            var around = Color.Unspecified
            var page = Color.Unspecified
            var link = Color.Unspecified
            var selection = Color.Unspecified
            setContent {
                Themed(theme, Accent.Forest) {
                    around = Stash.colors.bg
                    Column {
                        Box(Modifier.size(100.dp, 40.dp).background(Stash.colors.bg).testTag("around"))
                        Box(Modifier.size(390.dp, 600.dp).testTag("page")) {
                            ProvideReaderColors(ReaderBackground.Sepia) {
                                page = Stash.colors.bg
                                link = Stash.colors.primary
                                selection = LocalTextSelectionColors.current.handleColor
                                ReaderModeView(article, 1, {})
                            }
                        }
                    }
                }
            }
            fun corner(tag: String) = onNodeWithTag(tag).captureToImage().toPixelMap()[2, 2].toArgb()
            assertEquals(Color(0xFFE8D5AE), page, "$theme")
            assertEquals(page.toArgb(), corner("page"), "$theme")
            assertEquals(around.toArgb(), corner("around"), "$theme")
            // Links and the selection take the accent made for paper, not the dark theme's.
            assertEquals(accentColor(Accent.Forest, dark = false), link, "$theme")
            assertEquals(link, selection, "$theme")
        }
    }

    /** How far the top of a lone "l" leans to the right of its foot, as a share of its height. */
    private fun lean(style: FontStyle): Float {
        var lean = 0f
        runComposeUiTest {
            setContent {
                Themed {
                    Box(Modifier.size(120.dp).background(Color.White).testTag("glyph")) {
                        Txt("l", Stash.type.body.copy(fontFamily = Stash.fonts.inter, fontStyle = style, fontSize = 80.sp, lineHeight = 100.sp), Color.Black)
                    }
                }
            }
            val pixels = onNodeWithTag("glyph").captureToImage().toPixelMap()
            fun ink(y: Int) = (0 until pixels.width).filter { pixels[it, y].red < 0.5f }
            val rows = (0 until pixels.height).filter { ink(it).isNotEmpty() }
            lean = ((ink(rows.first()).average() - ink(rows.last()).average()) / rows.size).toFloat()
        }
        return lean
    }

    /** Inter has no italic file, so the platform slants the upright one. */
    @Test
    fun italicIsSlantedInTheSansFont() {
        assertTrue(lean(FontStyle.Normal) in -0.02f..0.02f, "upright: ${lean(FontStyle.Normal)}")
        assertTrue(lean(FontStyle.Italic) in 0.1f..0.35f, "italic: ${lean(FontStyle.Italic)}")
    }

    // ---- the floating button --------------------------------------------------------------------------------------

    @Test
    fun textOptionsIsAButtonWithAFullTouchTarget() = runComposeUiTest {
        var opened = 0
        setContent { Themed { ReaderModeView(article, 1, {}, onTextOptions = { opened++ }) } }
        val button = onNodeWithContentDescription("Text options")
        button.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        assertEquals(1, opened)
        val node = button.fetchSemanticsNode()
        val target = with(node.layoutInfo.density) { node.touchBoundsInRoot.let { it.width.toDp() to it.height.toDp() } }
        assertTrue(target.first >= 48.dp && target.second >= 48.dp, "touch target $target")
    }

    @Test
    fun aFourthFloatingButtonFitsOnASmallPhoneAt200Percent() = runComposeUiTest {
        setContent { Themed(fontScale = 2f) { Box(Modifier.size(320.dp, 568.dp)) { ReaderModeView(article, 1, {}) } } }
        val density = onNodeWithContentDescription("Text options").fetchSemanticsNode().layoutInfo.density
        val group = listOf("Smaller text", "Larger text", "Text options").map { onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot }
        // Side by side on one line, with more than another button's width free at the start.
        assertTrue(group.maxOf { it.top } < group.minOf { it.bottom }, "$group")
        val free = with(density) { group.minOf { it.left }.toDp() }
        assertTrue(free >= 48.dp + 16.dp, "free at the start: $free")
    }

    // ---- the sheet ------------------------------------------------------------------------------------------------

    @Test
    fun theSheetShowsTheChoicesAndReportsEachOneByItself() = runComposeUiTest {
        val chosen = mutableListOf<Any>()
        setContent {
            Themed {
                TextOptionsSheet(
                    true, ReaderFont.Sans, { chosen += it }, ReaderLineSpacing.Loose, { chosen += it }, ReaderBackground.Sepia, { chosen += it },
                    onDismiss = {},
                )
            }
        }
        onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Text options")).assertExists()
        onNodeWithText("Text options").assert(isHeading())
        for (title in listOf("Font", "Line spacing", "Background")) onNodeWithText(title).assertExists()
        for (option in listOf("Sans", "Loose", "Sepia")) onNodeWithText(option).assertIsSelected()
        for (option in listOf("Serif", "Tight", "Normal", "Theme")) {
            onNodeWithText(option).assertIsNotSelected()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .onParent().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))
            onNodeWithText(option).performClick()
        }
        assertEquals(listOf<Any>(ReaderFont.Serif, ReaderLineSpacing.Tight, ReaderLineSpacing.Normal, ReaderBackground.Theme), chosen)
    }

    @Test
    fun theSheetsLabelsAreWholeAt200Percent() = runComposeUiTest {
        setContent {
            Themed(fontScale = 2f) {
                Box(Modifier.size(360.dp, 640.dp)) {
                    TextOptionsSheet(true, ReaderFont.Serif, {}, ReaderLineSpacing.Normal, {}, ReaderBackground.Theme, {}, onDismiss = {})
                }
            }
        }
        for (label in listOf("Text options", "Font", "Serif", "Sans", "Line spacing", "Tight", "Normal", "Loose", "Background", "Theme", "Sepia")) {
            val results = mutableListOf<TextLayoutResult>()
            onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
            val layout = results.single()
            assertTrue(!layout.didOverflowHeight && !layout.isLineEllipsized(0), "\"$label\" is cut")
        }
    }
}
