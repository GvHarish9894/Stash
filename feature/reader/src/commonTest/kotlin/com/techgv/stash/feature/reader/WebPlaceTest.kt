package com.techgv.stash.feature.reader

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.math.sign
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class WebPlaceTest {
    /** A web view with a page; like the real ones it reports every scroll, also the ones it is told to make. */
    private class Page(override var range: Float) : WebScroll {
        lateinit var place: WebPlace
        override var offset = 0f
        override val height = 700f
        override var onArticle = true

        override fun moveTo(offset: Float) = jumpsTo(offset)

        /** A scroll that is not a finger's: a contents link, the page's own script, the engine. */
        fun jumpsTo(offset: Float) {
            this.offset = offset.coerceIn(0f, range)
            place.scrolled()
        }

        /** The user drags the page, a little at a time. */
        fun userScrollsTo(offset: Float) {
            place.touched()
            while (abs(offset - this.offset) > 100f) jumpsTo(this.offset + 100f * (offset - this.offset).sign)
            jumpsTo(offset)
        }

        /** The page gets another length; an offset past its new end moves up to it. */
        fun becomes(range: Float) {
            this.range = range
            if (offset > range) jumpsTo(range)
        }
    }

    private class Fixture(val scope: TestScope, startAt: Float, range: Float) {
        private val reports = mutableListOf<Float>()
        val place = WebPlace(startAt) { reports += it }
        val page = Page(range).also {
            it.place = place
            place.page = it
        }

        init {
            place.laidOut(width = 390)
            scope.backgroundScope.launch { place.run() }
        }

        /** The last share reported since the last call, null for none. */
        fun reported(): Float? = reports.lastOrNull().also { reports.clear() }

        /** The current document finishes loading. */
        fun loaded() {
            place.loaded()
            scope.runCurrent()
        }

        fun aLook() = scope.advanceTimeBy(WebPlace.LOOK_MILLIS + 1)

        fun afterTheLooks() = scope.advanceTimeBy((WebPlace.LOOKS + 1) * WebPlace.LOOK_MILLIS + 1)
    }

    /** The article's page in a new web view, [range] long while it loads. */
    private fun TestScope.open(startAt: Float, range: Float = 1_000f) = Fixture(this, startAt, range).also { it.place.started() }

    @Test
    fun thePageOpensWhereItWasLeftOnceItHasLoaded() = runTest {
        val f = open(startAt = 0.4f, range = 100f)
        f.page.jumpsTo(100f) // the end of what is there so far
        f.page.jumpsTo(0f)
        assertEquals(null, f.reported(), "a page that loads reports nothing by itself")

        f.page.becomes(10_000f)
        f.loaded()
        assertEquals(4_000f, f.page.offset)
        f.afterTheLooks()
        assertEquals(null, f.reported(), "nor does putting it back")

        f.page.userScrollsTo(5_000f)
        assertEquals(0.5f, f.reported())
    }

    @Test
    fun aPageThatChangesItsLengthAfterLoadingIsPutRightForTwoSeconds() = runTest {
        val f = open(startAt = 0.4f, range = 0f)
        f.loaded() // Android lays the page out a moment later
        f.page.becomes(1_000f)
        f.aLook()
        assertEquals(400f, f.page.offset)
        f.page.becomes(10_000f)
        f.page.jumpsTo(700f) // the engine keeps the text on the screen where it is while a picture above it loads
        f.aLook()
        assertEquals(4_000f, f.page.offset)
        f.page.becomes(3_000f)
        f.aLook()
        assertEquals(1_200f, f.page.offset)

        f.afterTheLooks()
        f.page.becomes(20_000f)
        f.afterTheLooks()
        assertEquals(1_200f, f.page.offset, "not for ever")
        assertEquals(null, f.reported())
    }

    @Test
    fun aPageIsNeverMovedAfterTheUserTouchedIt() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.place.touched()
        f.page.becomes(10_000f)
        f.afterTheLooks()
        assertEquals(400f, f.page.offset)
        assertEquals(null, f.reported(), "a touch is not a scroll")
    }

    @Test
    fun aUserWhoScrollsWhileThePageLoadsKeepsTheirPlace() = runTest {
        val f = open(startAt = 0.4f)
        f.page.userScrollsTo(800f)
        assertEquals(0.8f, f.reported())
        f.page.becomes(5_000f)
        f.loaded()
        f.afterTheLooks()
        assertEquals(800f, f.page.offset)
        assertEquals(0.16f, f.reported(), "the same place in the whole page")
    }

    @Test
    fun aNudgeWhileThePageLoadsLeavesTheSavedPlaceAlone() = runTest {
        val f = open(startAt = 0.4f, range = 300f)
        f.page.userScrollsTo(300f) // the end of what is there so far
        f.page.becomes(10_000f)
        f.loaded()
        f.afterTheLooks()
        f.page.userScrollsTo(100f)
        f.page.userScrollsTo(600f)
        assertEquals(null, f.reported(), "still at the top, where the page opened instead of at its place")
        f.page.userScrollsTo(1_000f)
        assertEquals(0.1f, f.reported(), "reading on from there")
        f.page.userScrollsTo(0f)
        assertEquals(0f, f.reported())
    }

    @Test
    fun aShortPageNudgedWhileItLoadsCanStillBeFinished() = runTest {
        val f = open(startAt = 0.4f, range = 500f)
        f.page.userScrollsTo(100f)
        f.loaded()
        f.page.userScrollsTo(300f)
        assertEquals(null, f.reported())
        f.page.userScrollsTo(500f)
        assertEquals(1f, f.reported())
    }

    @Test
    fun aScrollWithoutATouchCountsOnceThePlaceIsFound() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.afterTheLooks()
        f.page.jumpsTo(600f) // the space bar, or a screen reader
        assertEquals(0.6f, f.reported())
    }

    @Test
    fun theUserReachesTheTopAndTheEndOfAPage() = runTest {
        val f = open(startAt = 0.4f, range = 5_000f)
        f.loaded()
        f.page.userScrollsTo(5_000f)
        assertEquals(1f, f.reported())
        f.page.userScrollsTo(0f)
        assertEquals(0f, f.reported())
    }

    @Test
    fun aPageWithNothingSavedStaysWhereItOpens() = runTest {
        val f = open(startAt = 0f)
        f.page.jumpsTo(600f) // its address has an anchor
        f.loaded()
        f.afterTheLooks()
        assertEquals(600f, f.page.offset)
        assertEquals(null, f.reported())
        f.page.userScrollsTo(500f)
        assertEquals(0.5f, f.reported())
    }

    @Test
    fun theSavedPlaceWinsOverAnAnchorInTheAddress() = runTest {
        val f = open(startAt = 0.4f)
        f.page.jumpsTo(600f)
        f.loaded()
        assertEquals(400f, f.page.offset)
    }

    @Test
    fun aPageThatFitsOnTheScreenReportsNothing() = runTest {
        val f = open(startAt = 0.4f, range = 0f)
        f.loaded()
        f.afterTheLooks()
        f.page.userScrollsTo(10f)
        assertEquals(null, f.reported())
    }

    // ---- jumps that are no finger's -------------------------------------------------------------------------------

    @Test
    fun aPageThatGetsShorterUnderTheUserIsNotFinished() = runTest {
        val f = open(startAt = 0.4f, range = 10_000f)
        f.loaded()
        f.afterTheLooks()
        f.page.becomes(500f) // a paywall cuts the text off: the engine moves the page to its new end
        assertEquals(500f, f.page.offset)
        assertEquals(null, f.reported())

        f.page.userScrollsTo(400f)
        assertEquals(0.8f, f.reported(), "from there on it is the user again")
    }

    @Test
    fun aPageWhoseProcessEndedIsFoundAgain() = runTest {
        val f = open(startAt = 0f, range = 10_000f)
        f.loaded()
        f.page.userScrollsTo(6_000f)
        assertEquals(0.6f, f.reported())

        f.page.jumpsTo(0f) // iOS ended it in the background, and loads it again when it shows
        assertEquals(null, f.reported())
        f.place.started()
        f.loaded()
        f.aLook()
        assertEquals(6_000f, f.page.offset)
    }

    @Test
    fun goingBackFromAContentsLinkDoesNotLoseThePlace() = runTest {
        val f = open(startAt = 0.04f, range = 10_000f)
        f.loaded()
        f.afterTheLooks()
        f.page.jumpsTo(500f) // with a screen reader, so without a touch
        assertEquals(0.05f, f.reported())

        f.page.jumpsTo(6_000f) // a contents link
        f.loaded() // Android calls the end of the jump a load
        f.afterTheLooks()
        assertEquals(6_000f, f.page.offset, "a jump within the page is not a page that has to be found")
        assertEquals(null, f.reported())
        f.page.userScrollsTo(6_500f)
        assertEquals(0.65f, f.reported())

        f.page.jumpsTo(500f) // Back goes to the contents first, and then closes the reader
        f.loaded()
        f.afterTheLooks()
        assertEquals(500f, f.page.offset)
        assertEquals(null, f.reported())
    }

    // ---- other documents ------------------------------------------------------------------------------------------

    @Test
    fun onlyTheArticleItselfIsTrackedAndTheEngineFindsItAfterBack() = runTest {
        val f = open(startAt = 0.4f, range = 10_000f)
        f.loaded()
        f.page.userScrollsTo(5_000f)
        assertEquals(0.5f, f.reported())

        // A link is tapped.
        f.place.started()
        f.page.onArticle = false
        f.page.jumpsTo(0f)
        f.loaded()
        f.afterTheLooks()
        f.page.userScrollsTo(900f)
        assertEquals(900f, f.page.offset)
        assertEquals(null, f.reported())

        // Back: the article is shorter than it was, and the engine still knows the very offset.
        f.place.started()
        f.page.onArticle = true
        f.loaded()
        f.page.becomes(8_000f)
        f.page.jumpsTo(5_000f)
        f.afterTheLooks()
        assertEquals(5_000f, f.page.offset)
        assertEquals(null, f.reported())
    }

    @Test
    fun anArticleTheEngineDoesNotFindAfterBackIsFoundAnyway() = runTest {
        val f = open(startAt = 0.4f)
        f.loaded()
        f.page.userScrollsTo(500f)
        f.place.started()
        f.page.onArticle = false
        f.page.jumpsTo(0f)
        f.loaded()
        f.page.userScrollsTo(300f)

        f.place.started()
        f.page.onArticle = true
        f.loaded() // on Android the offset is still that of the other page
        f.page.jumpsTo(0f)
        f.aLook()
        assertEquals(500f, f.page.offset, "where the link was tapped, not where the reader opened")
    }

    @Test
    fun aPageThatRedirectsIsStillTheArticle() = runTest {
        val f = open(startAt = 0.4f, range = 0f)
        f.loaded() // a page that only sends the browser on
        f.aLook()
        f.place.started()
        f.page.becomes(1_000f)
        f.loaded()
        f.aLook()
        assertEquals(400f, f.page.offset)
    }

    @Test
    fun anErrorPageOfTheServerIsNotTheArticle() = runTest {
        val f = Fixture(this, startAt = 0.4f, range = 3_000f)
        f.place.httpError()
        f.place.started()
        f.loaded()
        f.afterTheLooks()
        assertEquals(0f, f.page.offset)
        f.page.userScrollsTo(3_000f)
        assertEquals(null, f.reported(), "its end is not the end of the article")

        // The page has a button to try again, and now the article comes.
        f.place.started()
        f.page.jumpsTo(0f)
        f.loaded()
        f.aLook()
        assertEquals(1_200f, f.page.offset)
        f.page.userScrollsTo(1_500f)
        assertEquals(0.5f, f.reported())
    }

    // ---- another width --------------------------------------------------------------------------------------------

    /** Android builds a new web view, whose engine goes to the old offset in a page that is shorter now: its end. */
    @Test
    fun afterARotationTheShareWinsOverTheOffsetTheEngineRemembers() = runTest {
        val f = open(startAt = 0.76f, range = 0f)
        f.loaded()
        f.page.becomes(5_640f)
        f.page.jumpsTo(8_160f)
        assertEquals(5_640f, f.page.offset)
        f.aLook()
        assertEquals(0.76f * 5_640f, f.page.offset)
        f.afterTheLooks()
        assertEquals(null, f.reported())
    }

    @Test
    fun anotherWidthKeepsTheShareNotTheOffset() = runTest {
        for (whileLoading in listOf(false, true)) {
            val f = open(startAt = 0f, range = 10_000f)
            if (!whileLoading) f.loaded()
            f.page.userScrollsTo(6_000f)
            f.reported()

            // The phone is turned: longer lines, a shorter page, and the engine moves it up to its new end.
            f.place.laidOut(width = 844)
            f.page.becomes(4_000f)
            assertEquals(4_000f, f.page.offset)
            if (whileLoading) f.loaded() else runCurrent()
            f.aLook()

            assertEquals(2_400f, f.page.offset, "while loading: $whileLoading")
            assertEquals(null, f.reported(), "the end of the page is not reported as read")
            f.place.laidOut(width = 844)
            f.page.userScrollsTo(2_000f)
            assertEquals(0.5f, f.reported())
        }
    }
}
