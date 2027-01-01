package com.techgv.stash.core.domain

/**
 * How far an article is read, as the share of its page that is scrolled past.
 *
 * shortcut: one number for the web page and reader mode, exact only in the mode it was measured in (a web page also has
 * menus and comments to scroll past); keep one per mode if "about there" is not good enough.
 */
object ReadProgress {
    /** Below this the article is not started: a page moves that much before anyone reads. */
    private const val STARTED = 0.03f

    /** From here on it is finished: the rest of the page is on the screen. */
    private const val FINISHED = 0.97f

    /** The share, 0..1, of a page scrolled to [offset] that can scroll as far as [range]; null when it fits on the screen. */
    fun share(offset: Float, range: Float): Float? = if (range > 0f) (offset / range).coerceIn(0f, 1f) else null

    /** What an item keeps of [share]: null when not started, finished or no share at all, so it opens at the top. */
    fun kept(share: Float): Float? = share.takeIf { it >= STARTED && it < FINISHED }
}
