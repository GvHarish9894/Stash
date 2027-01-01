package com.techgv.stash.core.data

import com.techgv.stash.core.testing.savedItem
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/** JVM only, as on Android: iOS has no error to catch when memory or stack runs out. */
class HostilePageDownloadTest {
    @Test
    fun aPageThatRunsOutOfStackOrMemoryHasNothingToSaveForAWeek() = runTest {
        for (error in listOf(StackOverflowError(), OutOfMemoryError())) {
            val data = TestData(this, network = { throw error })
            data.connectivity.unmetered = true
            data.insert(savedItem("a"))

            assertTrue(data.downloader.run(), "$error: the run goes on")
            data.clock.advanceBy(6.days) // an interrupted attempt would be due after one
            data.downloader.run()
            assertEquals(1, data.requests.size, "$error")

            data.clock.advanceBy(1.days)
            data.downloader.run()
            assertEquals(2, data.requests.size, "$error: tried again after a week")
            data.close()
        }
    }
}
