package com.techgv.stash.platform

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.speech.tts.TextToSpeech
import androidx.test.platform.app.InstrumentationRegistry
import com.techgv.stash.core.model.SpeechResult
import com.techgv.stash.core.platform.AndroidSpeaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Real time: the engine is another app. Nothing needs to be heard, so an emulator without sound will do.
class AndroidSpeakerDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val article = "Bookbinding is the process of building a book from an ordered stack of paper sheets. ".repeat(5)

    @Test
    fun aDeviceWithoutASpeechEngineSaysSo() = runBlocking {
        val withoutEngine = object : ContextWrapper(context) {
            override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = false
        }
        assertEquals(SpeechResult.Failed, AndroidSpeaker(withoutEngine).speak("One", article))
    }

    @Test
    fun aTextIsSpokenToItsEndAndACancelledOneSilencesTheEngine() = runBlocking {
        // Also proves the manifest's <queries>: without it Android 11+ finds no engine.
        assumeTrue("the device has a speech engine", context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty())
        val speaker = AndroidSpeaker(context)
        withTimeout(30.seconds) { assertEquals(SpeechResult.Spoken, speaker.speak("One.", article)) }

        val engine = engine(context) // the same one, seen from another app's side
        try {
            val speaking = launch(Dispatchers.Default) { speaker.speak(article, article) }
            waitUntil(30.seconds) { engine.isSpeaking }
            speaking.cancelAndJoin()
            waitUntil(2.seconds) { !engine.isSpeaking }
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

    private suspend fun waitUntil(timeout: Duration, condition: () -> Boolean) = withTimeout(timeout) { while (!condition()) delay(50) }
}
