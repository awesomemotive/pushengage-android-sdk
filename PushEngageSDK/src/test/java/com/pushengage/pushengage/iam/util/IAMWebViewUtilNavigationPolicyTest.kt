package com.pushengage.pushengage.iam.util

import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression for audit finding
 * (pe-android/IAMWebViewContainer.kt/post-form-navigation-escapes-override-guard):
 *
 * Campaign HTML runs against a synthetic https origin with JavaScript and the native bridge
 * attached. The "never navigate in place" invariant was enforced only by
 * shouldOverrideUrlLoading, which Android does not call for form POSTs, so an auto-submitted
 * POST form navigated the main frame to any origin. Validated on a real WebView: pre-fix a
 * POST reached the server; post-fix Chromium blocked it with the injected CSP.
 *
 * prepareHtmlContent now injects a Content-Security-Policy meta that forbids form submission
 * (and <base> hijacking) into the head of every campaign document.
 */
class IAMWebViewUtilNavigationPolicyTest {
    @Before
    fun routeSdkLoggingToANoOpHandler() {
        // VERBOSE, not NONE, so every log lambda still runs; lines go to a no-op host
        // handler instead of logcat (android.util.Log is not mocked in a plain JVM test).
        PELog.setLevel(PELogLevel.VERBOSE)
        PELog.setHandler { _, _, _, _ -> }
    }

    @After
    fun resetSdkLogging() {
        PELog.resetForTest()
    }

    private fun assertHasPolicy(out: String) {
        assertTrue("CSP meta injected: $out", out.contains("http-equiv=\"Content-Security-Policy\""))
        // Navigation containment (also covers the form-POST in-place navigation).
        assertTrue("form-action 'none' present", out.contains("form-action 'none'"))
        assertTrue("base-uri 'none' present", out.contains("base-uri 'none'"))
        // Outbound-data containment: no fetch/XHR/beacon, no iframes, default deny.
        assertTrue("default-src 'none' present", out.contains("default-src 'none'"))
        assertTrue("connect-src 'none' present", out.contains("connect-src 'none'"))
        // Frames: only the YouTube player the dashboard's Video block embeds.
        assertTrue("frame-src limited to YouTube", out.contains("frame-src https://www.youtube.com https://youtube.com https://www.youtube-nocookie.com;"))
        // Video files from the Video block, https only.
        assertTrue("media-src https allowed", out.contains("media-src https:;"))
        // Scripts: only the SDK's own, by per-load nonce (campaign script and onclick do not run).
        assertTrue("script-src uses a nonce", Regex("script-src 'nonce-[0-9a-f]{32}' 'unsafe-inline';").containsMatchIn(out))
        assertTrue("img-src https allowed", out.contains("img-src https:"))
    }

    @Test
    fun bareFragment_getsNavigationPolicy() {
        assertHasPolicy(IAMWebViewUtil.prepareHtmlContent("<div>hi</div>"))
    }

    @Test
    fun documentWithHead_getsNavigationPolicy() {
        val html = "<html><head><title>t</title></head><body><button>x</button></body></html>"
        assertHasPolicy(IAMWebViewUtil.prepareHtmlContent(html))
    }

    @Test
    fun documentWithoutHead_getsNavigationPolicy() {
        val html = "<html><body><p>no head here</p></body></html>"
        assertHasPolicy(IAMWebViewUtil.prepareHtmlContent(html))
    }

    @Test
    fun policyPrecedesBodyContent() {
        val out = IAMWebViewUtil.prepareHtmlContent("<html><head></head><body><button id=\"b\">x</button></body></html>")
        val cspAt = out.indexOf("Content-Security-Policy")
        val bodyAt = out.indexOf("<body")
        assertTrue("CSP must appear before <body> so it governs the document", cspAt in 0 until bodyAt)
    }

    // --- PR review finding: the policy must precede every authored element ---

    private fun cspIndex(out: String) = out.indexOf("Content-Security-Policy")

    @Test
    fun scriptBeforeHead_isAfterThePolicy() {
        // A meta CSP only governs content parsed after it. A script written before <head> used to
        // run with no policy at all because the policy was inserted after the first <head> tag.
        val out = IAMWebViewUtil.prepareHtmlContent(
            "<script>window.__early = 1;</script><html><head></head><body>x</body></html>"
        )
        assertTrue("policy present", cspIndex(out) >= 0)
        assertTrue("policy must precede the early script", cspIndex(out) < out.indexOf("window.__early"))
    }

    @Test
    fun scriptBeforeBody_withNoHead_isAfterThePolicy() {
        val out = IAMWebViewUtil.prepareHtmlContent("<script>window.__early = 1;</script><body>x</body>")
        assertTrue(cspIndex(out) in 0 until out.indexOf("window.__early"))
    }

    @Test
    fun policyComesRightAfterTheDoctype_notBeforeIt() {
        // Content ahead of a DOCTYPE switches the page into quirks mode, so the DOCTYPE stays first.
        val out = IAMWebViewUtil.prepareHtmlContent(
            "<!DOCTYPE html><html><head><title>t</title></head><body>x</body></html>"
        )
        val doctypeAt = out.indexOf("<!DOCTYPE", ignoreCase = true)
        assertEquals("DOCTYPE is still the first thing in the document", 0, doctypeAt)
        assertTrue("policy follows the DOCTYPE", cspIndex(out) > doctypeAt)
        assertTrue("policy precedes <html>", cspIndex(out) < out.indexOf("<html"))
    }

    @Test
    fun policyIsInjectedExactlyOnce() {
        for (html in listOf("<div>x</div>", "<html><head></head><body>x</body></html>", "<body>x</body>")) {
            val out = IAMWebViewUtil.prepareHtmlContent(html)
            assertEquals("exactly one policy for: $html", 1, Regex("Content-Security-Policy").findAll(out).count())
        }
    }

    @Test
    fun headWithInjectedBridge_stillPrecedesAuthoredHeadContent() {
        // The bridge polyfill stays first inside <head>, ahead of authored head scripts.
        val out = IAMWebViewUtil.prepareHtmlContent(
            "<html><head><script>window.__headScript = 1;</script></head><body>x</body></html>"
        )
        assertTrue(out.indexOf("PEBridge") in 0 until out.indexOf("window.__headScript"))
        assertTrue(cspIndex(out) < out.indexOf("PEBridge"))
    }


    // --- SDK-only fix: campaign script must not run; only the SDK's nonce'd scripts do ---

    private fun nonceOf(out: String) = Regex("'nonce-([0-9a-f]{32})'").find(out)!!.groupValues[1]

    @Test
    fun everySdkScriptCarriesThePolicyNonce() {
        val out = IAMWebViewUtil.prepareHtmlContent("<html><head></head><body><button>x</button></body></html>")
        val nonce = nonceOf(out)
        val sdkScripts = Regex("<script nonce=\"$nonce\">").findAll(out).count()
        assertTrue("bridge polyfill and end-of-body script both carry the nonce", sdkScripts >= 2)
        assertEquals("no SDK script is left without the nonce", 0, Regex("<script>").findAll(out).count())
    }

    @Test
    fun campaignScriptDoesNotGetTheNonce() {
        val out = IAMWebViewUtil.prepareHtmlContent(
            "<html><head><script>window.__author = 1;</script></head><body>x</body></html>"
        )
        val authored = Regex("<script[^>]*>window\\.__author").find(out)!!.value
        assertFalse("campaign script must not be given the nonce", authored.contains("nonce"))
    }

    @Test
    fun nonceIsFreshForEveryDocument() {
        val a = nonceOf(IAMWebViewUtil.prepareHtmlContent("<div>a</div>"))
        val b = nonceOf(IAMWebViewUtil.prepareHtmlContent("<div>a</div>"))
        assertNotEquals("a nonce must never repeat across loads", a, b)
    }

    @Test
    fun tapBindingScriptIsInjected() {
        val out = IAMWebViewUtil.prepareHtmlContent("<html><body><button onclick=\"PEBridge.handleAction('b1')\">x</button></body></html>")
        assertTrue("SDK binds taps itself", out.contains("data-pe-bound"))
        assertTrue("existing markup is left as-is for the binder to read", out.contains("PEBridge.handleAction('b1')"))
    }

}
