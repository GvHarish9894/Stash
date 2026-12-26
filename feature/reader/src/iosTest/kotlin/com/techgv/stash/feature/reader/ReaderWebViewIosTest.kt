package com.techgv.stash.feature.reader

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURL
import platform.UIKit.UIEdgeInsetsMake
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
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
        page.moveTo(1_500f)
        assertEquals(listOf(0.15f), reported)
        page.moveTo(4_000f)
        assertEquals(listOf(0.15f), reported, "more than a screen at once is no finger")
    }

    private class Answer(private val status: Long, private val shows: Boolean = true) : WKNavigationResponse() {
        override fun response() = NSHTTPURLResponse(NSURL(string = "https://example.com"), status, null, null)
        override fun isForMainFrame() = true
        override fun canShowMIMEType() = shows
    }

    private fun answered(answer: Answer): WKNavigationResponsePolicy? {
        var policy: WKNavigationResponsePolicy? = null
        delegate.webView(view, decidePolicyForNavigationResponse = answer) { policy = it }
        return policy
    }

    @Test
    fun anErrorPageOfTheServerShowsButIsNotTheArticle() {
        view.scrollView.delegate = delegate
        place.page = page
        pageIs(height = 10_700.0)
        assertEquals(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow, answered(Answer(404)))
        delegate.webView(view, didCommitNavigation = null)
        place.touched()
        page.moveTo(500f)
        assertEquals(emptyList(), reported)

        assertEquals(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow, answered(Answer(200)))
        delegate.webView(view, didCommitNavigation = null)
        place.touched()
        page.moveTo(1_000f)
        assertEquals(listOf(0.1f), reported)
    }

    @Test
    fun aFileThatCannotBeShownIsNotOpened() =
        assertEquals(WKNavigationResponsePolicy.WKNavigationResponsePolicyCancel, answered(Answer(200, shows = false)))
}
