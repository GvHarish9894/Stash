package com.techgv.stash.core.platform

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AwaitWhileShownTest {
    private val answer = CompletableDeferred<String?>()
    private var shown = true

    @Test
    fun aDialogThatGoesAwayWithoutAnAnswerCountsAsCancelled() = runTest {
        val result = backgroundScope.async { answer.awaitWhileShown { shown } }
        advanceTimeBy(10.minutes)
        assertFalse(result.isCompleted, "gave up while the dialog was up")

        shown = false
        advanceTimeBy(5.seconds)
        assertTrue(result.isCompleted, "still waiting for a dialog that is gone")
        assertNull(result.await())
    }

    @Test
    fun anAnswerJustAfterTheDialogWentAwayIsKept() = runTest {
        val result = backgroundScope.async { answer.awaitWhileShown { shown } }
        advanceTimeBy(1.minutes)
        shown = false
        // The time starts at the last look that saw the dialog, a little before it went away.
        advanceTimeBy(LOST_ANSWER_AFTER - 500.milliseconds)
        answer.complete("file")
        assertEquals("file", result.await())
    }

    @Test
    fun aDialogThatIsSlowToComeUpIsNotGivenUp() = runTest {
        shown = false
        val result = backgroundScope.async { answer.awaitWhileShown { shown } }
        advanceTimeBy(20.seconds)
        shown = true
        advanceTimeBy(1.minutes)
        answer.complete("file")
        assertEquals("file", result.await())
    }

    @Test
    fun aDialogThatNeverComesUpCountsAsCancelled() = runTest {
        val result = backgroundScope.async { answer.awaitWhileShown { false } }
        advanceTimeBy(1.minutes)
        assertTrue(result.isCompleted, "still waiting for a dialog that never came up")
        assertNull(result.await())
    }
}
