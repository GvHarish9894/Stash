package com.techgv.stash.core.platform

import com.techgv.stash.core.model.SpeechResult
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionModeSpokenAudio
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechSynthesizerDelegateProtocol
import platform.AVFAudio.AVSpeechUtterance
import platform.AVFAudio.setActive
import platform.Foundation.NSNotificationCenter
import platform.NaturalLanguage.NLLanguageRecognizer
import platform.darwin.NSObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `AVSpeechSynthesizer`. The audio session's category is playback, so the voice is heard with the silent switch on and
 * other apps' sound stops for it; without a background mode it ends when the app leaves the screen. [activate] takes the
 * sound (false: another app keeps it) or gives it back.
 */
@OptIn(ExperimentalForeignApi::class)
class IosSpeaker(
    createSynthesizer: () -> AVSpeechSynthesizer = { AVSpeechSynthesizer() },
    private val activate: (Boolean) -> Boolean = ::activateAudioSession,
) : Speaker {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val turn = Mutex()

    // The synthesizer holds its delegate weakly.
    private val delegate = Delegate()
    private val synthesizer by lazy { createSynthesizer().also { it.delegate = delegate } }
    private var hasSound = false
    private var silence: Job? = null
    private var current: Utterance? = null

    /** The voice for the language of [voiceText]. */
    private var voice: AVSpeechSynthesisVoice? = null
    private var voiceText: String? = null

    private class Utterance(val spoken: AVSpeechUtterance) {
        val end = CompletableDeferred<SpeechResult>()

        /** The synthesizer is done with it, which can be later than [end]. */
        var isOver = false
    }

    override suspend fun speak(text: String, languageOf: String): SpeechResult = withContext(Dispatchers.Main) {
        // Another article can still be read, in a reader behind this one.
        current?.end?.complete(SpeechResult.Interrupted)
        turn.withLock {
            silence?.cancel()
            try {
                val voice = voiceFor(languageOf)
                when {
                    voice == null -> SpeechResult.NoVoice
                    !takeSound() -> SpeechResult.Interrupted
                    else -> say(text, voice)
                }
            } finally {
                silence = scope.launch {
                    delay(BETWEEN_TEXTS)
                    // The streak chime can follow when the reader closes. It would be cut off, so it ends first.
                    if (isChiming()) delay(CHIME)
                    giveSoundBack()
                }
            }
        }
    }

    private suspend fun say(text: String, voice: AVSpeechSynthesisVoice): SpeechResult {
        val utterance = Utterance(AVSpeechUtterance(string = text).also { it.voice = voice }).also { current = it }
        val interruption = observe(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeBegan)
        val headphones = observe(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonOldDeviceUnavailable)
        try {
            synthesizer.speakUtterance(utterance.spoken)
            // A synthesizer that got stuck reports nothing more: given up like a dialog that is gone without an answer.
            return utterance.end.awaitWhileShown { synthesizer.speaking } ?: SpeechResult.Failed
        } finally {
            NSNotificationCenter.defaultCenter.removeObserver(interruption)
            NSNotificationCenter.defaultCenter.removeObserver(headphones)
            // iOS ignores a stop until the voice has begun, and would then read a text that nobody waits for any more.
            withContext(NonCancellable) {
                withTimeoutOrNull(STOPPED_WITHIN) {
                    while (!utterance.isOver) {
                        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
                        delay(STOP_EVERY)
                    }
                }
            }
        }
    }

    /** Ends the current text when the audio session posts [notification] with this [reason] under [key]. */
    private fun observe(notification: String?, key: String?, reason: ULong) =
        NSNotificationCenter.defaultCenter.addObserverForName(notification, null, null) {
            // The number arrives in one of several Kotlin types.
            if (it?.userInfo?.get(key)?.toString() == reason.toString()) current?.end?.complete(SpeechResult.Interrupted)
        }

    private inner class Delegate : NSObject(), AVSpeechSynthesizerDelegateProtocol {
        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didFinishSpeechUtterance: AVSpeechUtterance) =
            ended(didFinishSpeechUtterance, SpeechResult.Spoken)

        @ObjCSignatureOverride
        override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didCancelSpeechUtterance: AVSpeechUtterance) =
            ended(didCancelSpeechUtterance, SpeechResult.Interrupted)

        private fun ended(spoken: AVSpeechUtterance, result: SpeechResult) {
            val utterance = current?.takeIf { it.spoken == spoken } ?: return
            utterance.isOver = true
            utterance.end.complete(result)
        }
    }

    /** The device's own accent of the language that [text] is written in; null without a voice for it. */
    private fun voiceFor(text: String): AVSpeechSynthesisVoice? {
        if (voice == null || voiceText != text) {
            val language = NLLanguageRecognizer.dominantLanguageForString(text) ?: AVSpeechSynthesisVoice.currentLanguageCode()
            voice = AVSpeechSynthesisVoice.voiceWithLanguage(language)
            voiceText = text
        }
        return voice
    }

    private fun takeSound(): Boolean {
        if (!hasSound || isChiming()) hasSound = activate(true)
        return hasSound
    }

    private fun giveSoundBack() {
        if (hasSound) activate(false)
        hasSound = false
    }

    /** The chime plays in a category of its own (`rememberSoundPlayer`), which then stays until the next voice. */
    private fun isChiming() = AVAudioSession.sharedInstance().category == AVAudioSessionCategoryAmbient

    private companion object {
        /** Longer than the step from one text to the next, short enough for a pause to give the sound back at once. */
        val BETWEEN_TEXTS = 200.milliseconds

        /** It is 1.6 s long. */
        val CHIME = 2.seconds
        val STOP_EVERY = 10.milliseconds
        val STOPPED_WITHIN = 1.seconds
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun activateAudioSession(active: Boolean): Boolean {
    val session = AVAudioSession.sharedInstance()
    if (!active) return session.setActive(false, withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, error = null)
    return session.setCategory(AVAudioSessionCategoryPlayback, mode = AVAudioSessionModeSpokenAudio, options = 0u, error = null) &&
        session.setActive(true, error = null)
}
