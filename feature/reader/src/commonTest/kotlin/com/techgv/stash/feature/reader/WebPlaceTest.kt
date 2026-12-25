package com.techgv.stash.feature.reader

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class WebPlaceTest {
    /** A web view with a page; like the real ones it reports every scroll, also the ones it is told to make. */
    private class Page(override var range: Float) : WebScroll {
        lateinit var place: WebPlace
        override var offset = 0f
        override var onArticle = true

        override fun moveTo(offset: Float) = scrollTo(offset)

        /** A scroll that is not the user's: the page's own script, an anchor, the engine. */
        fun scrollTo(offset: Float) {
            this.offset = offset.coerceIn(0f, range)
            place.scrolled()
        }

        fun userScrollsTo(offset: Float) {
            place.touched()
            scrollTo(offset)
        }

        /** The page gets another length; an offset past its new end moves up to it. */
        fun becomes(range: Float) {
            this.range = range
            if (offset > range) scrollTo(range)
        }
    }

    private class Fixture(val scope: TestScope, startAt: Float, range: Float) {
        val reported = mutableListOf<Float>()
        val place = WebPlace(startAt) { reported += it }
        val page = Page(range).also {
            it.place = place
            place.page = it
        }

        init {
            place.laidOut(width = 390)
            scope.backgroundScope.launch { place.run() }
        }

        /** The current document finishes loading. */
        fun loaded() {
            place.loaded()
            scope.runCurrent()
        }

        fun afterTheLooks() {
            scope.advanceTimeBy(WebPlace.LOOKS * WebPlace.LOOK_MILLIS + 1)
        }
    }

    /** A page that is [range] long while it loads. */
    private fun TestScope.open(startAt: Float, range: Float = 1_000f) = Fixture(this, startAt, range).also { it.place.started() }

    @Test
    fun thePageOpensWhereItWasLeftOnceItHasLoaded() = runTest {
        val f = open(startAt = 0.4f, range = 100f)
        f.page.scrollTo(100f) // the end of what is there so far
        f.page.scrollTo(0f)
        assertEquals(emptyList(), f.reported, "a page that loads reports nothing by itself")

        f.page.becomes(10_000f)
        f.loaded()
        assertEquals(4_000f, f.page.offset)
        f.afterTheLooks()
        assertEquals(emptyList(), f.reported, "nor does putting it back")

        f.page.userScrollsTo(5_000f)
        assertEquals(listOf(0.5f), f.reported)
    }

    @Test
    fun aPageThatGrowsOrShrinksAfterLoadingIsPutRightForTwoSeconds() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        assertEquals(400f, f.page.offset)
        f.page.becomes(10_000f)
        advanceTimeBy(WebPlace.LOOK_MILLIS + 1)
        assertEquals(4_000f, f.page.offset)
        f.page.becomes(3_000f) // the engine moves the page up to its new end
        advanceTimeBy(WebPlace.LOOK_MILLIS + 1)
        assertEquals(1_200f, f.page.offset)

        f.afterTheLooks()
        f.page.becomes(20_000f)
        f.afterTheLooks()
        assertEquals(1_200f, f.page.offset, "not for ever")
    }

    @Test
    fun aPageIsNeverMovedAfterTheUserTouchedIt() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.place.touched()
        f.page.becomes(10_000f)
        f.afterTheLooks()
        assertEquals(400f, f.page.offset)
        assertEquals(emptyList(), f.reported, "a touch is not a scroll")
    }

    @Test
    fun aUserWhoScrollsWhileThePageLoadsKeepsTheirPlace() = runTest {
        val f = open(startAt = 0.4f)
        f.page.userScrollsTo(500f)
        assertEquals(listOf(0.5f), f.reported)
        f.page.becomes(5_000f)
        f.loaded()
        f.afterTheLooks()
        assertEquals(500f, f.page.offset)
        assertEquals(listOf(0.5f, 0.1f), f.reported, "the same place in the whole page")
    }

    @Test
    fun aTouchWhileThePageLoadsLeavesTheSavedPlaceAlone() = runTest {
        val f = open(startAt = 0.4f)
        f.place.touched()
        f.loaded()
        f.afterTheLooks()
        assertEquals(0f, f.page.offset)
        assertEquals(emptyList(), f.reported)
    }

    @Test
    fun aScrollWithoutATouchCountsOnceThePlaceIsFound() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.afterTheLooks()
        f.page.scrollTo(600f) // the space bar, or a screen reader
        assertEquals(listOf(0.6f), f.reported)
    }

    @Test
    fun aPageWithNothingSavedStaysWhereItOpens() = runTest {
        val f = open(startAt = 0f)
        f.page.scrollTo(700f) // its address has an anchor
        f.loaded()
        assertEquals(700f, f.page.offset)
        assertEquals(emptyList(), f.reported)
    }

    @Test
    fun theSavedPlaceWinsOverAnAnchorInTheAddress() = runTest {
        val f = open(startAt = 0.4f)
        f.page.scrollTo(700f)
        f.loaded()
        assertEquals(400f, f.page.offset)
    }

    @Test
    fun aPageThatFitsOnTheScreenReportsNothing() = runTest {
        val f = open(startAt = 0.4f, range = 0f)
        f.loaded()
        f.afterTheLooks()
        f.page.userScrollsTo(10f)
        assertEquals(emptyList(), f.reported)
    }

    @Test
    fun onlyTheArticleItselfIsTrackedAndItIsFoundAgainAfterBack() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.page.userScrollsTo(500f)
        f.reported.clear()

        // A link is tapped.
        f.place.started()
        f.page.onArticle = false
        f.page.scrollTo(0f)
        f.loaded()
        f.afterTheLooks()
        f.page.userScrollsTo(900f)
        assertEquals(900f, f.page.offset)
        assertEquals(emptyList(), f.reported)

        // Back: the article loads again from its top.
        f.place.started()
        f.page.onArticle = true
        f.page.scrollTo(0f)
        f.loaded()
        assertEquals(500f, f.page.offset, "where the link was tapped, not where the reader opened")
        assertEquals(emptyList(), f.reported)
    }

    @Test
    fun aPlaceTheEngineRestoredIsNotFoughtOver() = runTest {
        val f = Fixture(this, startAt = 0.4f, range = 1_000f)
        f.place.reopened()
        f.place.started()
        f.page.scrollTo(430f) // after a rotation, by the paragraph and not by the share
        f.loaded()
        f.afterTheLooks()
        assertEquals(430f, f.page.offset)
        assertEquals(emptyList(), f.reported)
        f.page.userScrollsTo(440f)
        assertEquals(listOf(0.44f), f.reported)
    }

    @Test
    fun aPlaceTheEngineDidNotRestoreIsFound() = runTest {
        val f = Fixture(this, startAt = 0.4f, range = 1_000f)
        f.place.reopened()
        f.place.started()
        f.loaded()
        assertEquals(400f, f.page.offset)
    }

    @Test
    fun aPageThatRedirectsIsStillTheArticle() = runTest {
        val f = open(startAt = 0.4f, range = 0f)
        f.loaded() // a page that only sends the browser on
        advanceTimeBy(WebPlace.LOOK_MILLIS + 1)
        f.place.started()
        f.page.becomes(1_000f)
        f.loaded()
        assertEquals(400f, f.page.offset)
    }

    @Test
    fun anotherWidthKeepsTheShareNotTheOffset() = runTest {
        val f = open(startAt = 0f, range = 10_000f)
        f.loaded()
        f.page.userScrollsTo(6_000f)
        f.reported.clear()

        // The phone is turned: longer lines, a shorter page, and the engine moves it up to its new end.
        f.place.laidOut(width = 844)
        f.page.becomes(4_000f)
        runCurrent()
        advanceTimeBy(WebPlace.LOOK_MILLIS + 1)

        assertEquals(2_400f, f.page.offset)
        assertEquals(emptyList(), f.reported, "the end of the page is not reported as read")
        f.place.laidOut(width = 844)
        f.page.userScrollsTo(2_000f)
        assertEquals(listOf(0.5f), f.reported)
    }
}
