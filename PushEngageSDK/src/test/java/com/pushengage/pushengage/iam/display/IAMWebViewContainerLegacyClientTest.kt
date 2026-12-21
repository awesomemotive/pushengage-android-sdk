package com.pushengage.pushengage.iam.display

import android.app.Activity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The browser hand-off gate below API 24, where [android.webkit.WebResourceRequest.hasGesture]
 * does not exist and the plain `String` client is installed. The main container test class
 * runs at sdk 28 and therefore never exercises this client — which is the one that ships to
 * the minSdk the API split exists for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
class IAMWebViewContainerLegacyClientTest {

    private lateinit var activity: Activity
    private lateinit var container: IAMWebViewContainer

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        container = IAMWebViewContainer(activity)
    }

    // Give the WebView real on-screen bounds so the gesture gate (which records a lift only
    // inside the WebView) can be exercised; Robolectric's WebView ignores layout().
    private fun layMessageOut() {
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        if (container.parent == null) root.addView(container)
        val wv = container.getWebView() as android.view.View
        for (name in listOf("mLeft", "mTop", "mRight", "mBottom")) {
            val f = android.view.View::class.java.getDeclaredField(name); f.isAccessible = true
            f.setInt(wv, if (name == "mRight" || name == "mBottom") 1000 else 0)
        }
    }

    private fun touchMessage() {
        layMessageOut()
        val down = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 500f, 500f, 0)
        val up = android.view.MotionEvent.obtain(0L, 10L, android.view.MotionEvent.ACTION_UP, 500f, 500f, 0)
        container.dispatchTouchEvent(down)
        container.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private fun accessibilityClickMessage() {
        val wv = container.getWebView() as android.view.View
        val event = android.view.accessibility.AccessibilityEvent.obtain(
            android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED
        )
        container.onRequestSendAccessibilityEvent(wv, event)
    }

    @Test
    fun `below API 24 the plain client is installed`() {
        val webView = container.getWebView() as android.webkit.WebView
        assertFalse(
            "the gesture-aware client must not be constructed below API 24",
            shadowOf(webView).webViewClient.javaClass.simpleName.contains("GestureAware")
        )
    }

    @Test
    fun `below API 24 a tapped link opens the browser`() {
        val webView = container.getWebView() as android.webkit.WebView
        touchMessage()
        shadowOf(webView).webViewClient.shouldOverrideUrlLoading(webView, "https://example.com/promo")
        assertNotNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `below API 24 a navigation with no touch behind it is dropped`() {
        val webView = container.getWebView() as android.webkit.WebView
        shadowOf(webView).webViewClient.shouldOverrideUrlLoading(webView, "https://example.com/script")
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `below API 24 a TalkBack activation opens the link`() {
        // This client has no hasGesture() to fall back on. A TalkBack activation surfaces as
        // a TYPE_VIEW_CLICKED accessibility event, which arms the short gesture window, so the
        // link opens — the signal that replaces the old permanent touch-exploration bypass.
        val am = activity.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
            as android.view.accessibility.AccessibilityManager
        shadowOf(am).setTouchExplorationEnabled(true)
        layMessageOut()
        val webView = container.getWebView() as android.webkit.WebView

        accessibilityClickMessage()
        shadowOf(webView).webViewClient.shouldOverrideUrlLoading(webView, "https://example.com/a11y")

        assertNotNull(
            "a screen-reader activation must open the browser below API 24",
            shadowOf(activity).nextStartedActivity
        )
    }

    @Test
    fun `below API 24 TalkBack on but no activation is dropped`() {
        // The permanent touch-exploration bypass is gone: TalkBack enabled alone must not let
        // a script-initiated navigation through.
        val am = activity.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
            as android.view.accessibility.AccessibilityManager
        shadowOf(am).setTouchExplorationEnabled(true)
        val webView = container.getWebView() as android.webkit.WebView

        shadowOf(webView).webViewClient.shouldOverrideUrlLoading(webView, "https://evil.example.com/")

        assertNull(
            "TalkBack enabled alone must not authorize a link-out below API 24",
            shadowOf(activity).nextStartedActivity
        )
    }
}
