package com.techgv.stash.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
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
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.techgv.stash.core.designsystem.component.SavedItemCard
import com.techgv.stash.core.designsystem.presentation.NOW
import com.techgv.stash.core.designsystem.presentation.SavedItemCardUi
import com.techgv.stash.core.designsystem.presentation.savedItem
import com.techgv.stash.core.designsystem.presentation.toCardUi
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.domain.SwipeOutcome
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.CardLayout
import com.techgv.stash.core.model.FetchStatus
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import kotlinx.datetime.TimeZone
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A card while the user selects several links. iOS simulator and Android device, in English. */
@OptIn(ExperimentalTestApi::class)
class SelectingCardUiTest {
    private class Host(layout: CardLayout) {
        var checked by mutableStateOf<Boolean?>(null)
        var layout by mutableStateOf(layout)
        val events = mutableListOf<String>()
        var primary = Color.Unspecified
        var onPrimary = Color.Unspecified
    }

    private fun cardTest(
        item: SavedItemCardUi = savedItem().toCardUi(NOW, TimeZone.UTC),
        layout: CardLayout = CardLayout.Comfortable,
        block: ComposeUiTest.(Host) -> Unit,
    ) = runComposeUiTest {
        val host = Host(layout)
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                host.primary = Stash.colors.primary
                host.onPrimary = Stash.colors.onPrimary
                Box(Modifier.width(390.dp).background(Stash.colors.bg)) {
                    SavedItemCard(
                        item, host.layout, SwipeOutcome.Remove, SwipeOutcome.MarkRead,
                        onOpen = { host.events += "open" }, onAction = { host.events += "action:$it" }, onMore = { host.events += "more" },
                        onRetry = { host.events += "retry" }, checked = host.checked,
                    )
                }
            }
        }
        block(host)
    }

    private fun ComposeUiTest.check(host: Host, checked: Boolean?) {
        host.checked = checked
        waitForIdle()
    }

    @Test
    fun aScreenReaderHearsOneToggleThatIsSelectedOrNot() = cardTest { host ->
        val label = onNodeWithTag("item-a").fetchSemanticsNode().config[SemanticsProperties.ContentDescription]
        for (checked in listOf(false, true)) {
            check(host, checked)
            val card = onNodeWithTag("item-a")
            if (checked) card.assertIsSelected() else card.assertIsNotSelected()
            card.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            card.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, label))
            // Selected is spoken by the platform on both systems, "not selected" only on Android.
            card.assert(
                if (checked) SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                else SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not selected"),
            )
            card.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
            onNodeWithContentDescription("More options for", substring = true).assertDoesNotExist()
        }
        check(host, null)
        onNodeWithTag("item-a").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
    }

    @Test
    fun tapAndLongPressStillArriveButNoSwipe() = cardTest { host ->
        check(host, false)
        onNodeWithTag("item-a").performTouchInput { swipeRight(startX = 20f, endX = 20f + 200.dp.toPx(), durationMillis = 300) }
        waitForIdle()
        assertEquals(emptyList(), host.events)
        onNodeWithTag("item-a").performClick()
        onNodeWithTag("item-a").performTouchInput { longClick(durationMillis = 600) }
        waitForIdle()
        assertEquals(listOf("open", "more"), host.events)
    }

    @Test
    fun aTapOnRetryIsATapOnTheCard() = cardTest(item = savedItem(fetchStatus = FetchStatus.Failed).toCardUi(NOW, TimeZone.UTC)) { host ->
        onNodeWithText("Retry", useUnmergedTree = true).performClick()
        check(host, true)
        onNodeWithText("Retry", useUnmergedTree = true).performClick()
        assertEquals(listOf("retry", "open"), host.events)
    }

    @Test
    fun theCheckMarkShowsInEveryLayoutAndMovesNothing() = cardTest { host ->
        fun near(a: Color, b: Color) = abs(a.red - b.red) < 0.06f && abs(a.green - b.green) < 0.06f && abs(a.blue - b.blue) < 0.06f
        for (layout in CardLayout.entries) {
            host.layout = layout
            check(host, null)
            val size = onNodeWithTag("item-a").fetchSemanticsNode().size
            for (checked in listOf(false, true)) {
                check(host, checked)
                assertEquals(size, onNodeWithTag("item-a").fetchSemanticsNode().size, "$layout $checked")
                val pixels = onRoot().captureToImage().toPixelMap()
                fun at(x: Float, y: Float) = pixels[(x * density.density).toInt(), (y * density.density).toInt()]
                // The mark is 24 dp at 4 dp from the top start corner: just inside its ring, then its middle.
                assertEquals(checked, near(at(9f, 16f), host.primary), "$layout $checked: filled")
                if (checked) {
                    val middle = (11..21).flatMap { x -> (11..21).map { y -> at(x.toFloat(), y.toFloat()) } }
                    assertTrue(middle.any { near(it, host.onPrimary) }, "$layout: a check, not only a colour")
                }
            }
        }
    }
}
