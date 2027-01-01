package com.techgv.stash.core.platform

import com.techgv.stash.core.model.SpeechResult

/** Reads text aloud with the device's own voices: `TextToSpeech` on Android, `AVSpeechSynthesizer` on iOS. */
interface Speaker {
    /**
     * Speaks [text] (under 4,000 characters, Android's limit) and returns when it has been spoken, or why it was not.
     * Cancelling stops the voice at once. One text at a time: a new call interrupts the one that is still spoken.
     *
     * The voice is one for the language of [languageOf], the longer text that [text] is a part of: a heading alone is too
     * short to tell. When the platform cannot tell it either, the device's own language is used.
     *
     * Other apps fall silent with the first text and get the sound back a moment after the last one, not between two.
     * Never throws. Safe to call from any thread.
     */
    suspend fun speak(text: String, languageOf: String): SpeechResult
}
