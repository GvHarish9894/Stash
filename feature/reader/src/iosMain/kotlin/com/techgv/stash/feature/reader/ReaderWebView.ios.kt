package com.techgv.stash.feature.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.techgv.stash.core.designsystem.theme.Stash
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.UIKit.UIScrollView
import platform.UIKit.UIScrollViewDelegateProtocol
import platform.WebKit.WKBackForwardListItem
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKWebView
import platform.UIKit.UIColor
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.NSObject

/** Where the page of [view] is scrolled, in points. */
@OptIn(ExperimentalForeignApi::class)
internal class PageScroll(private val view: WKWebView) : WebScroll {
    private val scroll get() = view.scrollView

    // The insets keep the page clear of the home indicator: the offset starts at minus the top one.
    private val top get() = scroll.adjustedContentInset.useContents { top }

    override val offset get() = (scroll.contentOffset.useContents { y } + top).toFloat()

    override val range: Float
        get() {
            val length = scroll.contentSize.useContents { height } + top + scroll.adjustedContentInset.useContents { bottom }
            return (length - height).coerceAtLeast(0.0).toFloat()
        }

    override val height get() = scroll.bounds.useContents { size.height }.toFloat()

    override val onArticle: Boolean
        get() = !view.canGoBack || isSamePage((view.backForwardList.backList.firstOrNull() as? WKBackForwardListItem)?.URL?.absoluteString, view.URL?.absoluteString)

    override fun moveTo(offset: Float) {
        scroll.setContentOffset(CGPointMake(scroll.contentOffset.useContents { x }, offset - top), animated = false)
    }
}

/**
 * Applies [httpsUrl] to main-frame navigations and reports progress, failures and the page's scrolling. No UI delegate, so
 * pages cannot open new windows; a link that targets one loads in this view instead.
 */
internal class PageDelegate(private val place: WebPlace, private val onEvent: () -> (WebEvent) -> Unit) :
    NSObject(), WKNavigationDelegateProtocol, UIScrollViewDelegateProtocol {
    @ObjCSignatureOverride
    override fun webView(
        webView: WKWebView,
        decidePolicyForNavigationAction: WKNavigationAction,
        decisionHandler: (WKNavigationActionPolicy) -> Unit,
    ) {
        val frame = decidePolicyForNavigationAction.targetFrame
        if (frame != null && !frame.mainFrame) return decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
        val requested = decidePolicyForNavigationAction.request.URL?.absoluteString
        val target = requested?.let(::httpsUrl)
        if (target != null && target == requested && frame != null) {
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
        } else {
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
            target?.let { NSURL.URLWithString(it) }?.let { webView.loadRequest(NSURLRequest.requestWithURL(it)) }
        }
    }

    @ObjCSignatureOverride
    override fun webView(
        webView: WKWebView,
        decidePolicyForNavigationResponse: WKNavigationResponse,
        decisionHandler: (WKNavigationResponsePolicy) -> Unit,
    ) {
        val status = (decidePolicyForNavigationResponse.response as? NSHTTPURLResponse)?.statusCode ?: 0
        if (decidePolicyForNavigationResponse.forMainFrame && status >= 400) place.httpError()
        // As WebKit decides by itself: a page is shown, a file is not downloaded.
        decisionHandler(
            if (decidePolicyForNavigationResponse.canShowMIMEType) WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow
            else WKNavigationResponsePolicy.WKNavigationResponsePolicyCancel,
        )
    }

    // shortcut: three fixed steps instead of KVO on estimatedProgress; observe it if the bar should move smoothly.
    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didStartProvisionalNavigation: WKNavigation?) {
        onEvent()(WebEvent.Progress(0.1f))
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didCommitNavigation: WKNavigation?) {
        place.started()
        onEvent()(WebEvent.Progress(0.6f))
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
        onEvent()(WebEvent.Progress(1f))
        place.loaded()
    }

    override fun scrollViewDidScroll(scrollView: UIScrollView) = place.scrolled()

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) = failed(withError)

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) = failed(withError)

    private fun failed(error: NSError) {
        if (!isCancelledNavigation(error.domain.orEmpty(), error.code)) onEvent()(WebEvent.Failed)
    }
}

private fun Color.toUIColor() = UIColor(red = red.toDouble(), green = green.toDouble(), blue = blue.toDouble(), alpha = alpha.toDouble())

@OptIn(ExperimentalForeignApi::class)
@Composable
internal actual fun PlatformWebView(url: String, startAt: Float, onEvent: (WebEvent) -> Unit, modifier: Modifier) {
    val events by rememberUpdatedState(onEvent)
    val place = rememberWebPlace(startAt, onEvent)
    // WKWebView holds its delegates weakly; this keeps them alive as long as the view.
    val delegate = remember { PageDelegate(place) { events } }
    // Until the page paints, the view shows the theme's background instead of white.
    val background = Stash.colors.bg.toUIColor()
    UIKitView(
        factory = {
            WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = WKWebViewConfiguration()).apply {
                setOpaque(false)
                backgroundColor = background
                scrollView.backgroundColor = background
                navigationDelegate = delegate
                scrollView.delegate = delegate
                place.page = PageScroll(this)
                NSURL.URLWithString(url)?.let { loadRequest(NSURLRequest.requestWithURL(it)) }
            }
        },
        modifier = modifier.follow(place),
        update = { view ->
            view.backgroundColor = background
            view.scrollView.backgroundColor = background
        },
        // Off by default; without it VoiceOver gets nothing of the page.
        properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true),
        onRelease = { view ->
            view.stopLoading()
            view.navigationDelegate = null
            view.scrollView.delegate = null
            place.page = null
        },
    )
}
