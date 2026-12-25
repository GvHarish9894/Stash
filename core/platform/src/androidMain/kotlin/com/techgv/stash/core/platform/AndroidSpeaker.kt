package com.techgv.stash.core.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.techgv.stash.core.model.SpeechResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.MissingResourceException
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * `TextToSpeech` with the engine chosen in the system settings. The engine is another app (the manifest's `queries` make
 * it visible): it starts with the first text, which takes a moment, and is let go once nothing was read for a while.
 */
class AndroidSpeaker(
    private val context: Context,
    private val createEngine: (Context, TextToSpeech.OnInitListener) -> TextToSpeech = ::TextToSpeech,
) : Speaker {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val turn = Mutex()

    // Main thread only, from here to `current`.
    private var engine: TextToSpeech? = null

    /** The text the engine's voice was chosen for. */
    private var voiceFor: String? = null
    private var hasSound = false
    private var silence: Job? = null

    /** What is being spoken; the engine reports on threads of its own. */
    @Volatile
    private var current: Utterance? = null

    private class Utterance(private val tts: TextToSpeech, private val text: String) {
        val id = UUID.randomUUID().toString()
        val end = CompletableDeferred<SpeechResult>()

        /** Behind what the engine is saying for another app. */
        fun enqueue() = tts.speak(text, TextToSpeech.QUEUE_ADD, null, id) == TextToSpeech.SUCCESS
    }

    override suspend fun speak(text: String, languageOf: String): SpeechResult = withContext(Dispatchers.Main) {
        // Another article can still be read, in a reader behind this one.
        current?.end?.complete(SpeechResult.Interrupted)
        turn.withLock {
            silence?.cancel()
            try {
                val tts = engine ?: startEngine()
                when {
                    tts == null -> SpeechResult.Failed
                    !hasVoice(tts, languageOf) -> SpeechResult.NoVoice
                    !takeSound() -> SpeechResult.Interrupted
                    else -> say(tts, text)
                }
            } finally {
                silence = scope.launch {
                    delay(BETWEEN_TEXTS)
                    giveSoundBack()
                    delay(ENGINE_KEPT)
                    stopEngine()
                }
            }
        }
    }

    private suspend fun say(tts: TextToSpeech, text: String): SpeechResult {
        val utterance = Utterance(tts, text).also { current = it }
        ContextCompat.registerReceiver(context, headphones, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        val result = try {
            // An engine that dies reports nothing more: given up like a dialog that is gone without an answer.
            if (utterance.enqueue()) utterance.end.awaitWhileShown { tts.isSpeaking } else null
        } finally {
            current = null
            tts.stop()
            context.unregisterReceiver(headphones)
        }
        // The next text gets a new engine.
        if (result == null || result == SpeechResult.Failed) stopEngine()
        return result ?: SpeechResult.Failed
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) = Unit
        override fun onDone(utteranceId: String) = ended(utteranceId, SpeechResult.Spoken)

        /**
         * Another app has cleared the engine, as TalkBack does for everything it says: the text is spoken again after that.
         * Were it interrupted, "Pause" would be "Play" by the time TalkBack has read out its name.
         */
        override fun onStop(utteranceId: String, interrupted: Boolean) {
            scope.launch { current?.takeIf { it.id == utteranceId && it.end.isActive }?.enqueue() }
        }

        override fun onError(utteranceId: String, errorCode: Int) =
            ended(utteranceId, if (errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET) SpeechResult.NoVoice else SpeechResult.Failed)

        @Deprecated("Abstract in the platform; the one with the error code is called.")
        override fun onError(utteranceId: String) = ended(utteranceId, SpeechResult.Failed)

        private fun ended(utteranceId: String, result: SpeechResult) {
            current?.takeIf { it.id == utteranceId }?.end?.complete(result)
        }
    }

    // ---- the engine and its voice ---------------------------------------------------------------------------------

    private suspend fun startEngine(): TextToSpeech? {
        val ready = CompletableDeferred<Boolean>()
        val tts = try {
            // On a device without an engine it answers before the constructor returns.
            createEngine(context) { ready.complete(it == TextToSpeech.SUCCESS) }
        } catch (e: RuntimeException) {
            // The engine's app does not let others use it.
            return null
        }
        try {
            if (withTimeoutOrNull(ENGINE_START) { ready.await() } == true) {
                tts.setAudioAttributes(attributes)
                tts.setOnUtteranceProgressListener(progress)
                voiceFor = null
                engine = tts
            }
        } finally {
            // Not before it has started: Android would only forget the request, and the connection would come up and stay.
            if (engine == null) scope.launch {
                ready.join()
                tts.shutdown()
            }
        }
        return engine
    }

    private fun stopEngine() {
        engine?.shutdown()
        engine = null
    }

    /** Gives [tts] a voice for the language of [sample]; false when this phone has none. */
    private suspend fun hasVoice(tts: TextToSpeech, sample: String): Boolean {
        if (voiceFor == sample) return true
        val found = withContext(Dispatchers.IO) {
            val own = tts.defaultVoice
            val language = languageOf(sample) ?: own?.locale ?: return@withContext false
            // Also makes the engine fetch a voice that this phone does not have yet.
            tts.setLanguage(language)
            val usual = tts.voice
            fun fits(voice: Voice) = voice.locale.code == language.code && voice.isOnThisPhone
            // The voice chosen in the system settings knows more than the language: the user's accent.
            val voice = listOfNotNull(own, usual).firstOrNull(::fits)
                ?: tts.voices.orEmpty().filter(::fits).minByOrNull { it.locale != usual?.locale }
            voice != null && tts.setVoice(voice) == TextToSpeech.SUCCESS
        }
        if (found) voiceFor = sample
        return found
    }

    /** With any other voice the engine may send the text to a server, and the app promises that everything stays on the device. */
    private val Voice.isOnThisPhone get() = !isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()

    /** Null when the device cannot tell: below Android 10, or without a text classifier. */
    private fun languageOf(text: String): Locale? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val found = context.getSystemService(TextClassificationManager::class.java).textClassifier
                .detectLanguage(TextLanguage.Request.Builder(text).build())
            if (found.localeHypothesisCount == 0) null else found.getLocale(0).toLocale().takeIf { it.language !in setOf("", "und") }
        } catch (e: RuntimeException) {
            null
        }
    }

    /** The language with three letters, as some engines write it. */
    private val Locale.code: String
        get() = try {
            isO3Language
        } catch (e: MissingResourceException) {
            language
        }

    // ---- the sound ------------------------------------------------------------------------------------------------

    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private val headphones = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            current?.end?.complete(SpeechResult.Interrupted)
        }
    }

    /** A notification or a route announcement over the voice (…_CAN_DUCK) does not stop it. */
    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            giveSoundBack()
            current?.end?.complete(SpeechResult.Interrupted)
        }
    }

    /** Android tells requests apart by their listener, so an equal one gives back what another has taken. */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun focusRequest() = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener(focus).build()

    @Suppress("DEPRECATION")
    private fun takeSound(): Boolean {
        if (!hasSound) {
            val answer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audio.requestAudioFocus(focusRequest())
            } else {
                audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
            hasSound = answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        return hasSound
    }

    @Suppress("DEPRECATION")
    private fun giveSoundBack() {
        if (!hasSound) return
        hasSound = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) audio.abandonAudioFocusRequest(focusRequest()) else audio.abandonAudioFocus(focus)
    }

    private companion object {
        /** Longer than the step from one text to the next, short enough for a pause to give the sound back at once. */
        val BETWEEN_TEXTS = 200.milliseconds
        val ENGINE_START = 10.seconds
        val ENGINE_KEPT = 1.minutes
    }
}
