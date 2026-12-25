package com.techgv.stash.feature.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalPlatformWindowInsets
import androidx.compose.ui.platform.PlatformInsets
import androidx.compose.ui.platform.PlatformWindowInsets
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.RichText
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.testing.savedItem
import kotlin.test.Test
import kotlin.test.assertEquals

/** The system's navigation bar beside and below the listening bar. Compose lets only iOS tests set window insets. */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class ReaderListeningInsetsTest {
    @Test
    fun textAndBarKeepClearOfTheNavigationBarOnceOnEachSide() = runComposeUiTest {
        val article = ReaderArticle("Title", "example.com", null, 3, List(20) { ReaderBlock.Paragraph(RichText("Paragraph $it")) })
        var state by mutableStateOf(ReaderState(item = savedItem("a"), readerMode = true, article = ArticleState.Ready(article)))
        fun px(dp: Int) = with(density) { dp.dp.roundToPx() }
        val insets = object : PlatformWindowInsets {
            override val navigationBars = PlatformInsets(right = px(40), bottom = px(20))
        }
        setContent {
            val owner = rememberNavigationEventDispatcherOwner(parent = null)
            CompositionLocalProvider(LocalPlatformWindowInsets provides insets, LocalNavigationEventDispatcherOwner provides owner) {
                StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                    Box(Modifier.size(844.dp, 390.dp)) { ReaderScreen(state, WidthClass.Medium, {}, webView = { _, _, _, _ -> }) }
                }
            }
        }
        fun bounds(label: String) = onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot
        val alone = bounds("Text options")
        state = state.copy(listening = Listening(0))
        waitForIdle()
        val withBar = bounds("Text options")
        assertEquals(alone.right, withBar.right, "the floating buttons stay clear of a bar at the side")
        assertEquals(alone.bottom - px(56), withBar.bottom, 1f, "and make room for the listening bar, not for the bottom inset twice")
        assertEquals(px(390 - 20) - px(6).toFloat(), bounds("Pause").bottom, 1f, "44 dp buttons in the middle of 56 dp above the inset")
    }
}
