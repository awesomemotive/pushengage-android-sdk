package com.pushengage.pushengage.RestClient

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest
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

/**
 * HTTP logging goes through PELog: level follows the SDK level (nothing below DEBUG,
 * one line per request and per response at DEBUG, headers and bodies only at VERBOSE),
 * every line is redacted, and lines carry the "PushEngage" tag with a "[NETWORK]" prefix
 * instead of OkHttp's own tag.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestClientLoggingTest {

    private val token = "cBKzP4CoSpqxZHD5aDZlGv:APA91bHMWdjoIJOwWWUWn5nH4ys6nk-zMoppltS9Kim79fuZpxw84Bdan6v4Wam-3iNqnZMzfwsrgKumAkYj0eQvZ_PouhWfBm"
    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear(); PELog.resetForTest(); PELog.init(context)
        server = MockWebServer().also { it.start() }
        // Every host a client can be built for stays on loopback; nothing reaches production.
        val local = server.url("/").toString()
        PEPrefs(context).apply {
            environment = PEConstants.PROD
            backendUrl = local
            backendCdnUrl = local
            triggerUrl = local
            loggerUrl = local
            analyticsUrl = local
        }
    }

    @After
    fun tearDown() { server.shutdown(); PELog.resetForTest() }

    private fun call(responseBody: String = "{}") {
        server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))
        RestClient.getBackendClient(context)
            .updateSubscriberStatus(UpdateSubscriberStatusRequest(1L, token, 1L, false))
            .execute()
    }

    private fun lines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg }

    private fun assertNoTokenAnywhere() {
        val all = ShadowLog.getLogs().map { it.msg }
        assertFalse(all.joinToString("\n"), all.any { it.contains("APA91b") })
        assertFalse(all.any { it.contains("cBKzP4CoSp") })
    }

    @Test
    fun atWarn_noHttpLines() {
        PELog.setLevel(PELogLevel.WARN)
        call()
        assertTrue(lines().none { it.contains("-->") || it.contains("<--") })
    }

    @Test
    fun atDebug_oneLinePerRequestAndResponse_noHeadersNoBody() {
        PELog.setLevel(PELogLevel.DEBUG)
        call("{\"marker\":\"RESPONSE_BODY\"}")
        val http = lines().filter { it.startsWith("[NETWORK] ") }
        assertEquals(http.toString(), 1, http.count { it.contains("--> ") })
        assertEquals(http.toString(), 1, http.count { it.contains("<-- ") })
        assertTrue(http.toString(), http.any { it.contains("--> PUT") || it.contains("--> POST") })
        assertTrue(http.toString(), http.any { it.contains("<-- 200") && it.contains("ms") })
        assertFalse(http.toString(), http.any { it.contains("User-Agent:") })
        assertFalse(http.any { it.contains("IsUnSubscribed") })
        assertFalse(http.any { it.contains("RESPONSE_BODY") })
        assertEquals(http.toString(), 2, http.size)
        assertNoTokenAnywhere()
    }

    @Test
    fun atVerbose_headersAndBodyLogged_withTokenRedacted() {
        PELog.setLevel(PELogLevel.VERBOSE)
        call("{\"marker\":\"RESPONSE_BODY\"}")
        assertTrue(lines().any { it.contains("User-Agent:") })
        assertTrue(lines().any { it.contains("<fcm-token>") || it.contains("<redacted>") })
        assertTrue(lines().any { it.contains("IsUnSubscribed") })
        assertTrue(lines().any { it.contains("RESPONSE_BODY") })
        assertNoTokenAnywhere()
    }

    @Test
    fun httpLines_useSdkTagAndNetworkPrefix_notOkHttpTag() {
        PELog.setLevel(PELogLevel.DEBUG)
        call()
        assertTrue(ShadowLog.getLogs().none { it.tag == "okhttp.OkHttpClient" })
        val http = lines().filter { it.contains("--> ") || it.contains("<-- ") }
        assertTrue(http.isNotEmpty())
        assertTrue(http.toString(), http.all { it.startsWith("[NETWORK] ") })
    }

    @Test
    fun atVerbose_50kbSingleLineBody_tokenNearEnd_neverLogged() {
        PELog.setLevel(PELogLevel.VERBOSE)
        val filler = (1..2_000).joinToString(",") { "{\"id\":$it,\"v\":\"abcdefghij\"}" }
        val body = "{\"items\":[$filler],\"note\":\"$token\"}"
        assertTrue(body.length > 50_000)
        call(body)
        assertNoTokenAnywhere()
        // Shown, but capped: no single logcat entry carries the whole body.
        assertTrue(lines().any { it.contains("\"items\":[") && it.contains("chars)") })
        assertTrue(ShadowLog.getLogs().all { it.msg.length <= 4_000 })
    }

    @Test
    fun atVerbose_50kbMultiLineBody_tokenOnLateLine_isRedactedNotLost() {
        PELog.setLevel(PELogLevel.VERBOSE)
        // Pretty-printed: the token's line starts well past the redactor's 16 384-char input cap.
        val filler = (1..2_000).joinToString(",\n") { "  {\"id\": $it, \"v\": \"abcdefghij\"}" }
        val body = "{\n\"items\": [\n$filler\n],\n\"note\": \"$token\"\n}"
        assertTrue(body.length > 50_000)
        call(body)
        assertNoTokenAnywhere()
        assertTrue(lines().any { it.contains("\"note\": \"<fcm-token>\"") })
    }

    @Test
    fun atDebug_hashInQueryString_isRedacted() {
        PELog.setLevel(PELogLevel.DEBUG)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        RestClient.getAnalyticsClient(context, null)
            .notificationView("Zx9_abc-123def", "tag1", PEConstants.ANDROID, PEConstants.MOBILE, "1.0.0", "UTC")
            .execute()
        val urlLine = lines().first { it.contains("--> GET") }
        assertTrue(urlLine, urlLine.contains("device_token_hash=<redacted>"))
        assertTrue(urlLine, urlLine.contains("tag=tag1"))
        assertFalse(ShadowLog.getLogs().any { it.msg.contains("Zx9_abc-123def") })
    }

    @Test
    fun atVerbose_cookieHeaders_areRedacted() {
        PELog.setLevel(PELogLevel.VERBOSE)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}")
            .addHeader("Set-Cookie", "__cf_bm=s3cr3tCookieValue; path=/"))
        RestClient.getBackendClient(context)
            .updateSubscriberStatus(UpdateSubscriberStatusRequest(1L, token, 1L, false))
            .execute()
        assertTrue(lines().any { it.startsWith("[NETWORK] Set-Cookie:") })
        assertFalse(ShadowLog.getLogs().any { it.msg.contains("s3cr3tCookieValue") })
    }

    @Test
    fun levelLoweredAfterClientBuilt_bodyNotLogged() {
        PELog.setLevel(PELogLevel.VERBOSE)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{\"secretish\":1}"))
        val api = RestClient.getBackendClient(context)
        PELog.setLevel(PELogLevel.WARN)
        api.updateSubscriberStatus(UpdateSubscriberStatusRequest(1L, token, 1L, false)).execute()
        assertEquals(emptyList<String>(), lines().filter { it.startsWith("[NETWORK]") })
    }
}
