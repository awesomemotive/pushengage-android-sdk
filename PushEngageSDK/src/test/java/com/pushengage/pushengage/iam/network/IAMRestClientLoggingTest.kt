package com.pushengage.pushengage.iam.network

import android.util.Log
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * IAMRestClient's HTTP log goes through the same PEHttpLogger pipeline as RestClient:
 * redacted, under the "PushEngage" tag with a "[NETWORK]" prefix, never at WARN or above.
 *
 * Audit H2: the client is a process-wide singleton built on first use. It used to decide
 * once, at build time, whether to log full bodies, so bodies kept printing after the host
 * turned logging off. The SDK level is now read on every request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IAMRestClientLoggingTest {

    private val email = "jane.doe@example.com"
    private lateinit var server: MockWebServer
    private val okHttpJul = mutableListOf<String>()
    private val okHttpLogger: Logger = Logger.getLogger("okhttp3.OkHttpClient")
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { okHttpJul.add(record.message ?: "") }
        override fun flush() {}
        override fun close() {}
    }

    @Before
    fun setUp() {
        ShadowLog.clear()
        PELog.resetForTest()
        server = MockWebServer().also { it.start() }
        okHttpLogger.addHandler(handler)
        okHttpLogger.level = java.util.logging.Level.ALL
    }

    @After
    fun tearDown() {
        okHttpLogger.removeHandler(handler)
        server.shutdown()
        PELog.resetForTest()
    }

    private fun call(marker: String) {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
            .setBody("{\"error_code\":0,\"data\":{\"marker\":\"$marker\",\"email\":\"$email\"}}"))
        IAMRestClient.api(server.url("/p/v1/").toString()).getMetadata("site").execute()
    }

    private fun sdkLines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    @Test
    fun atVerbose_bodyLoggedUnderSdkTag_redacted_neverAtWarn_neverOkHttpTag() {
        PELog.setLevel(PELogLevel.VERBOSE)
        call("BODY_ON")
        val lines = sdkLines()
        assertTrue(lines.toString(), lines.any { it.msg.startsWith("[NETWORK] ") && it.msg.contains("BODY_ON") })
        assertTrue(lines.toString(), lines.filter { it.msg.contains("--> ") || it.msg.contains("<-- ") }
            .all { it.msg.startsWith("[NETWORK] ") })
        assertTrue(lines.any { it.msg.contains("<email>") })
        assertFalse(ShadowLog.getLogs().any { it.msg.contains(email) })
        assertEquals(emptyList<ShadowLog.LogItem>(), lines.filter { it.type >= Log.WARN })
        assertTrue(ShadowLog.getLogs().none { it.tag.startsWith("okhttp") })
        assertEquals(emptyList<String>(), okHttpJul)
    }

    @Test
    fun levelIsReadOnEveryRequest_ofTheSingletonClient() {
        PELog.setLevel(PELogLevel.VERBOSE)
        call("BODY_ON")
        assertTrue(sdkLines().any { it.msg.contains("BODY_ON") })

        // Lowered afterwards on the SAME singleton client: nothing may be logged.
        ShadowLog.clear()
        PELog.setLevel(PELogLevel.WARN)
        call("BODY_OFF")
        assertEquals(emptyList<ShadowLog.LogItem>(), sdkLines().filter { it.msg.startsWith("[NETWORK]") })

        // DEBUG: one line per request and response, no body.
        ShadowLog.clear()
        PELog.setLevel(PELogLevel.DEBUG)
        call("BODY_DEBUG")
        val network = sdkLines().filter { it.msg.startsWith("[NETWORK]") }.map { it.msg }
        assertEquals(network.toString(), 2, network.size)
        assertTrue(network.toString(), network[0].contains("--> GET"))
        assertTrue(network.toString(), network[1].contains("<-- 200"))
        assertFalse(network.any { it.contains("BODY_DEBUG") })

        // Raised again: bodies return without rebuilding the client.
        ShadowLog.clear()
        PELog.setLevel(PELogLevel.VERBOSE)
        call("BODY_AGAIN")
        assertTrue(sdkLines().any { it.msg.contains("BODY_AGAIN") })
    }
}
