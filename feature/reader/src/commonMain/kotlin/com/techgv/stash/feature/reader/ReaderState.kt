package com.techgv.stash.feature.reader

import androidx.compose.runtime.Immutable
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBackground
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing
import com.techgv.stash.core.model.SavedItem

/** Where the reader was opened from; Close returns there (handoff: Home, Search or Archive; a link opens over Home). */
enum class ReaderOrigin { Home, Search, Archive, Link }

/** Reader-mode text for the open item. */
sealed interface ArticleState {
    /** Not asked for yet: reader mode has not been on. */
    data object Idle : ArticleState
    data object Loading : ArticleState
    data class Ready(val article: ReaderArticle) : ArticleState

    /** Reader mode cannot extract this page; the screen stays in web mode. */
    data object Unavailable : ArticleState
    data object Offline : ArticleState
}

/** Short messages at the bottom of the reader. */
enum class ReaderToast { MarkedRead, BackOnUnread, ReaderUnavailable, SavedCopy, ActionFailed, NoVoice, ListenFailed }

/** "Listen" reads the paragraph [part] (see `SpokenParagraph`), or is [paused] and will start it again. */
@Immutable
data class Listening(val part: Int, val paused: Boolean = false)

@Immutable
data class ReaderState(
    /** Null while loading, and when [missing]. */
    val item: SavedItem? = null,
    /** The item does not exist (any more): a widget row or notification outlived it. */
    val missing: Boolean = false,
    /** Null until the "Open in reader mode" setting is read, so the web view never starts for a reader-mode open. */
    val readerMode: Boolean? = null,
    val article: ArticleState = ArticleState.Idle,
    /** Reader-mode text step, 0..3, from the settings. */
    val textStep: Int = 1,
    /** Reader-mode font, line spacing and page colour, from the settings. */
    val font: ReaderFont = ReaderFont.Serif,
    val lineSpacing: ReaderLineSpacing = ReaderLineSpacing.Normal,
    val background: ReaderBackground = ReaderBackground.Theme,
    /** The user opened "Text options" and has not closed it; see [showTextOptions]. */
    val textOptionsOpen: Boolean = false,
    /** Web page load progress, 0..1. */
    val webProgress: Float = 0f,
    /** The web page failed to load (offline, or the https page does not answer) and there is no saved copy to show. */
    val webFailed: Boolean = false,
    /** The web page failed and its saved copy is being read: neither the failed page nor the offline message shows. */
    val findingSavedCopy: Boolean = false,
    /**
     * Where a page that is created now opens, 0..1 of its length: where the article was left, in either mode. A page that
     * already shows does not follow it.
     */
    val startAt: Float = 0f,
    val toast: ReaderToast? = null,
    /** The article is read aloud; null when it is not. */
    val listening: Listening? = null,
) {
    /** "Mark unread" only makes sense for an item that is read (also when archived). */
    val canMarkUnread: Boolean get() = item?.readAt != null

    /** The "Text options" sheet is up. It goes with reader mode, which ends by itself when the page has no article. */
    val showTextOptions: Boolean get() = textOptionsOpen && readerMode == true && !missing

    /** Load progress for the brass bar, 0..1: the web page's, or the article's in reader mode. */
    val loadProgress: Float
        get() = when {
            readerMode == true -> if (article == ArticleState.Loading || article == ArticleState.Idle) 0f else 1f
            webFailed -> 1f
            else -> webProgress
        }
}
