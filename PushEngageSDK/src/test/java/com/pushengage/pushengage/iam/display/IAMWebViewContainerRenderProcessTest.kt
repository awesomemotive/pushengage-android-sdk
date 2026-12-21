package com.pushengage.pushengage.iam.display

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression for audit finding
 * (pe-android/IAMWebViewContainer.kt/render-process-gone-unhandled):
 *
 * The IAM WebView inherited the default WebViewClient.onRenderProcessGone (returns false),
 * which Android turns into termination of the whole host app process when the renderer dies
 * (crash or OS kill), API 26+. Reproduced on an API 34 emulator: a renderer crash killed the
 * host ("Render process crash wasn't handled ... triggering application crash"). The client
 * now returns true, tears down the dead WebView, and dismisses the message so the host lives.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IAMWebViewContainerRenderProcessTest {

    private lateinit var activity: Activity
    private lateinit var container: IAMWebViewContainer

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        container = IAMWebViewContainer(activity)
    }

    private fun webViewChild(): WebView {
        for (i in 0 until container.childCount) {
            val c = container.getChildAt(i)
            if (c is WebView) return c
        }
        throw AssertionError("container has no WebView child")
    }

    @Test
    fun onRenderProcessGone_returnsTrue_dismisses_andDoesNotCrashHost() {
        (activity.findViewById<View>(android.R.id.content) as ViewGroup).addView(container)
        container.loadContent("<html><body><p>campaign</p></body></html>")

        var dismissed = false
        container.setDismissListener { dismissed = true }

        val webView = webViewChild()
        val client = webView.webViewClient
        val detail = mock(RenderProcessGoneDetail::class.java)
        `when`(detail.didCrash()).thenReturn(true)

        // Returning true is what keeps Android from terminating the host process.
        val handled = client.onRenderProcessGone(webView, detail)

        assertTrue("onRenderProcessGone must return true to keep the host alive", handled)
        assertTrue("the message should be dismissed after the renderer dies", dismissed)
        assertNull("the dead WebView should be detached from the container", webView.parent)
    }

    @Test
    fun onRenderProcessGone_systemKill_alsoHandled() {
        container.loadContent("<html><body>x</body></html>")
        val webView = webViewChild()
        val detail = mock(RenderProcessGoneDetail::class.java)
        `when`(detail.didCrash()).thenReturn(false) // OS kill, not a crash

        val handled = webView.webViewClient.onRenderProcessGone(webView, detail)
        assertTrue(handled)
    }
}
