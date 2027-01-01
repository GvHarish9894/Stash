package com.techgv.stash.core.testing

import com.techgv.stash.core.model.AppIcon
import com.techgv.stash.core.platform.A11yPrefs
import com.techgv.stash.core.platform.AppIconSwitcher
import com.techgv.stash.core.platform.AppLocale
import com.techgv.stash.core.platform.BrowserLauncher
import com.techgv.stash.core.platform.Clipboard
import com.techgv.stash.core.platform.ClipboardLink
import com.techgv.stash.core.platform.FilePicker
import com.techgv.stash.core.platform.LanguageSwitching
import com.techgv.stash.core.platform.ShareSheet
import com.techgv.stash.core.platform.Speaker
import com.techgv.stash.core.platform.WidgetPinner
import com.techgv.stash.core.model.PickedFile
import com.techgv.stash.core.model.SpeechResult
import com.techgv.stash.core.model.WidgetSize
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration

/** Records every [open]; [opens] scripts whether a browser could show the page. */
class FakeBrowserLauncher(var opens: Boolean = true) : BrowserLauncher {
    data class Opened(val url: String, val toolbarColorArgb: Int, val darkTheme: Boolean)

    val opened = mutableListOf<Opened>()

    override fun open(url: String, toolbarColorArgb: Int, darkTheme: Boolean): Boolean {
        opened += Opened(url, toolbarColorArgb, darkTheme)
        return opens
    }
}

class FakeShareSheet : ShareSheet {
    /** Every share as url to title. */
    val shared = mutableListOf<Pair<String, String>>()

    override fun share(url: String, title: String) {
        shared += url to title
    }
}

/** [url] is what [readUrl] returns; [copied] records [copy]. */
class FakeClipboard(var url: String? = null) : Clipboard {
    var readCount = 0
        private set
    val copied = mutableListOf<String>()

    /** Set false to model iOS, where peeking only reveals that a link is there. */
    var peekShowsUrl = true

    override suspend fun peekLink(): ClipboardLink? =
        url?.let { if (peekShowsUrl) ClipboardLink.Url(it) else ClipboardLink.Hidden }

    override suspend fun readUrl(): String? {
        readCount++
        return url
    }

    override fun copy(text: String) {
        copied += text
    }
}

/** [succeeds] scripts the result of [set]; [current] is the icon last set successfully. */
class FakeAppIconSwitcher(
    override val isSupported: Boolean = true,
    var succeeds: Boolean = true,
) : AppIconSwitcher {
    var current: AppIcon = AppIcon.Leather
        private set
    val requested = mutableListOf<AppIcon>()

    override suspend fun set(icon: AppIcon): Boolean {
        requested += icon
        val applied = isSupported && succeeds
        if (applied) current = icon
        return applied
    }
}

class FakeAppLocale(
    override val switching: LanguageSwitching = LanguageSwitching.InApp,
    override var current: String? = null,
) : AppLocale {
    /** Every [set] call, including null for the phone's language. */
    val requested = mutableListOf<String?>()

    override fun set(languageTag: String?) {
        requested += languageTag
        if (switching == LanguageSwitching.InApp) current = languageTag
    }
}

/** [canPin] models launcher support; [pinned] records each request. */
class FakeWidgetPinner(override var canPin: Boolean = true) : WidgetPinner {
    val pinned = mutableListOf<WidgetSize>()

    override fun requestPin(size: WidgetSize): Boolean {
        if (canPin) pinned += size
        return canPin
    }
}

/** Set [reduceMotion]'s value to flip the OS setting; [recommended] maps the default timeout (identity by default). */
class FakeA11yPrefs(
    reduceMotion: Boolean = false,
    var recommended: (Duration) -> Duration = { it },
) : A11yPrefs {
    override val reduceMotion = MutableStateFlow(reduceMotion)

    override fun recommendedTimeout(default: Duration): Duration = recommended(default)
}

/** [granted] is the current state; [grantsOnRequest] scripts the user's answer to the prompt. */
class FakeNotificationPermission(var granted: Boolean = false, var grantsOnRequest: Boolean = true) :
    com.techgv.stash.core.platform.NotificationPermission {
    var requestCount = 0
        private set

    override suspend fun isGranted() = granted

    override suspend fun request(): Boolean {
        requestCount++
        granted = grantsOnRequest
        return granted
    }

    var settingsOpened = 0
        private set

    override fun openSettings() {
        settingsOpened++
    }
}

/** A picked file with this [content], handed over in small pieces so readers meet values split between two. */
class FakePickedFile(private val content: ByteArray, override val name: String? = "stash-2026-11-12.json") : PickedFile {
    override suspend fun read(onBytes: suspend (ByteArray) -> Unit) {
        for (start in content.indices step PIECE) onBytes(content.copyOfRange(start, minOf(start + PIECE, content.size)))
    }

    private companion object {
        const val PIECE = 1_000
    }
}

/** [save] keeps the bytes in [saved] under the suggested name; [open] returns [picked], by default the last saved file. */
class FakeFilePicker : FilePicker {
    val saved = LinkedHashMap<String, ByteArray>()
    var picked: () -> PickedFile? = { saved.entries.lastOrNull()?.let { (name, bytes) -> FakePickedFile(bytes, name) } }

    /** The user closes the save dialog. */
    var cancelsSave = false
    val requestedTypes = mutableListOf<List<String>>()

    override suspend fun open(mimeTypes: List<String>): PickedFile? {
        requestedTypes += mimeTypes
        return picked()
    }

    override suspend fun save(name: String, mimeType: String, write: suspend (sink: suspend (ByteArray) -> Unit) -> Unit): Boolean {
        if (cancelsSave) return false
        val pieces = mutableListOf<ByteArray>()
        write { pieces += it }
        saved[name] = pieces.fold(ByteArray(0), ByteArray::plus)
        return true
    }
}

/**
 * Speaks each text until the test calls [finish] or another one comes: [speaking] is that text, null in silence. [spoken]
 * keeps them all.
 */
class FakeSpeaker : Speaker {
    val spoken = mutableListOf<String>()

    /** What the last text's language was to be told from. */
    var languageOf: String? = null
        private set
    var speaking: String? = null
        private set
    private var end = CompletableDeferred<SpeechResult>()

    override suspend fun speak(text: String, languageOf: String): SpeechResult {
        end.complete(SpeechResult.Interrupted)
        val mine = CompletableDeferred<SpeechResult>().also { end = it }
        spoken += text
        speaking = text
        this.languageOf = languageOf
        try {
            return mine.await()
        } finally {
            if (end === mine) speaking = null
        }
    }

    fun finish(result: SpeechResult = SpeechResult.Spoken) {
        end.complete(result)
    }
}
