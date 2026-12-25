package com.techgv.stash.core.designsystem.component

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.domain.SpokenParagraph
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.reader_listen_next
import com.techgv.stash.core.resources.reader_listen_pause
import com.techgv.stash.core.resources.reader_listen_play
import com.techgv.stash.core.resources.reader_listen_previous
import com.techgv.stash.core.resources.reader_listen_stop
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** Without the space for the system's navigation bar. */
val ListeningBarHeight = 56.dp

/**
 * The bar under a [ReaderModeView] whose article is read aloud: previous paragraph, pause or play, next paragraph, stop.
 * Like every player's, its controls keep their order and direction in right-to-left layouts.
 */
@Composable
fun ListeningBar(paused: Boolean, onPrevious: () -> Unit, onPauseOrPlay: () -> Unit, onNext: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val c = Stash.colors
    val target = Modifier.minimumInteractiveComponentSize()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier.fillMaxWidth().background(c.surface).drawBehind { drawLine(c.outline, Offset.Zero, Offset(size.width, 0f), 1.dp.toPx()) }
                .navBarsPad().height(ListeningBarHeight),
            horizontalArrangement = Arrangement.spacedBy(Stash.spacing.xs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BackButton(stringResource(Res.string.reader_listen_previous), onPrevious, target, icon = StashIcons.previous())
            BackButton(
                stringResource(if (paused) Res.string.reader_listen_play else Res.string.reader_listen_pause), onPauseOrPlay, target,
                icon = if (paused) StashIcons.play() else StashIcons.pause(),
            )
            BackButton(stringResource(Res.string.reader_listen_next), onNext, target, icon = StashIcons.next())
            BackButton(stringResource(Res.string.reader_listen_stop), onStop, target, icon = StashIcons.stop())
        }
    }
}

/** Where the paragraphs that can be read aloud lie on the screen, by their number in the article ([SpokenParagraph.part]). */
internal class SpokenParts(private val scroll: ScrollState) {
    private var window: LayoutCoordinates? = null
    private val places = mutableMapOf<Int, LayoutCoordinates>()
    private val modifiers = mutableMapOf<Int, Modifier>()

    /** In another size the lines of the text break anew. */
    var windowSize by mutableStateOf(IntSize.Zero)
        private set

    /** For the scrolling text's window. */
    val windowModifier = Modifier.onSizeChanged { windowSize = it }.onPlaced { window = it }

    /** For the paragraph [part]: the same one each time, so that a new mark does not draw the whole article again. */
    fun modifier(part: Int): Modifier = modifiers.getOrPut(part) { Modifier.onPlaced { places[part] = it } }

    private fun onScreen(part: Int): Rect? {
        val place = places[part]?.takeIf { it.isAttached } ?: return null
        return window?.takeIf { it.isAttached }?.localBoundingBoxOf(place, clipBounds = false)
    }

    /** The first paragraph with at least [line] pixels of it on the screen; the last one when only pictures or code follow. */
    fun first(line: Float): Int {
        val parts = places.keys.sorted()
        return parts.firstOrNull { part -> onScreen(part)?.let { it.bottom >= line } == true } ?: parts.lastOrNull() ?: SpokenParagraph.TITLE
    }

    /**
     * Brings [part] to [top] pixels below the upper edge when it is not on the screen as a whole, clear of the [covered]
     * pixels at the lower edge. Never while the user scrolls.
     */
    suspend fun follow(part: Int, top: Float, covered: Float, spec: AnimationSpec<Float>) {
        val place = onScreen(part) ?: return
        if (scroll.isScrollInProgress || place.top >= 0f && place.bottom <= scroll.viewportSize - covered) return
        // The headline has a line above it.
        scroll.animateScrollTo(if (part == SpokenParagraph.TITLE) 0 else (scroll.value + place.top - top).roundToInt(), spec)
    }
}

/** Marks the paragraph that is read aloud: a tinted field around the text with a line at its start. */
internal fun Modifier.spokenMark(field: Color, line: Color): Modifier = drawBehind {
    val side = 10.dp.toPx()
    val above = 5.dp.toPx()
    drawRoundRect(field, Offset(-side, -above), Size(size.width + 2 * side, size.height + 2 * above), CornerRadius(6.dp.toPx()))
    val x = if (layoutDirection == LayoutDirection.Rtl) size.width + side else -side
    drawLine(line, Offset(x, -above), Offset(x, size.height + above), 3.dp.toPx())
}
