package com.techgv.stash.feature.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.size.Precision
import com.techgv.stash.core.designsystem.WidthClass
import com.techgv.stash.core.designsystem.component.EmptyIllustration
import com.techgv.stash.core.designsystem.component.EmptyState
import com.techgv.stash.core.designsystem.component.ListeningBar
import com.techgv.stash.core.designsystem.component.ListeningBarHeight
import com.techgv.stash.core.designsystem.component.OutlineButton
import com.techgv.stash.core.designsystem.component.PrimaryButton
import com.techgv.stash.core.designsystem.component.ProvideReaderColors
import com.techgv.stash.core.designsystem.component.ReaderModeView
import com.techgv.stash.core.designsystem.component.ReaderTopBar
import com.techgv.stash.core.designsystem.component.StashIcons
import com.techgv.stash.core.designsystem.component.TextOptionsSheet
import com.techgv.stash.core.designsystem.component.Toast
import com.techgv.stash.core.designsystem.component.Txt
import com.techgv.stash.core.designsystem.component.WindowSheet
import com.techgv.stash.core.designsystem.component.coveredByModal
import com.techgv.stash.core.designsystem.component.enter
import com.techgv.stash.core.designsystem.component.exit
import com.techgv.stash.core.designsystem.component.navBarsPad
import com.techgv.stash.core.designsystem.component.rememberLast
import com.techgv.stash.core.designsystem.component.statusBarsPad
import com.techgv.stash.core.designsystem.theme.Stash
import com.techgv.stash.core.designsystem.theme.StashMotion
import com.techgv.stash.core.designsystem.theme.motionSpec
import com.techgv.stash.core.domain.ReadProgress
import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.SavedItem
import com.techgv.stash.core.resources.Res
import com.techgv.stash.core.resources.common_close
import com.techgv.stash.core.resources.common_retry
import com.techgv.stash.core.resources.reader_action_failed
import com.techgv.stash.core.resources.reader_empty_body
import com.techgv.stash.core.resources.reader_empty_title
import com.techgv.stash.core.resources.reader_listen_failed
import com.techgv.stash.core.resources.reader_listen_no_voice
import com.techgv.stash.core.resources.reader_missing_body
import com.techgv.stash.core.resources.reader_missing_title
import com.techgv.stash.core.resources.reader_offline_body
import com.techgv.stash.core.resources.reader_offline_title
import com.techgv.stash.core.resources.reader_open_in_browser
import com.techgv.stash.core.resources.reader_saved_copy
import com.techgv.stash.core.resources.reader_unavailable
import com.techgv.stash.core.resources.toast_back_on_unread
import com.techgv.stash.core.resources.toast_marked_read
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** Draws the web view; the UI tests pass a stand-in. */
typealias WebViewSlot = @Composable (url: String, startAt: Float, onEvent: (WebEvent) -> Unit, modifier: Modifier) -> Unit

/**
 * The reader: [ReaderTopBar], then the web page or reader mode with its text options, the offline and missing-item states
 * and the toasts. Fills the space it is given, so it works as a full screen or as the detail pane; its sheet covers the
 * window either way.
 */
@Composable
fun ReaderScreen(
    state: ReaderState,
    widthClass: WidthClass,
    onIntent: (ReaderIntent) -> Unit,
    modifier: Modifier = Modifier,
    webView: WebViewSlot = { url, startAt, onEvent, m -> PlatformWebView(url, startAt, onEvent, m) },
) {
    val c = Stash.colors
    Box(modifier.fillMaxSize().background(c.bg)) {
        if (state.missing) {
            MissingItem(onClose = { onIntent(ReaderIntent.Close) })
        } else {
            // Under the text options: out of the accessibility tree and keyboard focus; focus returns to their button.
            Column(Modifier.fillMaxSize().coveredByModal(state.showTextOptions)) {
                // Opening the reader moves focus to Close (handoff focus order 2).
                val closeFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { closeFocus.requestFocus() }
                val bar by animateFloatAsState(
                    loadBarFraction(state.loadProgress),
                    motionSpec(tween(StashMotion.READER_LOAD, easing = StashMotion.LoadBar)),
                )
                ReaderTopBar(
                    title = state.item?.title.orEmpty(),
                    site = state.item?.siteName.orEmpty(),
                    readerMode = state.readerMode == true,
                    loadProgress = { bar },
                    onClose = { onIntent(ReaderIntent.Close) },
                    onToggleReaderMode = { onIntent(ReaderIntent.ToggleReaderMode) },
                    onMarkUnread = { onIntent(ReaderIntent.MarkUnread) },
                    showMarkUnread = state.canMarkUnread,
                    closeFocusRequester = closeFocus,
                )
                // Clipped: a platform web view must never paint over the top bar.
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                    val item = state.item
                    when {
                        state.readerMode == null -> Unit
                        // Still being read: in reader mode already the page's own colour, or a sepia page would start dark.
                        item == null -> if (state.readerMode) ProvideReaderColors(state.background) { Box(Modifier.fillMaxSize().background(Stash.colors.bg)) }
                        state.readerMode -> ReaderModeContent(item, state, onIntent)
                        else -> {
                            val url = httpsUrl(item.url)
                            if (state.webFailed || url == null) {
                                OfflineMessage({ onIntent(ReaderIntent.RetryWeb) }, { onIntent(ReaderIntent.OpenInBrowser) })
                            } else if (!state.findingSavedCopy) {
                                // Created after the reader's first frame, so starting the web engine (on Android it
                                // blocks the main thread the first time) never holds back the top bar and load bar.
                                var started by remember { mutableStateOf(false) }
                                LaunchedEffect(Unit) {
                                    withFrameNanos {}
                                    started = true
                                }
                                if (started) webView(url, state.startAt, { onIntent(ReaderIntent.Web(it)) }, Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
        val focus = LocalFocusManager.current
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(state.showTextOptions) {
            // By touch nothing in the sheet takes focus: selected text would keep it, and its handles would lie over the sheet.
            if (state.showTextOptions && inputMode.inputMode == InputMode.Touch) focus.clearFocus()
        }
        // Above the sheet while it is open, wherever that is drawn: a choice that did not save has to be seen and announced.
        if (!state.showTextOptions) ToastHost(state.toast, widthClass, above = if (state.listening != null) ListeningBarHeight else 0.dp)
        WindowSheet(state.showTextOptions) { open ->
            // Only while the sheet is open: otherwise system back is the web page's or the navigation host's.
            NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), isBackEnabled = open) {
                onIntent(ReaderIntent.CloseTextOptions)
            }
            TextOptionsSheet(
                open,
                state.font, { onIntent(ReaderIntent.ChooseFont(it)) },
                state.lineSpacing, { onIntent(ReaderIntent.ChooseLineSpacing(it)) },
                state.background, { onIntent(ReaderIntent.ChooseBackground(it)) },
                onDismiss = { onIntent(ReaderIntent.CloseTextOptions) },
            )
            if (open) Box(Modifier.fillMaxSize()) { ToastHost(state.toast, widthClass) }
        }
    }
}

@Composable
private fun ReaderModeContent(item: SavedItem, state: ReaderState, onIntent: (ReaderIntent) -> Unit) {
    val onTextStep = { step: Int -> onIntent(ReaderIntent.ChangeTextStep(step)) }
    val onTextOptions = { onIntent(ReaderIntent.OpenTextOptions) }
    when (val article = state.article) {
        is ArticleState.Ready -> ProvideReaderColors(state.background) {
            val lines = listOf(state.textStep, state.font, state.lineSpacing)
            val place = rememberTextPlace(state.startAt, lines) { onIntent(ReaderIntent.Scrolled(it)) }
            val listening = state.listening
            val speaking = listening?.paused == false
            val listenFocus = remember { FocusRequester() }
            var barHasFocus by remember { mutableStateOf(false) }
            // The bar goes, also by itself at the end of the article: keyboard focus that is in it returns to "Listen".
            if (listening == null && barHasFocus) SideEffect { listenFocus.requestFocus() }
            Column(if (speaking) Modifier.keepScreenOn() else Modifier) {
                // The bar under the text keeps clear of a navigation bar at the bottom for both.
                val text = if (listening != null) Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)) else Modifier
                ReaderModeView(
                    article.article, state.textStep, onTextStep, text.weight(1f).then(place.modifier), place.scroll,
                    onLinkClick = { onIntent(ReaderIntent.OpenLink(it)) },
                    image = { ArticleImage(it) },
                    font = state.font, lineSpacing = state.lineSpacing, onTextOptions = onTextOptions,
                    onListen = { onIntent(ReaderIntent.Listen(it)) }, spoken = listening?.part, speaking = speaking,
                    listenFocusRequester = listenFocus,
                )
                if (listening != null) {
                    ListeningBar(
                        listening.paused,
                        onPrevious = { onIntent(ReaderIntent.PreviousParagraph) }, onPauseOrPlay = { onIntent(ReaderIntent.PauseOrPlay) },
                        onNext = { onIntent(ReaderIntent.NextParagraph) }, onStop = { onIntent(ReaderIntent.StopListening) },
                        Modifier.onFocusChanged { barHasFocus = it.hasFocus },
                    )
                }
            }
        }
        ArticleState.Offline -> OfflineMessage({ onIntent(ReaderIntent.RetryArticle) }, onOpenInBrowser = null)
        // No blocks yet: ReaderModeView draws the reader skeleton under the item's own headline.
        else -> ProvideReaderColors(state.background) {
            ReaderModeView(
                ReaderArticle(item.title, item.siteName, item.description, item.readingMinutes, emptyList()), state.textStep, onTextStep,
                font = state.font, lineSpacing = state.lineSpacing, onTextOptions = onTextOptions,
            )
        }
    }
}

/**
 * Where the user is in the reader-mode text: [share], 0..1 of its length. The length changes under them, as pictures load
 * and lines break anew in another width or size, and then [put] brings the text back to the same share. Not after
 * pictures that load once the user has scrolled, though: that would move what they are reading.
 */
private class TextPlace(var share: Float) {
    val scroll = ScrollState(0)

    /** Where [put] left the text; anywhere else the user has scrolled it. Null: it has to be put, wherever it is now. */
    private var at: Int? = null
    private var width = 0

    /** For the text's own box: called while it is laid out, so the first frame already shows the right place. */
    val modifier = Modifier.onSizeChanged {
        if (it.width != width) linesBrokeAnew()
        width = it.width
        put()
    }

    fun linesBrokeAnew() {
        at = null
    }

    /** False when the user has scrolled the text, which then stays where it is. */
    fun put(): Boolean {
        val max = scroll.maxValue
        if (max == Int.MAX_VALUE) return true // no layout yet
        val last = at
        if (last != null && scroll.value != last.coerceAtMost(max)) {
            at = USER_SCROLLED
            return false
        }
        at = (share * max).roundToInt().also { scroll.dispatchRawDelta((it - scroll.value).toFloat()) }
        return true
    }

    private companion object {
        /** No offset a text can have. */
        const val USER_SCROLLED = -1
    }
}

/**
 * Opens the reader-mode text at [startAt] and reports to [onScrolled] where the user scrolls it. [lines] is everything
 * besides the width that decides how its lines break: when it changes, the text keeps its share.
 */
@Composable
private fun rememberTextPlace(startAt: Float, lines: Any, onScrolled: (Float) -> Unit): TextPlace {
    // Not saved with the screen: after a rotation the view model knows the place, and the old pixels would be wrong.
    val place = remember { TextPlace(startAt) }
    val report by rememberUpdatedState(onScrolled)
    LaunchedEffect(place, lines) {
        place.linesBrokeAnew()
        snapshotFlow { place.scroll.value to place.scroll.maxValue }.collect { (value, max) ->
            if (place.put()) return@collect
            place.share = ReadProgress.share(value.toFloat(), max.toFloat()) ?: return@collect
            report(place.share)
        }
    }
    return place
}

/**
 * Images no larger than this on both sides (CSS px) are icons and badges, such as Wikipedia's 19–20 px "good article"
 * star and padlock, not article images: reader mode leaves them out.
 */
internal const val SMALL_IMAGE_PX = 48

/**
 * A web image at most as wide as the column and never wider than its own size (its pixels taken as CSS px, as the
 * page shows it); icons and badges ([SMALL_IMAGE_PX]) are left out. It stays invisible until its size is known.
 */
@Composable
private fun ArticleImage(block: ReaderBlock.Image) {
    // Only web images: a file: or content: URL in a page must not read the device's files.
    val url = httpsUrl(block.url)
    if (url == null) {
        block.alt?.let { Txt(it, Stash.type.meta, Stash.colors.inkFaded) }
        return
    }
    var size by remember(url) { mutableStateOf<IntSize?>(null) }
    val known = size
    if (known != null && known.width <= SMALL_IMAGE_PX && known.height <= SMALL_IMAGE_PX) return
    val context = LocalPlatformContext.current
    // Inexact: the decoder never scales a small image up to the requested column width, so its size is its own.
    val request = remember(url, context) { ImageRequest.Builder(context).data(url).precision(Precision.INEXACT).build() }
    AsyncImage(
        request, block.alt,
        Modifier.then(if (known != null) Modifier.widthIn(max = known.width.dp) else Modifier)
            .fillMaxWidth()
            .alpha(if (known != null) 1f else 0f)
            .clip(RoundedCornerShape(Stash.radius.thumbnail)),
        contentScale = ContentScale.FillWidth,
        onSuccess = { size = IntSize(it.result.image.width, it.result.image.height) },
    )
}

/** Handoff offline copy with Retry; the web page also offers the browser, which can open what the in-app view cannot. */
@Composable
private fun OfflineMessage(onRetry: () -> Unit, onOpenInBrowser: (() -> Unit)?) {
    Column(
        Modifier.fillMaxSize().background(Stash.colors.bg).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyState(stringResource(Res.string.reader_offline_title), stringResource(Res.string.reader_offline_body), EmptyIllustration.None)
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(horizontal = Stash.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Stash.spacing.sm),
        ) {
            PrimaryButton(stringResource(Res.string.common_retry), onRetry, Modifier.fillMaxWidth())
            onOpenInBrowser?.let { OutlineButton(stringResource(Res.string.reader_open_in_browser), it, Modifier.fillMaxWidth()) }
        }
    }
}

/** The item no longer exists (a widget row or notification can outlive it): say so and offer Close. */
@Composable
private fun MissingItem(onClose: () -> Unit) {
    Column(
        Modifier.fillMaxSize().statusBarsPad().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyState(stringResource(Res.string.reader_missing_title), stringResource(Res.string.reader_missing_body), EmptyIllustration.None)
        PrimaryButton(
            stringResource(Res.string.common_close), onClose,
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(horizontal = Stash.spacing.xl),
        )
    }
}

/** The detail pane on expanded windows before an item is picked. */
@Composable
fun ReaderEmptyPane(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(Stash.colors.bg).verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        EmptyState(stringResource(Res.string.reader_empty_title), stringResource(Res.string.reader_empty_body), EmptyIllustration.Book)
    }
}

/**
 * Prototype toast: confirmations ("Marked as read", "Back on your unread list") are a green pill with a check;
 * other messages use the design system's toast. Full width on compact windows, 400 dp otherwise. [above]: the height of
 * the listening bar, which stays usable.
 */
@Composable
private fun BoxScope.ToastHost(toast: ReaderToast?, widthClass: WidthClass, above: Dp = 0.dp) {
    val shown = rememberLast(toast)
    val width = if (widthClass == WidthClass.Compact) Modifier.fillMaxWidth() else Modifier.width(400.dp)
    AnimatedVisibility(
        toast != null,
        Modifier.align(Alignment.BottomCenter).navBarsPad().padding(start = 16.dp, end = 16.dp, bottom = 28.dp + above),
        enter = enter(slideInVertically(StashMotion.enter(StashMotion.TOAST)) { it } + fadeIn(tween(StashMotion.TOAST))),
        exit = exit(fadeOut(StashMotion.exit(StashMotion.TOAST))),
    ) {
        when (shown) {
            ReaderToast.MarkedRead, ReaderToast.BackOnUnread -> ConfirmationToast(
                stringResource(if (shown == ReaderToast.MarkedRead) Res.string.toast_marked_read else Res.string.toast_back_on_unread),
                width,
            )
            ReaderToast.ReaderUnavailable -> Toast(stringResource(Res.string.reader_unavailable), width)
            ReaderToast.SavedCopy -> Toast(stringResource(Res.string.reader_saved_copy), width)
            ReaderToast.ActionFailed -> Toast(stringResource(Res.string.reader_action_failed), width)
            ReaderToast.NoVoice -> Toast(stringResource(Res.string.reader_listen_no_voice), width)
            ReaderToast.ListenFailed -> Toast(stringResource(Res.string.reader_listen_failed), width)
            null -> Unit
        }
    }
}

@Composable
private fun ConfirmationToast(text: String, modifier: Modifier) {
    val c = Stash.colors
    Row(
        modifier.heightIn(min = 48.dp).clip(CircleShape).background(c.good).padding(horizontal = Stash.spacing.md)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Stash.spacing.xs, Alignment.CenterHorizontally),
    ) {
        Icon(StashIcons.check(2.2f), null, Modifier.size(16.dp), tint = c.onPrimary)
        Txt(text, Stash.type.bodySmallStrong, c.onPrimary)
    }
}
