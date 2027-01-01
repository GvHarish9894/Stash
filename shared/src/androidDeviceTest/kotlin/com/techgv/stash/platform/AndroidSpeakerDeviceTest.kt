package com.techgv.stash.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.platform.app.InstrumentationRegistry
import com.techgv.stash.core.model.SpeechResult
import com.techgv.stash.core.platform.AndroidSpeaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Real time: the engine is another app. Nothing needs to be heard, so an emulator without sound will do.
class AndroidSpeakerDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val article = "Bookbinding is the process of building a book from an ordered stack of paper sheets. ".repeat(5)

    private val deviceHasEngine get() = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()

    private suspend fun waitUntil(timeout: Duration, condition: () -> Boolean) = withTimeout(timeout) { while (!condition()) delay(50) }

    @Test
    fun aDeviceWithoutASpeechEngineSaysSo() = runBlocking {
        // Android answers then before the constructor returns.
        val speaker = AndroidSpeaker(context) { c, listener -> TextToSpeech(c) {}.also { listener.onInit(TextToSpeech.ERROR) } }
        assertEquals(SpeechResult.Failed, withTimeout(5.seconds) { speaker.speak("One", article) })
    }

    @Test
    fun anEngineNobodyWaitsForAnyMoreIsShutDownOnceItHasStarted() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val starting = CompletableDeferred<TextToSpeech.OnInitListener>()
        val speaker = AndroidSpeaker(context) { c, listener ->
            starting.complete(listener)
            object : TextToSpeech(c, {}) {
                override fun shutdown() {
                    events += "shut down"
                    super.shutdown()
                }
            }
        }
        val reading = launch(Dispatchers.Default) { speaker.speak("One", article) }
        val listener = withTimeout(10.seconds) { starting.await() }
        reading.cancelAndJoin() // Stop, before the engine is there
        delay(500.milliseconds)
        events += "started"
        listener.onInit(TextToSpeech.SUCCESS)
        waitUntil(5.seconds) { events.size == 2 }
        assertEquals(listOf("started", "shut down"), events.toList())
    }

    @Test
    fun aTextIsSpokenToItsEndAndACancelledOneSilencesTheEngine() = runBlocking {
        assumeTrue("the device has a speech engine", deviceHasEngine)
        val speaker = AndroidSpeaker(context)
        withTimeout(30.seconds) { assertEquals(SpeechResult.Spoken, speaker.speak("One.", article)) }

        val engine = engine(context) // the same one, seen from another app's side
        try {
            val reading = launch(Dispatchers.Default) { speaker.speak(article, article) }
            waitUntil(30.seconds) { engine.isSpeaking }
            reading.cancelAndJoin()
            waitUntil(2.seconds) { !engine.isSpeaking }
            delay(1.seconds)
            assertFalse(engine.isSpeaking, "silent for good")
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun anotherReadersTextInterruptsTheOneThatIsStillRead() = runBlocking {
        assumeTrue("the device has a speech engine", deviceHasEngine)
        val speaker = AndroidSpeaker(context)
        val engine = engine(context)
        try {
            val behind = async(Dispatchers.Default) { speaker.speak(article, article) }
            waitUntil(30.seconds) { engine.isSpeaking }
            assertEquals(SpeechResult.Spoken, withTimeout(20.seconds) { speaker.speak("On top.", article) })
            assertEquals(SpeechResult.Interrupted, withTimeout(1.seconds) { behind.await() })
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun unpluggedHeadphonesInterruptTheText() = runBlocking {
        assumeTrue("the device has a speech engine", deviceHasEngine)
        // Only the system may send this broadcast, so it goes to the speaker's receivers directly.
        val receivers = CopyOnWriteArrayList<BroadcastReceiver>()
        val listened = object : ContextWrapper(context) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?, flags: Int): Intent? {
                if (filter.hasAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) receivers += receiver!!
                return super.registerReceiver(receiver, filter, permission, scheduler, flags)
            }

            override fun unregisterReceiver(receiver: BroadcastReceiver) {
                receivers -= receiver
                super.unregisterReceiver(receiver)
            }
        }
        val reading = async(Dispatchers.Default) { AndroidSpeaker(listened).speak(article, article) }
        waitUntil(30.seconds) { receivers.isNotEmpty() }
        receivers.forEach { it.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
        assertEquals(SpeechResult.Interrupted, withTimeout(2.seconds) { reading.await() })
        assertEquals(0, receivers.size, "nobody listens for it between the texts")
    }

    @Test
    fun whatTalkBackSaysComesFirstAndThenTheTextIsReadAgain() = runBlocking {
        assumeTrue("the device has a speech engine", deviceHasEngine)
        val speaker = AndroidSpeaker(context)
        val talkBack = engine(context)
        try {
            val reading = async(Dispatchers.Default) { speaker.speak("One, two, three, four, five, six.", article) }
            waitUntil(30.seconds) { talkBack.isSpeaking }
            // The platform's hidden QUEUE_DESTROY, which TalkBack uses: it clears the texts of all apps.
            talkBack.speak("Pause, button", 2, null, "TalkBack")
            waitUntil(20.seconds) { reading.isCompleted }
            assertEquals(SpeechResult.Spoken, reading.await())
        } finally {
            talkBack.shutdown()
        }
    }

    /**
     * An engine with these [voices]: the first of a language is its usual one, the last of all is the one chosen in the
     * system settings. It speaks nothing and is done at once.
     */
    private class ScriptedEngine(context: Context, private val voices: List<Voice>) : TextToSpeech(context, {}) {
        var spokenBy: String? = null
        private var chosen: Voice? = null
        private var listener: UtteranceProgressListener? = null

        override fun getDefaultVoice() = voices.last()
        override fun getVoices() = voices.toSet()
        override fun getVoice() = chosen
        override fun setLanguage(loc: Locale): Int {
            val usual = voices.firstOrNull { it.locale.language == loc.language } ?: return LANG_NOT_SUPPORTED
            chosen = usual
            return LANG_AVAILABLE
        }

        override fun setVoice(voice: Voice): Int {
            chosen = voice
            return SUCCESS
        }

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int {
            this.listener = listener
            return SUCCESS
        }

        override fun speak(text: CharSequence, queueMode: Int, params: Bundle?, utteranceId: String): Int {
            spokenBy = chosen?.name
            listener?.onDone(utteranceId)
            return SUCCESS
        }
    }

    private fun voice(name: String, locale: Locale, online: Boolean = false, installed: Boolean = true) =
        Voice(name, locale, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, online, if (installed) emptySet() else setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))

    @Test
    fun onlyAVoiceThatIsOnThePhoneReadsTheText() = runBlocking {
        suspend fun reads(vararg voices: Voice): Pair<SpeechResult, String?> {
            lateinit var engine: ScriptedEngine
            val speaker = AndroidSpeaker(context) { c, listener -> ScriptedEngine(c, voices.toList()).also { engine = it; listener.onInit(TextToSpeech.SUCCESS) } }
            return withTimeout(10.seconds) { speaker.speak("One", article) } to engine.spokenBy
        }
        val german = voice("German", Locale.GERMANY)
        val online = voice("online", Locale.US, online = true)
        val missing = voice("not installed", Locale.US, installed = false)
        val american = voice("American", Locale.US)
        val british = voice("British", Locale.UK)
        assertEquals(SpeechResult.Spoken to "British", reads(american, british), "the user's own voice")
        assertEquals(SpeechResult.Spoken to "American", reads(american, british, german), "the engine's usual voice")
        assertEquals(SpeechResult.Spoken to "American", reads(missing, online, british, american, german), "another one for the same region")
        assertEquals(SpeechResult.Spoken to "British", reads(missing, online, british, german), "or for another region")
        assertEquals(SpeechResult.NoVoice to null, reads(missing, online, german))
        assertEquals(SpeechResult.NoVoice to null, reads(online), "not even the one from the system settings")
    }

    private suspend fun engine(context: Context): TextToSpeech {
        val ready = CompletableDeferred<Int>()
        val engine = TextToSpeech(context) { ready.complete(it) }
        assertEquals(TextToSpeech.SUCCESS, withTimeout(30.seconds) { ready.await() })
        return engine
    }
}
