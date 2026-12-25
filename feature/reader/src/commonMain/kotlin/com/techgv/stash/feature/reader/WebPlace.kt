package com.techgv.stash.feature.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import com.techgv.stash.core.domain.ReadProgress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.math.abs

/** What [WebPlace] needs of a platform web view. Offsets are in the view's own units, 0 at the top of the page. */
internal interface WebScroll {
    val offset: Float

    /** How far the page can scroll; 0 when it fits on the screen or has no layout yet. */
    val range: Float

    /** False on a page the user reached through a link of the article. */
    val onArticle: Boolean

    fun moveTo(offset: Float)
}

/**
 * Finds the place in the article's web page where the user left it, and reports where they scroll from there.
 *
 * A page also scrolls without the user: to the top while it loads, to an anchor, to where the engine had it before a
 * rotation. Such a position must never pass for the user's, so a scroll counts only once they touched the page or the
 * search for the old place is over. Nothing counts on a page behind a link.
 *
 * The web view sets [page], and calls [started] and [loaded] for every document it shows and [scrolled] on every scroll.
 */
internal class WebPlace(startAt: Float, private val onScrolled: (Float) -> Unit) {
    var page: WebScroll? = null

    /** Where the user is in the article, as a share of its page. */
    private var share = startAt

    /** The user touched the page: it is not moved under their finger any more, and its scrolls are theirs. */
    private var touched = false

    /** The search is over: from now on every scroll is the user's, also by keyboard or screen reader. */
    private var settled = false

    /** The user scrolled this document. */
    private var moved = false
    private var isLoaded = false
    private var width = 0

    /** The search moves the page only from here; elsewhere the engine or the page itself has put it. Null: from anywhere. */
    private var movableFrom: Float? = null
    private var isFirst = true

    /** True starts a search, false ends the one that runs. */
    private val searches = Channel<Boolean>(Channel.CONFLATED)

    /** The web view reopens a page it had before (a rotation) and puts it back itself; the search helps if that fails. */
    fun reopened() {
        movableFrom = 0f
    }

    /** Another document shows: the article, a page behind a link, or the article again after Back. */
    fun started() {
        if (!isFirst) movableFrom = 0f
        isFirst = false
        isLoaded = false
        forget()
        searches.trySend(false)
    }

    fun loaded() {
        isLoaded = true
        // What was reported while it loaded was a share of a shorter page.
        if (moved) report()
        searches.trySend(true)
    }

    /** In another [width] the lines break anew, and the same share of the page is another offset. */
    fun laidOut(width: Int) {
        val resized = this.width != 0 && this.width != width
        this.width = width
        if (!resized || !isLoaded) return
        movableFrom = null
        forget()
        searches.trySend(true)
    }

    fun touched() {
        touched = true
    }

    fun scrolled() {
        if (!touched && !settled) return
        moved = true
        report()
    }

    /** Runs the searches, for as long as the web view shows. */
    suspend fun run() = searches.receiveAsFlow().collectLatest { if (it) search() }

    /** Looks more than once: pictures and late parts change the page's length after it has loaded. */
    private suspend fun search() {
        repeat(if (share > 0f) LOOKS else 0) {
            val page = page ?: return
            val from = movableFrom?.coerceAtMost(page.range)
            if (!touched && page.onArticle && (from == null || abs(page.offset - from) <= SAME_PLACE)) {
                page.moveTo(share * page.range)
                movableFrom = page.offset
                delay(LOOK_MILLIS)
            }
        }
        settled = true
    }

    private fun report() {
        val page = page?.takeIf { it.onArticle } ?: return
        share = ReadProgress.share(page.offset, page.range) ?: return
        onScrolled(share)
    }

    private fun forget() {
        touched = false
        settled = false
        moved = false
    }

    internal companion object {
        /** Two seconds of looks. */
        const val LOOKS = 8
        const val LOOK_MILLIS = 250L

        /** The engines round the offset they are given. */
        private const val SAME_PLACE = 2f
    }
}

/** The [WebPlace] of a web view that opens at [startAt], working for as long as the view is in the composition. */
@Composable
internal fun rememberWebPlace(startAt: Float, onEvent: (WebEvent) -> Unit): WebPlace {
    val events by rememberUpdatedState(onEvent)
    val place = remember { WebPlace(startAt) { events(WebEvent.Scrolled(it)) } }
    LaunchedEffect(place) { place.run() }
    return place
}

/** Tells [place] when the user touches the web view this is on and how wide it is; takes no touch from the page. */
internal fun Modifier.follow(place: WebPlace): Modifier = onSizeChanged { place.laidOut(it.width) }.pointerInput(place) {
    awaitPointerEventScope {
        while (true) {
            val type = awaitPointerEvent(PointerEventPass.Initial).type
            if (type == PointerEventType.Press || type == PointerEventType.Scroll) place.touched()
        }
    }
}
