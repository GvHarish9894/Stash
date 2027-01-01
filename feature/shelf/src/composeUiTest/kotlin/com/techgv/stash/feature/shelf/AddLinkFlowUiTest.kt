package com.techgv.stash.feature.shelf

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.paging.compose.collectAsLazyPagingItems
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.TextSize
import com.techgv.stash.core.model.ThemeMode
import com.techgv.stash.core.testing.FakeCommandBus
import com.techgv.stash.core.testing.FakeItemRepository
import com.techgv.stash.core.testing.TestClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The real [ShelfViewModel] over the repository fakes, driven through the Add-link sheet. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class AddLinkFlowUiTest {
    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun fastTypingLosesNothingWhenTheStateArrivesLate() = runComposeUiTest {
        // The view model works only when told to, as on a busy phone. Its scheduler is its own: the screen's clock,
        // which draws a frame between two keys, must not run it.
        val viewModelWork = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(viewModelWork))
        fun catchUp() {
            viewModelWork.runCurrent()
            waitForIdle()
        }
        val clock = TestClock()
        val repo = FakeItemRepository(emptyList(), clock)
        val bus = FakeCommandBus(repo)
        val vm = ShelfViewModel(repo, bus, bus.settings, bus.streak, clock, repo.zones)
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                val state by vm.state.collectAsState()
                ShelfScreen(state, vm.addLinkUrl, vm.rows.collectAsLazyPagingItems(), WidthClass.Compact, { 10.seconds }, {}, vm::onIntent)
            }
        }
        catchUp()
        onNodeWithText("Add link").performClick()
        catchUp()

        val typed = "en.wikipedia.org/wiki/Bookbinding"
        val field = onNodeWithContentDescription("URL")
        for (burst in typed.chunked(4)) {
            for (key in burst) field.performTextInput(key.toString())
            catchUp()
        }

        assertEquals(typed, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        onNodeWithText("Save to shelf").performClick()
        catchUp()
        assertEquals("https://$typed", repo.items.value.single().url)
    }
}
