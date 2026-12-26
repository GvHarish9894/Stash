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

    /** How much of the page shows at once. */
    val height: Float

    /** False on a page the user reached through a link of the article. */
    val onArticle: Boolean

    fun moveTo(offset: Float)
}

/**
 * Finds the place in the article's web page where the user left it, and reports where they scroll from there.
 *
 * A page also scrolls without the user: to the top while it loads, to an anchor, to its new end when it gets shorter.
 * Such a position must never pass for the user's, so a scroll counts only once they touched the page or the search for the
 * old place is over, and only when it is no further than a finger can go. Nothing counts on a page behind a link.
 *
 * The web view sets [page], and calls [started] and [loaded] for every document it shows and [scrolled] on every scroll.
 */
internal class WebPlace(startAt: Float, private val onScrolled: (Float) -> Unit) {
    var page: WebScroll? = null

    /** Where the user is in the article, as a share of its page. */
    private var share = startAt

    /** The user touched the page: it is not moved under their finger any more, and its scrolls are theirs. */
    private var touched = false

    /** The search is over: from now on scrolls are the user's, also those by keyboard or screen reader. */
    private var settled = false

    /** This document shows where the user is: the search or the engine put it there, or they scrolled it there. */
    private var found = false
    private var isLoaded = false
    private var width = 0
    private var lastOffset = 0f

    /** The engine may have shown this document before, and then puts it back more exactly than a share can. */
    private var engineMayKnow = false
    private var isFirst = true

    /** The server answered with an error: the next document, and then this one, tells about that and is not the article. */
    private var nextIsError = false
    private var isError = false

    /** True starts a search, false ends the one that runs. */
    private val searches = Channel<Boolean>(Channel.CONFLATED)

    /** The server answered the request for the next document with an error; called before its [started]. */
    fun httpError() {
        nextIsError = true
    }

    /** Another document shows: the article, a page behind a link, or the article again after Back. */
    fun started() {
        engineMayKnow = !isFirst
        isFirst = false
        isError = nextIsError
        nextIsError = false
        isLoaded = false
        forget()
        searches.trySend(false)
    }

    fun loaded() {
        if (isLoaded) return // to Android, a jump within the page ends like a load
        isLoaded = true
        // What was reported while it loaded was a share of a shorter page.
        if (found) report()
        searches.trySend(true)
    }

    /** In another [width] the lines break anew: the same share is another offset, and what the engine knows is wrong. */
    fun laidOut(width: Int) {
        val resized = this.width != 0 && this.width != width
        this.width = width
        if (!resized) return
        engineMayKnow = false
        forget()
        if (isLoaded) searches.trySend(true)
    }

    fun touched() {
        touched = true
    }

    fun scrolled() {
        val page = page ?: return
        val from = lastOffset
        lastOffset = page.offset
        if (!touched && !settled) return
        // More than a screen at once is no finger: a contents link, or Back from it; a page that got shorter; one whose
        // process iOS ended. The place stays the old one until the user scrolls on from there.
        if (abs(page.offset - from) > page.height) return
        // Touched before it was put at its place, a page stays at the top. A nudge there is not worth the saved place.
        if (!found && share > 0f && !page.isPastTheTop()) return
        found = true
        report()
    }

    /** A screen down, or at the end of a shorter page; while a page loads, its end is not the end. */
    private fun WebScroll.isPastTheTop() = offset >= (if (isLoaded) minOf(height, range) else height)

    /** Runs the searches, for as long as the web view shows. */
    suspend fun run() = searches.receiveAsFlow().collectLatest { if (it) search() }

    /** Looks more than once: the page gets its layout after it has loaded, and pictures change its length later still. */
    private suspend fun search() {
        if (engineMayKnow) delay(LOOK_MILLIS) // its turn first
        var looks = if (share > 0f) LOOKS else 0
        while (looks-- > 0 && look()) delay(LOOK_MILLIS)
        settled = true
    }

    /** Moves the page to its place. False when that is not, or no longer, to be done. */
    private fun look(): Boolean {
        val page = page ?: return false
        if (touched || isError || !page.onArticle) return false
        found = true
        if (engineMayKnow && page.offset > 0f) return false
        engineMayKnow = false
        page.moveTo(share * page.range)
        return true
    }

    private fun report() {
        val page = page?.takeIf { it.onArticle && !isError } ?: return
        share = ReadProgress.share(page.offset, page.range) ?: return
        onScrolled(share)
    }

    private fun forget() {
        touched = false
        settled = false
        found = false
    }

    internal companion object {
        /** Two seconds of looks. */
        const val LOOKS = 8
        const val LOOK_MILLIS = 250L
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
