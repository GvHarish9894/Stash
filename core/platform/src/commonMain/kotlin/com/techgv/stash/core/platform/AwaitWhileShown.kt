package com.techgv.stash.core.platform

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a dialog may be gone from the screen before its answer counts as lost: too short would turn a real answer into a
 * cancel. Measured on the iOS 26.4 simulator, Apple's file sheet answers within 8 ms of leaving its window (an export, a
 * cancel, imports of up to 200 MB). Apple documents no order, so the rest is margin for phones and other iOS versions.
 */
internal val LOST_ANSWER_AFTER = 3.seconds

/**
 * How long a dialog may take to come up at all: too short would give up on one that is just appearing. Measured on the same
 * simulator, the first file sheet after the app starts takes up to 1.3 s to get into a window, a later one up to 0.3 s.
 */
internal val NEVER_SHOWN_AFTER = 30.seconds

private val LOOK_EVERY = 250.milliseconds

/**
 * This answer of a dialog, or null once the dialog has been gone for [LOST_ANSWER_AFTER] or has not come up for
 * [NEVER_SHOWN_AFTER] without one. The time is counted in looks, not by the clock: while the app is paused or its main
 * thread is busy, the answer cannot come either.
 */
internal suspend fun <T : Any> Deferred<T?>.awaitWhileShown(isShown: () -> Boolean): T? {
    var left = NEVER_SHOWN_AFTER
    while (!isCompleted && left > Duration.ZERO) {
        withTimeoutOrNull(LOOK_EVERY) { join() }
        left = if (isShown()) LOST_ANSWER_AFTER else left - LOOK_EVERY
    }
    return if (isCompleted) await() else null
}
