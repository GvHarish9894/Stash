package com.techgv.stash.core.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReadProgressTest {
    @Test
    fun theShareIsWhatIsScrolledPastOfWhatCanScroll() {
        assertEquals(0.25f, ReadProgress.share(offset = 500f, range = 2_000f))
        assertEquals(0f, ReadProgress.share(offset = -40f, range = 2_000f), "pulled past the top on iOS")
        assertEquals(1f, ReadProgress.share(offset = 2_040f, range = 2_000f), "and past the end")
    }

    @Test
    fun aPageThatFitsOnTheScreenHasNoShare() {
        assertNull(ReadProgress.share(offset = 0f, range = 0f))
        assertNull(ReadProgress.share(offset = 0f, range = -300f))
    }

    @Test
    fun onlyAnArticleInTheMiddleKeepsAProgress() {
        for (share in listOf(0f, 0.01f, 0.0299f)) assertNull(ReadProgress.kept(share), "$share is not started")
        for (share in listOf(0.03f, 0.4f, 0.9699f)) assertEquals(share, ReadProgress.kept(share))
        for (share in listOf(0.97f, 0.99f, 1f)) assertNull(ReadProgress.kept(share), "$share is finished")
    }

    @Test
    fun nonsenseIsNoProgress() {
        for (share in listOf(-1f, 40f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) assertNull(ReadProgress.kept(share), "$share")
    }
}
