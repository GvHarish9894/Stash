package com.techgv.stash.core.platform

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a dialog may be off the screen before its answer counts as lost. Guards the gap between Apple's file sheet
 * disappearing and its answer: too short would turn a real answer into a cancel. On iOS 26.4 the sheet has the file ready
 * before it closes and answers as the closing ends, so the gap is next to nothing; Apple documents no order.
 */
internal val LOST_ANSWER_AFTER = 3.seconds

private val LOOK_EVERY = 250.milliseconds

/**
 * This answer of a dialog, or null once the dialog has been away for [LOST_ANSWER_AFTER] without one. The time is counted
 * in looks, not by the clock: while the app is paused or its main thread is busy, the answer cannot come either.
 */
internal suspend fun <T : Any> Deferred<T?>.awaitWhileShown(isShown: () -> Boolean): T? {
    var goneFor = Duration.ZERO
    while (!isCompleted && goneFor < LOST_ANSWER_AFTER) {
        withTimeoutOrNull(LOOK_EVERY) { join() }
        goneFor = if (isShown()) Duration.ZERO else goneFor + LOOK_EVERY
    }
    return if (isCompleted) await() else null
}
