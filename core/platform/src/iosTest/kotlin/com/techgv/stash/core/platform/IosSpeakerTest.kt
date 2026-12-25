package com.techgv.stash.core.platform

import com.techgv.stash.core.model.SpeechResult
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonNewDeviceAvailable
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechUtterance
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.numberWithUnsignedInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ENGLISH = "Bookbinding is the process of building a book from an ordered stack of paper sheets."

/**
 * Behaves like the real synthesizer in the iOS 27 simulator, which finishes no text in a test process because nothing
 * plays its sound: a text begins a moment after it was asked for, a stop is ignored until then, and a stopped text is
 * reported as cancelled and then as finished too. Here that comes so late that the next text has been asked for.
 */
private class ScriptedSynthesizer(private val scope: CoroutineScope) : AVSpeechSynthesizer() {
    val heard = mutableListOf<AVSpeechUtterance>()
    private val waiting = ArrayDeque<AVSpeechUtterance>()
    private var now: AVSpeechUtterance? = null

    /** Never begins to speak. */
    var isStuck = false

    override fun speakUtterance(utterance: AVSpeechUtterance) {
        waiting += utterance
        scope.launch {
            delay(30)
            beginNext()
        }
    }

    override fun isSpeaking(): Boolean = now != null

    override fun stopSpeakingAtBoundary(boundary: AVSpeechBoundary): Boolean {
        val stopped = listOfNotNull(now) + waiting
        if (now == null) return false
        now = null
        waiting.clear()
        scope.launch {
            stopped.forEach { delegate?.speechSynthesizer(this@ScriptedSynthesizer, didCancelSpeechUtterance = it) }
            delay(20)
            stopped.forEach { delegate?.speechSynthesizer(this@ScriptedSynthesizer, didFinishSpeechUtterance = it) }
        }
        return true
    }

    fun finish() {
        val finished = checkNotNull(now) { "nothing is spoken" }
        now = null
        delegate?.speechSynthesizer(this, didFinishSpeechUtterance = finished)
        beginNext()
    }

    private fun beginNext() {
        if (now != null || isStuck) return
        now = waiting.removeFirstOrNull()?.also { heard += it }
    }
}

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class IosSpeakerTest {
    private lateinit var synthesizer: ScriptedSynthesizer
    private lateinit var speaker: IosSpeaker

    /** Each time the speaker takes the sound (true) and gives it back (false). */
    private val sound = mutableListOf<Boolean>()

    /** Another app keeps the sound, as a call does. */
    private var soundIsTaken = false

    private val heard get() = synthesizer.heard.map { it.speechString }

    private fun test(block: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        synthesizer = ScriptedSynthesizer(backgroundScope)
        // Not the real session: a machine without a sound device gives the test process none.
        speaker = IosSpeaker({ synthesizer }) { active -> !(active && soundIsTaken).also { if (!it) sound += active } }
        block()
        advanceUntilIdle()
    }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun post(notification: String?, key: String?, value: ULong) = NSNotificationCenter.defaultCenter
        .postNotificationName(notification, AVAudioSession.sharedInstance(), mapOf<Any?, Any?>(key to NSNumber.numberWithUnsignedInteger(value)))

    @Test
    fun aTextIsSpokenToItsEndThenTheNext() = test {
        val results = async { listOf("One", "Two").map { speaker.speak(it, ENGLISH) } }
        advanceTimeBy(100)
        assertEquals(listOf("One"), heard)
        assertFalse(results.isCompleted)
        synthesizer.finish()
        advanceTimeBy(100)
        assertEquals(listOf("One", "Two"), heard)
        synthesizer.finish()
        assertEquals(listOf(SpeechResult.Spoken, SpeechResult.Spoken), results.await())
    }

    @Test
    fun otherAppsGetTheSoundBackAfterTheLastTextNotBetweenTwo() = test {
        repeat(2) {
            val result = async { speaker.speak("One", ENGLISH) }
            advanceTimeBy(1_000)
            synthesizer.finish()
            result.await()
        }
        assertEquals(listOf(true), sound)
        advanceTimeBy(300)
        assertEquals(listOf(true, false), sound)
        val again = launch { speaker.speak("Three", ENGLISH) }
        advanceTimeBy(100)
        again.cancel()
        advanceTimeBy(300)
        assertEquals(listOf(true, false, true, false), sound)
    }

    @Test
    fun theStreakChimeIsHeardToItsEndBeforeTheSoundIsGivenBack() = test {
        val session = AVAudioSession.sharedInstance()
        val reading = launch { speaker.speak("One", ENGLISH) }
        advanceTimeBy(100)
        reading.cancel() // the reader closes, and the celebration plays its chime
        try {
            session.setCategory(AVAudioSessionCategoryAmbient, error = null)
            advanceTimeBy(1_800)
            assertEquals(listOf(true), sound, "the chime is cut off")
            advanceTimeBy(1_000)
            assertEquals(listOf(true, false), sound, "other apps stay silent")
        } finally {
            session.setCategory(AVAudioSessionCategoryPlayback, error = null)
        }
    }

    @Test
    fun whileAnotherAppKeepsTheSoundNothingIsRead() = test {
        soundIsTaken = true
        assertEquals(SpeechResult.Interrupted, speaker.speak("One", ENGLISH))
        assertEquals(emptyList(), heard)
        assertEquals(emptyList(), sound)
    }

    @Test
    fun anotherReadersTextInterruptsTheOneThatIsStillRead() = test {
        val behind = async { speaker.speak("Behind", ENGLISH) }
        advanceTimeBy(100)
        val onTop = async { speaker.speak("On top", ENGLISH) }
        advanceTimeBy(100)
        assertEquals(SpeechResult.Interrupted, behind.await())
        assertEquals(listOf("Behind", "On top"), heard)
        assertTrue(synthesizer.speaking)
        synthesizer.finish()
        assertEquals(SpeechResult.Spoken, onTop.await())
        advanceTimeBy(100)
        assertEquals(2, heard.size)
    }

    @Test
    fun cancellingStopsTheVoiceAndTheNextTextIsSpokenToItsOwnEnd() = test {
        val first = launch { speaker.speak("One", ENGLISH) }
        advanceTimeBy(100)
        first.cancel()
        val next = async { speaker.speak("Two", ENGLISH) }
        runCurrent()
        assertFalse(synthesizer.speaking)
        advanceTimeBy(100)
        assertEquals(listOf("One", "Two"), heard)
        assertTrue(synthesizer.speaking)
        // iOS has reported "One" as finished by now.
        assertFalse(next.isCompleted, "the stopped text ended the next one")
        synthesizer.finish()
        assertEquals(SpeechResult.Spoken, next.await())
    }

    @Test
    fun aTextCancelledBeforeTheVoiceBeganIsNotReadAnyway() = test {
        // Quick taps on "next": every text but the last is cancelled at once.
        for (text in listOf("One", "Two")) {
            val job = launch { speaker.speak(text, ENGLISH) }
            runCurrent()
            job.cancel()
        }
        val last = async { speaker.speak("Three", ENGLISH) }
        advanceTimeBy(500)
        assertEquals("Three", heard.last())
        assertTrue(synthesizer.speaking)
        synthesizer.finish()
        assertEquals(SpeechResult.Spoken, last.await())
        assertFalse(synthesizer.speaking, "a cancelled text is still waiting")

        val stopped = launch { speaker.speak("Four", ENGLISH) }
        runCurrent()
        stopped.cancel()
        advanceTimeBy(500)
        assertFalse(synthesizer.speaking)
    }

    @Test
    fun aCallAndUnpluggedHeadphonesInterruptIt() = test {
        val interruptions = listOf(
            Triple(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeBegan),
            Triple(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonOldDeviceUnavailable),
        )
        for ((notification, key, reason) in interruptions) {
            val result = async { speaker.speak("One", ENGLISH) }
            advanceTimeBy(100)
            // The end of an earlier call and new headphones change nothing.
            post(AVAudioSessionInterruptionNotification, AVAudioSessionInterruptionTypeKey, AVAudioSessionInterruptionTypeEnded)
            post(AVAudioSessionRouteChangeNotification, AVAudioSessionRouteChangeReasonKey, AVAudioSessionRouteChangeReasonNewDeviceAvailable)
            advanceTimeBy(100)
            assertTrue(synthesizer.speaking)
            assertFalse(result.isCompleted)

            post(notification, key, reason)
            advanceTimeBy(100)
            assertEquals(SpeechResult.Interrupted, result.await(), notification)
            assertFalse(synthesizer.speaking, notification)
        }
    }

    @Test
    fun theVoiceIsForTheLanguageOfTheArticleNotOfAShortPieceOfIt() = test {
        val articles = mapOf("ta" to "தமிழ் மொழி தமிழர்களினதும் தமிழ் பேசும் பலரதும் தாய்மொழி ஆகும்.", "hi" to "हिन्दी विश्व की एक प्रमुख भाषा है और भारत की एक राजभाषा है।", "en" to ENGLISH)
        for ((language, article) in articles) {
            val result = async { speaker.speak("Wikipedia", languageOf = article) }
            advanceTimeBy(100)
            assertEquals(language, synthesizer.heard.last().voice?.language?.substringBefore('-'))
            synthesizer.finish()
            assertEquals(SpeechResult.Spoken, result.await())
        }
    }

    @Test
    fun aLanguageWithoutAVoiceIsNotReadWithAnotherOne() = test {
        assertNull(AVSpeechSynthesisVoice.voiceWithLanguage("hy"), "iOS has an Armenian voice now: take another language")
        assertEquals(SpeechResult.NoVoice, speaker.speak("Wikipedia", languageOf = "Հայերենը հնդեվրոպական լեզվաընտանիքի առանձին ճյուղ հանդիսացող լեզու է։"))
        assertEquals(emptyList(), heard)
    }

    @Test
    fun aSynthesizerThatNeverBeginsIsGivenUp() = test {
        synthesizer.isStuck = true
        assertEquals(SpeechResult.Failed, speaker.speak("One", ENGLISH))
    }
}
