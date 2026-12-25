package com.techgv.stash.feature.reader

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.UIKit.UIEdgeInsetsMake
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import kotlin.test.Test
import kotlin.test.assertEquals

/** The scroll position of a real `WKWebView`. No page loads in the test process, so the test sets the page's size itself. */
@OptIn(ExperimentalForeignApi::class)
class ReaderWebViewIosTest {
    private val reported = mutableListOf<Float>()
    private val place = WebPlace(startAt = 0f) { reported += it }
    private val delegate = PageDelegate(place) { {} }
    private val view = WKWebView(frame = CGRectMake(0.0, 0.0, 390.0, 700.0), configuration = WKWebViewConfiguration())
    private val page = PageScroll(view)

    private fun pageIs(height: Double) = view.scrollView.setContentSize(CGSizeMake(390.0, height))

    @Test
    fun thePagesOffsetAndRangeCountItsInsets() {
        view.scrollView.contentInset = UIEdgeInsetsMake(20.0, 0.0, 34.0, 0.0)
        pageIs(height = 10_000.0)
        assertEquals(9_354f, page.range)
        page.moveTo(0f)
        assertEquals(0f, page.offset)
        page.moveTo(4_677f)
        assertEquals(4_677f, page.offset)
        page.moveTo(page.range)
        assertEquals(page.range, page.offset)
    }

    @Test
    fun aPageShorterThanTheScreenCannotScroll() {
        assertEquals(0f, page.range, "before the first layout")
        pageIs(height = 300.0)
        assertEquals(0f, page.range)
    }

    @Test
    fun scrollingReachesTheReaderAsAShareOfThePage() {
        view.scrollView.delegate = delegate
        place.page = page
        pageIs(height = 10_700.0)
        page.moveTo(1_000f)
        assertEquals(emptyList(), reported, "not the user")
        place.touched()
        page.moveTo(2_500f)
        assertEquals(listOf(0.25f), reported)
    }
}
