package com.techgv.stash.core.model

/** How reading a piece of text aloud ended. */
enum class SpeechResult {
    Spoken,

    /** Another app took the sound (a call, music), or the headphones were unplugged. */
    Interrupted,

    /** The device has no voice for the language of the text. */
    NoVoice,

    /** The device has no speech engine, or it does not work. */
    Failed,
}
