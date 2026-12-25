package com.techgv.stash.feature.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.theme.StashTheme
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.ItemRepository
import com.techgv.stash.core.domain.ReaderRepository
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.model.Accent
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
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
import kotlin.test.assertTrue

// Runs on the iOS simulator and as an Android device test.
@OptIn(ExperimentalTestApi::class)
class ReaderRouteUiTest {
    private val text = ReaderBlock.Paragraph(RichText("A slow reader returns to a page one evening at a time. ".repeat(4)))

    private fun ComposeUiTest.offset(): Float =
        onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()

    @Test
    fun anotherItemInTheTabletsPaneOpensAtItsOwnPlaceAndKeepsIt() = runComposeUiTest {
        val bus = FakeCommandBus(FakeItemRepository(listOf(savedItem("a"), savedItem("b"))), FakeSettingsRepository(UserPreferences(readerModeDefault = true)))
        val app = koinApplication {
            modules(
                module {
                    single<ItemRepository> { bus.items }
                    single<CommandBus> { bus }
                    single<SettingsRepository> { bus.settings }
                    single<ReaderRepository> { FakeReaderRepository(ReaderResult.Ready(ReaderArticle("Title", "example.com", null, 9, List(60) { text }))) }
                },
                readerFeatureModule,
            )
        }
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        var item by mutableStateOf("a")
        setContent {
            StashTheme(ThemeMode.Parchment, Accent.Leather, TextSize.Medium, reduceMotion = true, systemReduceMotion = false) {
                KoinIsolatedContext(app) {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                        Box(Modifier.size(390.dp, 844.dp)) { ReaderRoute(ItemId(item), ReaderOrigin.Home, false, WidthClass.Expanded, {}, {}, FakeSpeaker()::speak) }
                    }
                }
            }
        }
        waitForIdle()
        onRoot().performTouchInput { swipe(Offset(195.dp.toPx(), 700.dp.toPx()), Offset(195.dp.toPx(), 200.dp.toPx()), durationMillis = 100) }
        waitForIdle()
        assertTrue(offset() > 0f)

        item = "b" // its text is there at once, so nothing but the item tells the two apart
        waitForIdle()
        assertEquals(0f, offset())
        owner.viewModelStore.clear()

        val saved = bus.dispatched.filterIsInstance<Command.SaveReadProgress>().map { it.id }
        assertEquals(setOf(ItemId("a")), saved.toSet())
        assertEquals(null, bus.items.get(ItemId("b"))?.readProgress)
    }
}
