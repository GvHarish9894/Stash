package com.techgv.stash.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What a link opens. Every link is an object of its own (no data classes, no singletons), so the same link twice in a row
 * is two links, also when the second arrives while the first is being opened.
 */
sealed interface DeepLink {
    /** The id may no longer exist (a widget row can outlive its item): the reader handles that. */
    class Reader(val itemId: String) : DeepLink

    /** The shelf with the Add-link sheet open. */
    class Add : DeepLink

    class Search : DeepLink

    /** The shortest unread item, as the streak sheet's "Read something short" opens it. */
    class ReadShort : DeepLink
}

/**
 * Hand-over point for links into the app: notification taps, widget rows, the app icon's shortcuts and `stash://` URLs.
 *
 * The platform shell calls [open] with the URL; the navigation host observes [pending], opens what the link asks for with
 * Home underneath, and calls [consumed] with the link it handled. Process-wide because a link can arrive before the UI
 * exists. Android calls [open] from `onNewIntent`, and from `onCreate` only when `savedInstanceState == null`
 * (otherwise every rotation opens the link again).
 */
object DeepLinks {
    private val state = MutableStateFlow<DeepLink?>(null)
    val pending: StateFlow<DeepLink?> = state

    /** Makes the link in [url] the pending one. A URL that is no link of this app changes nothing and returns false. */
    fun open(url: String): Boolean {
        state.value = read(url) ?: return false
        return true
    }

    /** Clears [link] and returns true if it is still the pending one; a newer link that arrived meanwhile stays. */
    fun consumed(link: DeepLink): Boolean = state.compareAndSet(link, null)

    private fun read(url: String): DeepLink? = when (val address = url.substringBefore('?').substringBefore('#')) {
        "stash://add" -> DeepLink.Add()
        "stash://search" -> DeepLink.Search()
        // Marks an item read, so it is not in the scheme the app registers, which any web page can open on iOS: only the
        // app icon's shortcuts send it.
        "stash-shortcut://read-short" -> DeepLink.ReadShort()
        else -> address.removePrefix("stash://reader/").takeIf { it != address && it.isNotEmpty() && '/' !in it }
            ?.let { DeepLink.Reader(it) }
    }
}
