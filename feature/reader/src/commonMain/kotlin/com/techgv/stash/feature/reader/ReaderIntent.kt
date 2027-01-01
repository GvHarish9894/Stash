package com.techgv.stash.feature.reader

import com.techgv.stash.core.model.ReaderBackground
import com.techgv.stash.core.model.ReaderFont
import com.techgv.stash.core.model.ReaderLineSpacing

sealed interface ReaderIntent {
    data object Close : ReaderIntent
    data object ToggleReaderMode : ReaderIntent
    data object MarkUnread : ReaderIntent

    /** A− / A+: the new step; out-of-range values are clamped to 0..3. */
    data class ChangeTextStep(val step: Int) : ReaderIntent

    /** The "Text options" sheet: its button, its ways to close, and its three choices. */
    data object OpenTextOptions : ReaderIntent
    data object CloseTextOptions : ReaderIntent
    data class ChooseFont(val font: ReaderFont) : ReaderIntent
    data class ChooseLineSpacing(val lineSpacing: ReaderLineSpacing) : ReaderIntent
    data class ChooseBackground(val background: ReaderBackground) : ReaderIntent

    /** Retry after reader mode was offline. */
    data object RetryArticle : ReaderIntent

    /** Retry after the web page failed to load. */
    data object RetryWeb : ReaderIntent

    /** "Open in browser" under the web page's offline message. */
    data object OpenInBrowser : ReaderIntent

    /** A link tapped in the reader-mode text. */
    data class OpenLink(val url: String) : ReaderIntent

    /** The user scrolled the reader-mode text to [share] of its length, 0..1. */
    data class Scrolled(val share: Float) : ReaderIntent

    /** The app goes to the background, or the screen is taken down (closed, rotated): what is not written yet must be now. */
    data object Pause : ReaderIntent

    /** "Listen": reads the article aloud from its [part] on, the first one on the screen (see `SpokenParagraph`). */
    data class Listen(val part: Int) : ReaderIntent

    /** The listening bar. Play starts the paused paragraph again. */
    data object PauseOrPlay : ReaderIntent
    data object PreviousParagraph : ReaderIntent
    data object NextParagraph : ReaderIntent
    data object StopListening : ReaderIntent

    /** Another reader opened over this one. */
    data object Covered : ReaderIntent

    /** The reader is on the screen; or it is not, because the app went to the background or the screen is turned. */
    data object Shown : ReaderIntent
    data object Hidden : ReaderIntent

    data class Web(val event: WebEvent) : ReaderIntent
}

/** What the platform web view reports. */
sealed interface WebEvent {
    /** Main page load progress, 0..1. */
    data class Progress(val fraction: Float) : WebEvent

    /** The main page failed to load; cancelled navigations are not reported. */
    data object Failed : WebEvent

    /** The user scrolled the article's page to [share] of its length, 0..1; see [WebPlace] for what counts. */
    data class Scrolled(val share: Float) : WebEvent
}
