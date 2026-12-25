package com.techgv.stash.platform

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.speech.tts.TextToSpeech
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Real time: the engine is another app. Nothing needs to be heard, so an emulator without sound will do.
class AndroidSpeakerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val article = "Bookbinding is the process of building a book from an ordered stack of paper sheets. ".repeat(5)

    /** The shell sees every app, whatever Stash's manifest says. */
    private val deviceHasEngine: Boolean
        get() {
            val output = instrumentation.uiAutomation.executeShellCommand("cmd package query-services --brief -a ${TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE}")
            return "/" in ParcelFileDescriptor.AutoCloseInputStream(output).use { String(it.readBytes()) }
        }

    private suspend fun waitUntil(timeout: Duration, condition: () -> Boolean) = withTimeout(timeout) { while (!condition()) delay(50) }

    @Test
    fun theDevicesSpeechEngineIsVisibleToTheApp() {
        assumeTrue("the device has a speech engine", deviceHasEngine)
        val visible = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        assertTrue(visible.isNotEmpty(), "from Android 11 on the manifest has to ask for it with <queries>")
    }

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

    private suspend fun engine(context: Context): TextToSpeech {
        val ready = CompletableDeferred<Int>()
        val engine = TextToSpeech(context) { ready.complete(it) }
        assertEquals(TextToSpeech.SUCCESS, withTimeout(30.seconds) { ready.await() })
        return engine
    }
}
