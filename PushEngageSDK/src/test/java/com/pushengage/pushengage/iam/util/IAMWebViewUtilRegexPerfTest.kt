package com.pushengage.pushengage.iam.util

import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression for audit finding C7
 * (pe-android/IAMWebViewUtil.kt/unanchored-tag-regex-quadratic-main-thread):
 *
 * prepareHtmlContent runs on the host UI thread when an IAM campaign is displayed. The tag
 * patterns used unbounded [^>]* runs, so find()/containsMatchIn() went O(n^2) on campaign
 * HTML containing many tag-like starts inside one '>'-free stretch. A hostile campaign could
 * block the main thread for seconds (measured ~3.7 s at 96 KB on a JVM, ~4x per doubling) and
 * ANR the host. The runs are now bounded ([^>]{0,2048}), making the scan linear.
 */
class IAMWebViewUtilRegexPerfTest {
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

    /** Many '<head ' starts with no '>' — the quadratic-triggering shape. */
    private fun pathological(tokens: Int) = "<head ".repeat(tokens)

    @Test
    fun largePathologicalCampaign_processesWellUnderAnrThreshold() {
        // ~192 KB. Pre-fix this took ~15 s (quadratic); bounded runs keep it well under a
        // generous 2 s bound that still cleanly separates linear from quadratic behaviour.
        val input = pathological(32_000)
        val start = System.nanoTime()
        IAMWebViewUtil.prepareHtmlContent(input)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("prepareHtmlContent took ${elapsedMs}ms on ${input.length}B; expected < 2000ms (linear)",
            elapsedMs < 2000)
    }

    @Test
    fun doublingInput_doesNotQuadrupleTime() {
        fun timeOf(tokens: Int): Long {
            val input = pathological(tokens)
            IAMWebViewUtil.prepareHtmlContent(input) // warm up
            val start = System.nanoTime()
            repeat(3) { IAMWebViewUtil.prepareHtmlContent(input) }
            return (System.nanoTime() - start) / 1_000_000
        }
        val small = timeOf(8_000).coerceAtLeast(1)
        val large = timeOf(16_000)
        // Quadratic would be ~4x for a 2x input; linear is ~2x. Allow headroom: assert < 3x.
        assertTrue("doubling input raised time ${small}ms -> ${large}ms (ratio ${large.toDouble() / small}); expected sub-quadratic",
            large < small * 3)
    }

    @Test
    fun correctness_injectsViewportAndBridgeForBareFragment() {
        val out = IAMWebViewUtil.prepareHtmlContent("<div>hello</div>")
        assertTrue("viewport meta injected", out.contains("name=\"viewport\""))
        assertTrue("bridge polyfill injected", out.contains("PEBridge"))
    }

    @Test
    fun correctness_existingViewportMetaPreserved() {
        val html = "<html><head><meta name=\"viewport\" content=\"width=device-width\"></head><body>x</body></html>"
        val out = IAMWebViewUtil.ensureViewportMeta(html)
        // Already has a viewport meta -> ensureViewportMeta must not add another.
        assertTrue(out === html || out == html)
    }

    @Test
    fun correctness_realHeadTagStillMatched() {
        val out = IAMWebViewUtil.ensureViewportMeta("<html><head class=\"x\"></head><body>y</body></html>")
        assertTrue("viewport inserted into existing head", out.contains("name=\"viewport\""))
        // Inserted inside the head, before </head>.
        assertTrue(out.indexOf("name=\"viewport\"") < out.indexOf("</head>"))
    }
}
