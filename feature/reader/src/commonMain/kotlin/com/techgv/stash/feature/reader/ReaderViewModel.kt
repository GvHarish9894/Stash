package com.techgv.stash.feature.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.techgv.stash.core.designsystem.theme.READER_TEXT_STEPS
import com.techgv.stash.core.domain.Command
import com.techgv.stash.core.domain.CommandBus
import com.techgv.stash.core.domain.DispatchResult
import com.techgv.stash.core.domain.ItemRepository
import com.techgv.stash.core.domain.ReadProgress
import com.techgv.stash.core.domain.ReaderRepository
import com.techgv.stash.core.domain.ReaderResult
import com.techgv.stash.core.domain.SettingsRepository
import com.techgv.stash.core.domain.SpokenParagraph
import com.techgv.stash.core.domain.SpokenText
import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.ItemLifecycle
import com.techgv.stash.core.model.SpeechResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The reader for item [id]. The opener has already dispatched `OpenItem`; [markedRead] says whether that open marked
 * the item read (`DispatchResult.Done.affected == 1`), which shows "Marked as read" once. [readerMode] is the mode to
 * start in when the item moves to another reader (a resize), null for the setting's default. [speak] is `Speaker.speak`.
 */
@OptIn(FlowPreview::class)
class ReaderViewModel(
    private val id: ItemId,
    markedRead: Boolean,
    readerMode: Boolean?,
    items: ItemRepository,
    private val reader: ReaderRepository,
    private val bus: CommandBus,
    private val settings: SettingsRepository,
    private val speak: suspend (text: String, languageOf: String) -> SpeechResult,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = mutableState.asStateFlow()

    private val effectChannel = Channel<ReaderEffect>(Channel.BUFFERED)
    val effects: Flow<ReaderEffect> = effectChannel.receiveAsFlow()

    private var toastJob: Job? = null

    /** How far the article is scrolled, 0..1, whichever mode shows it. */
    private var place = 0f

    /** Whether [place] has moved since it was last written. */
    private var unsaved = false
    private val scrolls = Channel<Unit>(Channel.CONFLATED)

    /** What is read aloud of the article. */
    private var spoken = emptyList<SpokenParagraph>()
    private var listenJob: Job? = null
    private var hiddenJob: Job? = null

    init {
        viewModelScope.launch {
            items.observe(id).collect { item ->
                val gone = item == null || item.lifecycle == ItemLifecycle.Deleted
                // Only the first time: from then on the reader knows the place better than the database.
                if (!gone && state.value.item == null) place = item.readProgress ?: 0f
                mutableState.update { it.copy(item = item.takeUnless { gone }, missing = gone, startAt = place) }
                if (gone) stopListening()
            }
        }
        viewModelScope.launch {
            // Once the scrolling has stopped, then not for a while: each write reloads the shelf underneath.
            scrolls.receiveAsFlow().debounce(SCROLLING_STOPPED_MILLIS).collect {
                keepPlace()
                delay(BETWEEN_WRITES_MILLIS)
            }
        }
        viewModelScope.launch {
            settings.preferences.collect { prefs ->
                mutableState.update {
                    it.copy(
                        textStep = prefs.readerTextStep, font = prefs.readerFont, lineSpacing = prefs.readerLineSpacing,
                        background = prefs.readerBackground,
                    )
                }
                // Only the initial mode follows the setting; the Aa toggle then belongs to this screen. Set after the text
                // options, so reader mode never shows a first frame in another font or page colour.
                if (state.value.readerMode == null) {
                    if (readerMode ?: prefs.readerModeDefault) enterReaderMode() else mutableState.update { it.copy(readerMode = false) }
                }
            }
        }
        if (markedRead) showToast(ReaderToast.MarkedRead)
    }

    fun onIntent(intent: ReaderIntent) {
        when (intent) {
            ReaderIntent.Close -> send(ReaderEffect.Close)
            ReaderIntent.ToggleReaderMode -> {
                keepPlace()
                if (state.value.readerMode == true) {
                    stopListening()
                    mutableState.update { it.copy(readerMode = false, webProgress = 0f, webFailed = false) }
                } else {
                    enterReaderMode()
                }
            }
            ReaderIntent.MarkUnread -> dispatch(Command.MarkUnread(id), ReaderToast.BackOnUnread)
            is ReaderIntent.ChangeTextStep -> {
                val step = intent.step.coerceIn(0, READER_TEXT_STEPS - 1)
                if (step != state.value.textStep) dispatch(Command.ChangeSetting { it.copy(readerTextStep = step) }, null)
            }
            ReaderIntent.OpenTextOptions -> mutableState.update { it.copy(textOptionsOpen = true) }
            ReaderIntent.CloseTextOptions -> mutableState.update { it.copy(textOptionsOpen = false) }
            // Always sent, even when the state shows the same choice: it lags behind a choice that is still being saved.
            is ReaderIntent.ChooseFont -> dispatch(Command.ChangeSetting { it.copy(readerFont = intent.font) }, null)
            is ReaderIntent.ChooseLineSpacing -> dispatch(Command.ChangeSetting { it.copy(readerLineSpacing = intent.lineSpacing) }, null)
            is ReaderIntent.ChooseBackground -> dispatch(Command.ChangeSetting { it.copy(readerBackground = intent.background) }, null)
            ReaderIntent.RetryArticle -> if (state.value.article == ArticleState.Offline) loadArticle()
            ReaderIntent.RetryWeb -> mutableState.update { it.copy(webFailed = false, webProgress = 0f) }
            ReaderIntent.OpenInBrowser -> state.value.item?.let { send(ReaderEffect.OpenInBrowser(it.url)) }
            is ReaderIntent.OpenLink -> browserLink(intent.url)?.let {
                pauseListening() // on iOS the page opens inside the app, which does not leave the screen
                send(ReaderEffect.OpenInBrowser(it))
            }
            is ReaderIntent.Scrolled -> if (state.value.readerMode == true) onScrolled(intent.share)
            ReaderIntent.Pause -> keepPlace()
            is ReaderIntent.Listen -> (state.value.article as? ArticleState.Ready)?.let { ready ->
                spoken = SpokenText.paragraphs(ready.article)
                // Below the last paragraph there are only pictures or code: that paragraph.
                val index = spoken.indexOfFirst { it.part >= intent.part }.takeIf { it >= 0 } ?: spoken.lastIndex
                if (index >= 0) listen(index)
            }
            ReaderIntent.PauseOrPlay -> if (state.value.listening?.paused == true) listen(reading) else pauseListening()
            ReaderIntent.PreviousParagraph -> goTo((reading - 1).coerceAtLeast(0))
            ReaderIntent.NextParagraph -> goTo(reading + 1)
            ReaderIntent.StopListening -> stopListening()
            ReaderIntent.Covered -> pauseListening()
            ReaderIntent.Shown -> hiddenJob?.cancel()
            ReaderIntent.Hidden -> hiddenJob = viewModelScope.launch {
                delay(TURNED_WITHIN_MILLIS)
                pauseListening()
            }
            is ReaderIntent.Web -> when (val event = intent.event) {
                is WebEvent.Progress -> mutableState.update { if (it.webFailed) it else it.copy(webProgress = event.fraction) }
                WebEvent.Failed -> onWebFailed()
                is WebEvent.Scrolled -> onWebScrolled(event.share)
            }
        }
    }

    private fun onWebScrolled(share: Float) {
        val now = state.value
        if (now.readerMode != false || now.webFailed || now.findingSavedCopy) return
        // A page that still loads is short: its top and its end say nothing about the article.
        if (now.webProgress < 1f && ReadProgress.kept(share) == null) return
        onScrolled(share)
    }

    private fun onScrolled(share: Float) {
        place = share
        unsaved = true
        scrolls.trySend(Unit)
    }

    /** Keeps the place for a page that is created anew (the other mode, a rotation) and writes it if it has moved. */
    private fun keepPlace() {
        mutableState.update { it.copy(startAt = place) }
        if (!unsaved) return
        unsaved = false
        viewModelScope.launch {
            // Not stored: the next write or closing the reader tries again.
            if (bus.dispatch(Command.SaveReadProgress(id, place)) is DispatchResult.Rejected) unsaved = true
        }
    }

    /** The reader closed, or the tablet's pane shows another item. */
    override fun onCleared() {
        // viewModelScope is cancelled by now, and the last position must still be written.
        if (unsaved) CoroutineScope(Dispatchers.Main.immediate).launch { bus.dispatch(Command.SaveReadProgress(id, place)) }
    }

    /** The saved copy in reader mode when there is one, otherwise the offline message. */
    private fun onWebFailed() {
        keepPlace()
        mutableState.update { it.copy(findingSavedCopy = true) }
        viewModelScope.launch {
            val saved = reader.savedArticle(id)
            val show = saved != null && state.value.readerMode == false
            mutableState.update {
                it.copy(
                    findingSavedCopy = false,
                    webFailed = saved == null,
                    readerMode = if (show) true else it.readerMode,
                    article = if (show) ArticleState.Ready(saved) else it.article,
                )
            }
            if (show) showToast(ReaderToast.SavedCopy)
        }
    }

    private fun enterReaderMode() {
        when (state.value.article) {
            ArticleState.Unavailable -> {
                mutableState.update { it.copy(readerMode = false) }
                showToast(ReaderToast.ReaderUnavailable)
            }
            ArticleState.Idle, ArticleState.Offline -> {
                mutableState.update { it.copy(readerMode = true) }
                loadArticle()
            }
            ArticleState.Loading, is ArticleState.Ready -> mutableState.update { it.copy(readerMode = true) }
        }
    }

    private fun loadArticle() {
        mutableState.update { it.copy(article = ArticleState.Loading) }
        viewModelScope.launch {
            val article = when (val result = reader.article(id)) {
                is ReaderResult.Ready -> ArticleState.Ready(result.article)
                ReaderResult.Unavailable -> ArticleState.Unavailable
                ReaderResult.Offline -> ArticleState.Offline
            }
            val fallBack = article == ArticleState.Unavailable && state.value.readerMode == true
            mutableState.update { it.copy(article = article, readerMode = if (fallBack) false else it.readerMode) }
            if (fallBack) showToast(ReaderToast.ReaderUnavailable)
        }
    }

    /** Index in [spoken] of the paragraph that is read or paused. */
    private val reading get() = spoken.indexOfFirst { it.part == state.value.listening?.part }

    /** Reads aloud from [spoken]'s paragraph [index] to the end. The state follows at once, so quick taps on "next" all count. */
    private fun listen(index: Int) {
        listenJob?.cancel()
        listenJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val article = spoken.joinToString("\n") { it.text }.take(SpokenText.LONGEST_PIECE)
            for (paragraph in spoken.drop(index)) {
                mutableState.update { it.copy(listening = Listening(paragraph.part)) }
                for (piece in SpokenText.pieces(paragraph.text)) {
                    when (speak(piece, article)) {
                        SpeechResult.Spoken -> Unit
                        SpeechResult.Interrupted -> return@launch pauseListening()
                        SpeechResult.NoVoice -> return@launch stopListening(ReaderToast.NoVoice)
                        SpeechResult.Failed -> return@launch stopListening(ReaderToast.ListenFailed)
                    }
                }
            }
            stopListening()
        }
    }

    /** Previous and next. A paused reading stays paused; after the last paragraph it is over. */
    private fun goTo(index: Int) {
        val now = state.value.listening ?: return
        val paragraph = spoken.getOrNull(index)
        when {
            paragraph == null -> stopListening()
            now.paused -> mutableState.update { it.copy(listening = now.copy(part = paragraph.part)) }
            else -> listen(index)
        }
    }

    private fun pauseListening() {
        listenJob?.cancel()
        mutableState.update { it.copy(listening = it.listening?.copy(paused = true)) }
    }

    private fun stopListening(because: ReaderToast? = null) {
        listenJob?.cancel()
        mutableState.update { it.copy(listening = null) }
        because?.let(::showToast)
    }

    /** Dispatches [command]; shows [done] when it applied and the failure toast when it was rejected. */
    private fun dispatch(command: Command, done: ReaderToast?) {
        viewModelScope.launch {
            when (bus.dispatch(command)) {
                is DispatchResult.Done -> done?.let(::showToast)
                is DispatchResult.Rejected -> showToast(ReaderToast.ActionFailed)
            }
        }
    }

    private fun showToast(toast: ReaderToast) {
        toastJob?.cancel()
        mutableState.update { it.copy(toast = toast) }
        toastJob = viewModelScope.launch {
            delay(toast.millis)
            mutableState.update { it.copy(toast = null) }
        }
    }

    private fun send(effect: ReaderEffect) {
        viewModelScope.launch { effectChannel.send(effect) }
    }

    internal companion object {
        const val SCROLLING_STOPPED_MILLIS = 500L
        const val BETWEEN_WRITES_MILLIS = 3_000L

        /** Turning the screen takes the reader down and up again, sooner than this (`ProcessLifecycleOwner` waits as long). */
        const val TURNED_WITHIN_MILLIS = 700L
    }
}

/** How long each toast stays (prototype: 2.2 s after opening, 1.8 s after Mark unread). */
internal val ReaderToast.millis: Long
    get() = when (this) {
        ReaderToast.MarkedRead -> 2_200L
        ReaderToast.BackOnUnread -> 1_800L
        ReaderToast.ReaderUnavailable, ReaderToast.SavedCopy, ReaderToast.NoVoice, ReaderToast.ListenFailed -> 3_000L
        ReaderToast.ActionFailed -> 2_200L
    }
