package com.pushengage.pushengage

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.gson.GsonBuilder
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetworkInfo
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import com.pushengage.pushengage.Callbacks.PushEngagePermissionCallback
import com.pushengage.pushengage.permissionhandling.PEPermissionFragment
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * A wrong App ID made every launch call sync/android, get a 404, retry three times three
 * minutes apart and tell the developer nothing (2-3k requests a day from one app). A 4xx is
 * now a configuration error: reported once, never retried, and the App ID is held for 24 h.
 *
 * The requests go through the real RestClient (sync uses BASE_CDN, pointed at MockWebServer
 * via prefs). Retrofit delivers the callback on Robolectric's main looper, so each test
 * drains it after the request arrives.
 *
 * Retries go to a recording scheduler (PushEngageTestSupport.installRecordingRetryScheduler),
 * never to a real timer: a test asserts how many were scheduled and runs them itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngageSyncRejectionTest {

    private val appId = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"

    private companion object {
        /** How long the server takes to answer in the in-flight tests. */
        const val SLOW_ANSWER_MS = 700L
    }
    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var prefs: PEPrefs
    private var previousSingleton: Any? = null
    private lateinit var retries: PushEngageTestSupport.RecordingRetryScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
        PELog.resetForTest()
        server = MockWebServer().also { it.start() }
        prefs = PEPrefs(context).apply {
            siteKey = appId
            siteStatus = PEConstants.ACTIVE
            backendCdnUrl = server.url("/").toString()
            // Anything that reaches the BASE host (subscriber/add) stays on loopback too.
            backendUrl = server.url("/").toString()
            // subscriber/add's exhausted-retry path sends an ErrorLogRequest to the LOG host.
            loggerUrl = server.url("/").toString()
        }
        // A singleton of its own: see PushEngageTestSupport.installFreshSingleton.
        previousSingleton = PushEngageTestSupport.installFreshSingleton()
        PushEngageTestSupport.setStaticField("context", context)
        PushEngageTestSupport.setStaticField("prefs", prefs)
        PushEngageTestSupport.setStaticField("siteSyncRetryCount", 0)
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 0)
        retries = PushEngageTestSupport.installRecordingRetryScheduler()
    }

    @After
    fun tearDown() {
        // First, before the server goes: late callbacks (a response, or the connection
        // failure the shutdown causes) keep this test's singleton, now on throwaway prefs,
        // so they cannot NPE or touch the next test's state.
        PushEngageTestSupport.retireSingleton(context, previousSingleton)
        server.shutdown()
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngage.setFcmConfigErrorListener(null)
        PELog.resetForTest()
    }

    private fun sync() {
        PushEngage::class.java.getDeclaredMethod("callAndroidSync").apply { isAccessible = true }.invoke(null)
    }

    /** Runs the main looper for a short while so the Retrofit callback (posted from OkHttp's thread) is delivered. */
    private fun drain() {
        val deadline = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
    }

    private fun pushEngageLogs() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    /** Catalogued errors print as one headline + Fix + Docs; count the headlines. */
    private fun headlines(code: String) = pushEngageLogs().filter { it.msg.startsWith("[$code]") }

    private fun notFound() = MockResponse().setResponseCode(404)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"error_code":1007,"data":{},"error_message":"Not Found"}""")

    /**
     * Production, observed 2026-10-27: GET https://dexter-cdn.pushengage.com/p/v1/sites/<unknown>/sync/android
     * answers exactly this (status, Content-Type and body). Kept verbatim so a change in how
     * the SDK classifies it shows up here.
     */
    private fun productionUnknownAppId404() = MockResponse().setResponseCode(404)
        .setHeader("content-type", "application/json; charset=utf-8")
        .setBody("""{"error_code":1007,"data":{},"error_message":"Not Found","error":{"message":"Not Found","code":1007}}""")

    @Test
    fun productionUnknownAppId404_isAConfigurationError() {
        server.enqueue(productionUnknownAppId404())
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        val pe2001 = headlines("PE-2001")
        assertEquals(1, pe2001.size)
        assertTrue(pe2001[0].msg, pe2001[0].msg.startsWith("[PE-2001] App ID \"$appId\" was not found on PushEngage (HTTP 404)."))
        assertEquals("no retry is scheduled", 0, retries.count)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun sync404_logsPE2001Once_firesListener_andDoesNotRetry() {
        var code = -1
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> code = c })
        server.enqueue(notFound())

        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()

        val errors = pushEngageLogs().filter { it.type == Log.ERROR }
        val pe2001 = headlines("PE-2001")
        assertEquals(1, pe2001.size)
        assertEquals(Log.ERROR, pe2001[0].type)
        assertTrue(pe2001[0].msg, pe2001[0].msg.startsWith("[PE-2001] App ID \"$appId\" was not found on PushEngage (HTTP 404)."))
        // One integration error, nothing else at ERROR.
        assertEquals(errors.toString(), 1, errors.count { it.msg.startsWith("[PE-") })
        assertEquals(PEErrorCodes.SITE_NOT_FOUND, code)
        assertEquals("no retry is scheduled", 0, retries.count)
        assertEquals(0, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun sync404_thenAnotherSyncForTheSameAppId_sendsNothingMoreInThisLaunch() {
        // PR review finding: NetworkChangeReceiver calls subscribe() on every connectivity
        // change while the device is unregistered, and each one re-sent the rejected sync.
        syncOnce(notFound())
        sync()
        drain()
        assertNull("not sent again in this launch", server.takeRequest(500, TimeUnit.MILLISECONDS))
        assertEquals(1, server.requestCount)
        assertEquals(1, headlines("PE-2001").size)
        assertEquals("a 4xx is not retried within the launch", 0, retries.count)
    }

    // --- QA APPID-03: a second sync while the first is still waiting for its answer ---
    // NetworkChangeReceiver calls subscribe() on every connectivity change while the device is
    // unregistered, and each token answer starts a sync. The rejected-App-ID latch only applies
    // once the first answer is in, so a change during the first sync sent a second one.

    /** Waits for the delayed responses to arrive and their callbacks to run. */
    private fun drainSlow() {
        Thread.sleep(SLOW_ANSWER_MS + 300)
        drain()
    }

    @Test
    fun aSecondSyncWhileTheFirstIsPending_sendsNoSecondRequest() {
        server.enqueue(notFound().setHeadersDelay(SLOW_ANSWER_MS, TimeUnit.MILLISECONDS))
        server.enqueue(notFound().setHeadersDelay(SLOW_ANSWER_MS, TimeUnit.MILLISECONDS))

        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        sync() // a connectivity change while the first answer is still on its way
        drainSlow()

        assertEquals("one sync request while the first is pending", 1, server.requestCount)
        assertEquals(1, headlines("PE-2001").size)
    }

    @Test
    fun aSecondSyncWhileTheFirstIsPending_validAppId_registersOnce() {
        prefs.deviceToken = "tok"
        val ok = """{"data":{"site_status":"active","site_id":1,"delete_on_notification_disable":false}}"""
        val rejected = """{"error_code":1001,"error_message":"\"device_token\" is required"}"""
        repeat(2) {
            server.enqueue(MockResponse().setResponseCode(200).setBody(ok).setHeadersDelay(SLOW_ANSWER_MS, TimeUnit.MILLISECONDS))
            // A rejected registration keeps the test off WorkManager (see the setup-report test).
            server.enqueue(MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody(rejected))
        }

        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        sync()
        drainSlow()

        val paths = generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.map { it.path!! }.toList()
        assertEquals("only the registration follows the first sync: $paths", 1, paths.size)
        assertTrue(paths.toString(), paths[0].contains("subscriber/add"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun afterTheSyncIsAnswered_aLaterSyncIsSentAgain() {
        // The guard covers only the time a sync is in flight: a 5xx answer releases it, so
        // the scheduled retry is sent.
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(notFound())
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals("a 5xx schedules a retry", 1, retries.count)

        retries.runNext()
        assertNotNull("the retry is sent", server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun sync400_thenAnotherSync_sendsNothingMoreInThisLaunch() {
        syncOnce(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1003,"error_message":"Bad Request"}"""))
        sync()
        drain()
        assertNull(server.takeRequest(500, TimeUnit.MILLISECONDS))
        assertEquals(1, headlines("PE-2005").size)
    }

    @Test
    fun syncRejected_thenADifferentAppId_isSynced() {
        syncOnce(notFound())
        prefs.siteKey = "b5f1c2de-0000-4000-8000-000000000002"
        server.enqueue(notFound())
        sync()
        assertNotNull("a different App ID is not held back", server.takeRequest(2, TimeUnit.SECONDS))
        drain()
    }

    @Test
    fun syncFailedWithA5xx_isNotTreatedAsARejection() {
        syncOnce(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        sync()
        assertNotNull("a 5xx does not hold the App ID back", server.takeRequest(2, TimeUnit.SECONDS))
        drain()
    }

    @Test
    fun sync404_inALaterProcess_sendsTheRequest_andReportsPE2001Again() {
        syncOnce(notFound())
        val original = headlines("PE-2001").single().msg

        val codes = newProcess()
        server.enqueue(notFound())
        sync()
        assertNotNull("nothing is stored: the next launch syncs again", server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(original, headlines("PE-2001").single().msg)
        assertTrue(fixLine("PE-2001"), fixLine("PE-2001").contains("Not retried until the next app launch."))
        assertEquals(listOf(PEErrorCodes.SITE_NOT_FOUND), codes)
    }

    @Test
    fun emptyAppId_reportsPE1001_andSendsNothing() {
        prefs.siteKey = ""
        sync()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertEquals(1, headlines("PE-1001").size)
    }

    @Test
    fun sync5xx_stillRetries_andLogsNothingAtErrorLevel() {
        server.enqueue(MockResponse().setResponseCode(503))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR || it.type == Log.WARN })
        assertSyncRetriedOnce()
    }

    /** Exactly one retry is scheduled, it uses DELAY, and running it sends the request again. */
    private fun assertSyncRetriedOnce() {
        assertEquals("one retry scheduled", 1, retries.count)
        assertEquals(180_000L, retries.scheduled.single().delayMs)
        server.enqueue(MockResponse().setResponseCode(503))
        retries.runNext()
        val again = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("the retry sends the request again", again)
        assertTrue(again!!.path, again.path!!.contains("/sync/android"))
        drain()
    }

    @Test
    fun sync5xx_afterLastRetry_reportsPE2004() {
        // The retry before this one was the last allowed (RETRY_COUNT = 3).
        PushEngageTestSupport.setStaticField("siteSyncRetryCount", 3)
        server.enqueue(MockResponse().setResponseCode(503))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(4, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertEquals("no retry past RETRY_COUNT", 0, retries.count)
        val pe2004 = headlines("PE-2004")
        assertEquals(1, pe2004.size)
        assertEquals(Log.WARN, pe2004[0].type)
        assertTrue(pe2004[0].msg, pe2004[0].msg.startsWith("[PE-2004] Could not reach PushEngage after 4 attempts (sync/android)."))
    }

    @Test
    fun inactiveSite_logsPE2002_andMarksSubscriberDeleted() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"data":{"site_status":"inactive","site_id":1,"api":{}}}"""))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        val pe2002 = headlines("PE-2002")
        assertEquals(1, pe2002.size)
        assertTrue(pe2002[0].msg, pe2002[0].msg.startsWith("[PE-2002] Site \"$appId\" is \"inactive\""))
        assertTrue(prefs.isSubscriberDeleted())
    }

    @Test
    fun sync403Html_isOperational_retriesWithoutHoldOrError() {
        server.enqueue(MockResponse().setResponseCode(403)
            .setHeader("Content-Type", "text/html; charset=UTF-8")
            .setBody("<!DOCTYPE html>\n<html><head><title>Attention Required! | Cloudflare</title></head>\n<body>blocked</body></html>"))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR })
        assertSyncRetriedOnce()
    }

    @Test
    fun sync403Json_isOperational_retriesWithoutBlamingTheAppId() {
        // PR review finding: the API's public routes never answer 403, so a JSON 403 is a
        // WAF's custom block page. It was reported as PE-2005 and never retried.
        server.enqueue(MockResponse().setResponseCode(403)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1010,"error_message":"Forbidden"}"""))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertTrue(headlines("PE-2005").isEmpty())
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR })
        assertEquals(1, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertSyncRetriedOnce()
    }

    @Test
    fun sync400Json_isStillAConfigurationError() {
        server.enqueue(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1003,"error_message":"Bad Request"}"""))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        val pe2005 = headlines("PE-2005")
        assertEquals(1, pe2005.size)
        assertEquals(
            "[PE-2005] PushEngage rejected the sync request for App ID \"$appId\" (HTTP 400): Bad Request",
            pe2005[0].msg.lineSequence().first())
        assertEquals(0, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertEquals("no retry is scheduled", 0, retries.count)
    }

    @Test
    fun sync400WithMultiLineBody_reportsOneLineSnippet() {
        // A JSON content type with a body that is not JSON: the snippet is used as the message.
        server.enqueue(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("line one\n\n   line two\t" + "x".repeat(500)))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        val headline = headlines("PE-2005").single().msg.lineSequence().first()
        assertTrue(headline, headline.contains("(HTTP 400): line one line two xxx"))
        assertTrue(headline, headline.endsWith("…"))
    }

    // ---- subscriber/add (Task 10) ----

    private fun addSubscriber() {
        prefs.siteId = 1L
        prefs.deviceToken = "tok"
        PushEngage.callAddSubscriberAPI()
    }

    @Test
    fun subscriberAdd400_logsPE2003WithServerMessage_andDoesNotRetry() {
        var code = -1
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> code = c })
        server.enqueue(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1001,"error_message":"\"device_token\" is required"}"""))
        addSubscriber()
        val request = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull(request)
        assertTrue(request!!.path, request.path!!.contains("/subscriber/add"))
        drain()
        val err = headlines("PE-2003").single()
        assertEquals(Log.ERROR, err.type)
        assertEquals("[PE-2003] PushEngage rejected the subscriber registration (HTTP 400): \"device_token\" is required",
            err.msg.lineSequence().first())
        assertEquals(PEErrorCodes.SUBSCRIBER_REJECTED, code)
        assertEquals(0, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        // No retry and no remote error log.
        assertEquals(0, retries.count)
        assertEquals(1, server.requestCount)
        assertEquals("", prefs.hash)
    }

    @Test
    fun subscriberAdd400Validation_namesTheFailingField() {
        // The backend's real Joi answer: error_message alone is just "ValidationError".
        server.enqueue(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1003,"data":{},"error_message":"ValidationError","error":{"message":"ValidationError","code":1003,"details":[{"message":"\"device_token\" is required","path":"device_token"}]}}"""))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals("[PE-2003] PushEngage rejected the subscriber registration (HTTP 400): ValidationError: \"device_token\" is required",
            headlines("PE-2003").single().msg.lineSequence().first())
    }

    @Test
    fun subscriberAdd403Json_isRetried_andNotReportedAsARejection() {
        var code = -1
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> code = c })
        server.enqueue(MockResponse().setResponseCode(403)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"message":"Forbidden"}"""))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertTrue(headlines("PE-2003").isEmpty())
        assertEquals("the host is not told the App ID is wrong", -1, code)
        assertEquals("retried like a 5xx", 1, retries.count)
    }

    @Test
    fun subscriberAdd404_isAConfigurationError_andTheReRegistrationInterceptorStaysOut() {
        // RestClient's BASE-host interceptor re-registers on a 404, but never for
        // subscriber/add itself: exactly one request goes out and the 404 reaches the
        // callback, which reports PE-2003 instead of retrying.
        server.enqueue(MockResponse().setResponseCode(404)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1007,"error_message":"Not Found"}"""))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, server.requestCount)
        assertEquals("[PE-2003] PushEngage rejected the subscriber registration (HTTP 404): Not Found",
            headlines("PE-2003").single().msg.lineSequence().first())
        assertEquals(0, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertEquals(0, retries.count)
        // A rejected registration holds the App ID like a rejected sync (see the I-3 tests).
    }

    @Test
    fun subscriberAdd503_retries_andIsSilentAtErrorLevel() {
        server.enqueue(MockResponse().setResponseCode(503))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR || it.type == Log.WARN })
        assertAddRetriedOnce()
    }

    /** Exactly one subscriber/add retry is scheduled, and running it sends the request again. */
    private fun assertAddRetriedOnce() {
        assertEquals("one retry scheduled", 1, retries.count)
        assertEquals(180_000L, retries.scheduled.single().delayMs)
        server.enqueue(MockResponse().setResponseCode(503))
        retries.runNext()
        val again = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("the retry sends the request again", again)
        assertTrue(again!!.path, again.path!!.contains("/subscriber/add"))
        drain()
    }

    @Test
    fun subscriberAdd403Html_isOperational_andRetries() {
        server.enqueue(MockResponse().setResponseCode(403)
            .setHeader("Content-Type", "text/html; charset=UTF-8")
            .setBody("<!DOCTYPE html><html><title>Attention Required! | Cloudflare</title></html>"))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertTrue(headlines("PE-2003").isEmpty())
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR })
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd2xxWithoutHash_stillRetries() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertTrue(headlines("PE-2003").isEmpty())
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd503_afterLastRetry_reportsPE2004_andKeepsTheRemoteErrorLog() {
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 3)
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200)) // the logs request
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(4, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertEquals(0, retries.count)
        val pe2004 = headlines("PE-2004").single()
        assertEquals(Log.WARN, pe2004.type)
        assertEquals("[PE-2004] Could not reach PushEngage after 4 attempts (subscriber/add HTTP 503).",
            pe2004.msg.lineSequence().first())
        val log = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("ErrorLogRequest still sent", log)
        assertTrue(log!!.path, log.path!!.contains("/logs"))
        assertTrue(log.body.readUtf8().contains(PEConstants.RECORD_SUBSCRIPTION_FAILED))
    }

    @Test
    fun subscriberAddNetworkFailure_afterLastRetry_reportsPE2004_onceForTheEndpoint() {
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 3)
        // Point BASE at a closed port: connection refused -> onFailure.
        val dead = MockWebServer().also { it.start() }
        prefs.backendUrl = dead.url("/").toString()
        dead.shutdown()
        server.enqueue(MockResponse().setResponseCode(200)) // the logs request
        addSubscriber()
        val log = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull("ErrorLogRequest still sent", log)
        assertTrue(log!!.path, log.path!!.contains("/logs"))
        drain()
        val pe2004 = headlines("PE-2004").single()
        assertTrue(pe2004.msg, pe2004.msg.startsWith("[PE-2004] Could not reach PushEngage after 4 attempts ("))
        assertEquals(4, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))

        // A later HTTP exhaustion for the same endpoint does not print again.
        prefs.backendUrl = server.url("/").toString()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200)) // logs
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, headlines("PE-2004").size)
    }

    // ---- Transient 4xx and non-API (HTML) error pages: operational, never the App ID's fault ----

    private fun tooManyRequestsJson() = MockResponse().setResponseCode(429)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"error_code":429,"error_message":"Too Many Requests"}""")

    private fun tooManyRequestsHtml() = MockResponse().setResponseCode(429)
        .setHeader("Content-Type", "text/html; charset=UTF-8")
        .setBody("<!DOCTYPE html><html><title>429 Too Many Requests</title></html>")

    // OkHttp itself repeats a 408 once unless it carries a positive Retry-After; the header
    // makes the 408 reach the SDK's callback after a single request.
    private fun requestTimeout() = MockResponse().setResponseCode(408).setHeader("Retry-After", "1").setBody("")

    private fun notFoundHtml() = MockResponse().setResponseCode(404)
        .setHeader("Content-Type", "text/html")
        .setBody("<html><body>Captive portal: sign in to Wi-Fi</body></html>")

    /** Cloudflare's block for a client that sends no `Accept: text/html`, such as OkHttp. */
    private fun forbiddenPlainText() = MockResponse().setResponseCode(403)
        .setHeader("Content-Type", "text/plain; charset=UTF-8")
        .setBody("error code: 1020")

    /** The response was treated like a 5xx: no PE-200x, nothing at ERROR or WARN. */
    private fun assertOperational() {
        assertTrue(pushEngageLogs().toString(), pushEngageLogs().none { it.msg.startsWith("[PE-200") })
        assertTrue(pushEngageLogs().none { it.type == Log.ERROR || it.type == Log.WARN })
    }

    private fun syncOnce(response: MockResponse) {
        server.enqueue(response)
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
    }

    @Test
    fun sync429Json_isTransient_retriesWithoutHoldOrError() {
        syncOnce(tooManyRequestsJson())
        assertOperational()
        assertEquals(1, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
        assertSyncRetriedOnce()
    }

    @Test
    fun sync429Html_isTransient_retriesWithoutHoldOrError() {
        syncOnce(tooManyRequestsHtml())
        assertOperational()
        assertSyncRetriedOnce()
    }

    @Test
    fun sync408_isTransient_retriesWithoutHoldOrError() {
        syncOnce(requestTimeout())
        assertOperational()
        assertSyncRetriedOnce()
    }

    @Test
    fun sync403PlainText_isNotAnApiResponse_retriesWithoutError() {
        syncOnce(forbiddenPlainText())
        assertOperational()
        assertSyncRetriedOnce()
    }

    @Test
    fun sync404Html_isANonApiErrorPage_retriesWithoutHoldOrError() {
        // A captive portal or proxy answering 404 with its own page says nothing about the App ID.
        syncOnce(notFoundHtml())
        assertOperational()
        assertSyncRetriedOnce()
    }

    private fun addOnce(response: MockResponse) {
        server.enqueue(response)
        addSubscriber()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
    }

    @Test
    fun subscriberAdd429Json_isTransient_retriesWithoutHoldOrError() {
        addOnce(tooManyRequestsJson())
        assertOperational()
        assertEquals(1, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd429Html_isTransient_retriesWithoutHoldOrError() {
        addOnce(tooManyRequestsHtml())
        assertOperational()
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd408_isTransient_retriesWithoutHoldOrError() {
        addOnce(requestTimeout())
        assertOperational()
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd403PlainText_isNotAnApiResponse_retriesWithoutError() {
        addOnce(forbiddenPlainText())
        assertOperational()
        assertAddRetriedOnce()
    }

    @Test
    fun subscriberAdd404Html_isANonApiErrorPage_retriesWithoutHoldOrError() {
        addOnce(notFoundHtml())
        assertOperational()
        assertAddRetriedOnce()
    }

    // ---- Retries respect the current App ID ----

    @Test
    fun syncRetry_sendsNothing_afterTheAppIdChanged() {
        syncOnce(MockResponse().setResponseCode(503))
        // Builder.build() with another App ID stores the new key; the pending retry is for the old one.
        prefs.siteKey = "b5f1c2de-0000-4000-8000-000000000002"
        retries.runNext()
        assertNull("a stale retry for the old App ID sends nothing", server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun offlineSyncRetry_sendsNothing_afterTheAppIdChanged() {
        setOnline(false)
        sync()
        assertEquals("offline: a retry is scheduled", 1, retries.count)
        prefs.siteKey = "b5f1c2de-0000-4000-8000-000000000002"
        setOnline(true)
        retries.runNext()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun subscriberAddRetry_sendsNothing_afterTheAppIdChanged() {
        addOnce(MockResponse().setResponseCode(503))
        prefs.siteKey = "b5f1c2de-0000-4000-8000-000000000002"
        retries.runNext()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun subscriberAddRetry_sendsNothing_afterTheUserUnsubscribed() {
        PELog.setLevel(PELogLevel.DEBUG)
        addOnce(MockResponse().setResponseCode(503))
        assertEquals(1, retries.count)
        prefs.setIsManuallyUnsubscribed(true)
        retries.runNext()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertTrue(pushEngageLogs().any { it.msg.contains("subscriber/add retry dropped") && it.msg.contains("unsubscribed") })
    }

    @Test
    fun subscriberAddRetry_sendsNothing_onceTheDeviceIsRegistered() {
        PELog.setLevel(PELogLevel.DEBUG)
        addOnce(MockResponse().setResponseCode(503))
        assertEquals(1, retries.count)
        // Registered meanwhile (another add, or a sync that restored the hash).
        prefs.hash = "already-registered-hash"
        retries.runNext()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertTrue(pushEngageLogs().any { it.msg.contains("subscriber/add retry dropped") && it.msg.contains("registered") })
    }

    @Test
    fun subscriberAddRetry_stillRuns_whenReRegisteringWithAStaleStoredHash() {
        // The daily worker and subscribe(activity, callback) re-register a subscriber the
        // server deleted while its old hash is still stored; that retry must still be sent.
        prefs.hash = "stale-hash"
        prefs.setIsSubscriberDeleted(true)
        addOnce(MockResponse().setResponseCode(503))
        assertEquals(1, retries.count)
        server.enqueue(MockResponse().setResponseCode(503))
        retries.runNext()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    }

    @Test
    fun offlineSubscriberAddRetry_sendsNothing_afterTheUserUnsubscribed() {
        setOnline(false)
        addSubscriber()
        assertEquals(1, retries.count)
        prefs.setIsManuallyUnsubscribed(true)
        setOnline(true)
        retries.runNext()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun syncRetry_stillRuns_whenTheDeviceIsRegistered() {
        // The registered/unsubscribed checks are for subscriber/add only; a sync retry still runs.
        prefs.hash = "already-registered-hash"
        syncOnce(MockResponse().setResponseCode(503))
        assertEquals(1, retries.count)
        server.enqueue(MockResponse().setResponseCode(503))
        retries.runNext()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    }

    // ---- subscribe(activity, callback) ----

    @Test
    fun subscribeWithCallback_afterUnsubscribe_permissionGrant_retriesAFailedRegistration() {
        // unsubscribe() set the flag; the user now subscribes again through the permission
        // prompt. The flag was already set when this registration started, so it is not a
        // reason to drop its retry.
        prefs.setIsManuallyUnsubscribed(true)
        prefs.siteId = 1L
        prefs.deviceToken = "tok"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(nm).setNotificationsEnabled(false) // permission not granted yet
        val permission = Mockito.mockStatic(PEPermissionFragment::class.java)
        try {
            permission.`when`<Unit> { PEPermissionFragment.requestPermission(ArgumentMatchers.any(), ArgumentMatchers.any()) }
                .thenAnswer { (it.arguments[1] as PushEngagePermissionCallback).onPermissionResult(true, null) }
            server.enqueue(MockResponse().setResponseCode(503))
            val cb = PushEngageTestSupport.RecordingCallback()
            PushEngage.subscribe(null, cb)
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("subscriber/add"))
            drain()
            assertTrue(cb.successInvoked)
        } finally {
            permission.close()
        }
        assertEquals(1, retries.count)
        server.enqueue(MockResponse().setResponseCode(503))
        retries.runNext()
        val retry = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("the retry is still sent", retry)
        assertTrue(retry!!.path, retry.path!!.contains("subscriber/add"))
        drain()
    }

    private fun activeSyncWithoutSubscriberAdd() {
        // Notifications off + delete_on_notification_disable: the sync makes no subscriber/add call.
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        syncOnce(MockResponse().setResponseCode(200).setBody(
            """{"data":{"site_status":"active","site_id":1,"delete_on_notification_disable":true}}"""))
    }

    // ---- Setup report after the first sync attempt (Task 14) ----

    private fun setupReports() = pushEngageLogs().filter { it.msg.startsWith("[INIT] Setup check") }

    private fun setupReport(): String {
        assertEquals(1, setupReports().size)
        return setupReportText(pushEngageLogs().map { it.msg })
    }

    /** The report as printed: logcat gets one entry per row, so rejoin the header with its rows. */
    private fun setupReportText(msgs: List<String>): String {
        val start = msgs.indexOfFirst { it.startsWith("[INIT] Setup check") }
        check(start >= 0) { "no setup report in $msgs" }
        return (listOf(msgs[start]) + msgs.drop(start + 1).takeWhile { it.startsWith("  ") }).joinToString("\n")
    }

    @Test
    fun setupReport_atTheReleaseDefaultLevel_printsNothing() {
        syncOnce(notFound())
        assertTrue(setupReports().isEmpty())
    }

    @Test
    fun setupReport_afterFirstSync404_printsOnce_andShowsTheRejection() {
        PELog.setLevel(PELogLevel.DEBUG)
        syncOnce(notFound())
        sync() // a second attempt in the process: not sent, and no second report
        drain()
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✘ Sync — rejected: HTTP 404 (App ID not found)"))
    }

    @Test
    fun setupReport_afterATransientFailure_printsOnce_notPerRetry() {
        PELog.setLevel(PELogLevel.DEBUG)
        syncOnce(tooManyRequestsJson())
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✘ Sync — failed: HTTP 429 (transient), retrying"))
        server.enqueue(tooManyRequestsJson())
        retries.runNext()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(1, setupReports().size)
    }

    @Test
    fun setupReport_after5xx_saysFailedAndRetrying() {
        PELog.setLevel(PELogLevel.DEBUG)
        syncOnce(MockResponse().setResponseCode(503))
        assertTrue(setupReport(), setupReport().contains("✘ Sync — failed: HTTP 503, retrying"))
    }

    @Test
    fun setupReport_offline_printsAfterTheFirstAttempt() {
        PELog.setLevel(PELogLevel.DEBUG)
        setOnline(false)
        sync()
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✘ Sync — no network, retrying"))
    }

    @Test
    fun setupReport_afterAnActiveSyncWithoutRegistration_printsOnce() {
        PELog.setLevel(PELogLevel.DEBUG)
        activeSyncWithoutSubscriberAdd()
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✔ Site status — active"))
        assertTrue(setupReport(), setupReport().contains("✔ Sync — ok"))
    }

    @Test
    fun setupReport_whenTheSyncStartsARegistration_waitsForItsResult() {
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.deviceToken = "tok"
        server.enqueue(MockResponse().setResponseCode(200).setBody(
            """{"data":{"site_status":"active","site_id":1,"delete_on_notification_disable":false}}"""))
        // A rejected registration: the checklist must print after its result, not after the
        // sync's. (A successful one would need WorkManager, which is not initialised here,
        // on OkHttp's callback thread, out of reach of a thread-scoped static mock.)
        server.enqueue(MockResponse().setResponseCode(400)
            .setHeader("Content-Type", "application/json")
            .setBody("""{"error_code":1001,"error_message":"\"device_token\" is required"}"""))
        sync()
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("sync/android"))
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("subscriber/add"))
        drain()
        assertEquals(1, headlines("PE-2003").size)
        assertEquals(1, setupReports().size)
        val logs = pushEngageLogs().map { it.msg }
        val report = logs.indexOfFirst { it.startsWith("[INIT] Setup check") }
        assertTrue(logs.toString(), report > logs.indexOfFirst { it.startsWith("[PE-2003]") })
        // The sync itself succeeded; the rejected registration shows in "Subscribed".
        assertTrue(setupReport(), setupReport().contains("✔ Sync — ok"))
        assertTrue(setupReport(), setupReport().contains("✘ Subscribed"))
    }

    @Test
    fun setupReport_subscribeWithTheStoredToken_printsWithoutASync() {
        PELog.setLevel(PELogLevel.DEBUG)
        // Already registered with the token Firebase returns: subscribe() sends nothing.
        prefs.deviceToken = "fcm-token-2"
        prefs.siteId = 1L
        prefs.hash = "h1"
        withFirebaseToken { PushEngage.subscribe() }
        assertEquals(0, server.requestCount)
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✔ Subscribed"))
        assertTrue(setupReport(), setupReport().contains("✔ Sync — not needed: already registered"))
    }

    @Test
    fun setupReport_alreadySubscribedDevice_buildOnly_printsTheReport() {
        // The common relaunch: a stored hash means build() starts no subscribe() at all, so
        // nothing downstream would print the checklist.
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.deviceToken = "tok"
        prefs.siteId = 1L
        prefs.hash = "h1"
        PushEngage.Builder().addContext(context).setAppId(appId).build()
        assertEquals(0, server.requestCount)
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("✔ Sync — not needed: already registered"))
    }

    @Test
    fun setupReport_manuallyUnsubscribed_buildOnly_printsTheReport() {
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.setIsManuallyUnsubscribed(true)
        PushEngage.Builder().addContext(context).setAppId(appId).build()
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("• Sync — not attempted: unsubscribed by the app"))
    }

    @Test
    fun setupReport_permissionNotGranted_buildOnly_printsTheReport() {
        PELog.setLevel(PELogLevel.DEBUG)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        PushEngage.Builder().addContext(context).setAppId(appId).build()
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("• Sync — not attempted: notifications permission not granted"))
    }

    @Test
    fun setupReport_noGoogleServicesJson_printsTheReport() {
        PELog.setLevel(PELogLevel.DEBUG)
        val firebaseAppStatic = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic = Mockito.mockStatic(FirebaseMessaging::class.java)
        try {
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }
                .thenThrow(IllegalStateException("Default FirebaseApp is not initialized in this process"))
            PushEngageTestSupport.setStaticField("isFirebaseApiCallInProgress", false)
            PushEngage.subscribe()
        } finally {
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
        }
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("• Sync — not attempted: Firebase is not configured"))
    }

    @Test
    fun setupReport_buildWhoseTokenNeverArrives_printsFromTheFallback() {
        // FCM never answers (no Play services, a hung token request): after 10 s build()'s
        // one-shot fallback prints what is known.
        PELog.setLevel(PELogLevel.DEBUG)
        withFirebase(complete = null) {
            PushEngage.Builder().addContext(context).setAppId(appId).build()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(setupReports().isEmpty())
        // The token request is still pending at 10 s: its answer would print the checklist,
        // so the fallback waits once more (emulator finding F1, 2026-10-28) ...
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        assertTrue(setupReports().isEmpty())
        // ... and prints what is known 20 s later.
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.SECONDS)
        assertEquals(1, setupReports().size)
        assertTrue(setupReport(), setupReport().contains("• Sync — no result yet"))
        assertEquals("the fallback is not a retry", 0, retries.count)
    }

    // ---- Counters reset after success (M-2) ----

    @Test
    fun activeSync_resetsTheSyncRetryCount() {
        PushEngageTestSupport.setStaticField("siteSyncRetryCount", 2)
        activeSyncWithoutSubscriberAdd()
        assertEquals(0, PushEngageTestSupport.getStaticField("siteSyncRetryCount"))
    }

    @Test
    fun successfulRegistration_resetsTheSubscriberAddRetryCount() {
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 2)
        // A saved hash schedules the periodic workers; WorkManager is not initialised here.
        val wm = Mockito.mockStatic(androidx.work.WorkManager::class.java)
        try {
            wm.`when`<androidx.work.WorkManager> { androidx.work.WorkManager.getInstance(ArgumentMatchers.any()) }
                .thenReturn(Mockito.mock(androidx.work.WorkManager::class.java))
            addOnce(MockResponse().setResponseCode(200).setBody("""{"data":{"subscriber_hash":"h1"}}"""))
        } finally {
            wm.close()
        }
        assertEquals("h1", prefs.hash)
        assertEquals(0, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
    }

    // ---- Offline retries exhausted (M-3) ----

    private fun setOnline(online: Boolean) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val state = if (online) NetworkInfo.State.CONNECTED else NetworkInfo.State.DISCONNECTED
        val detailed = if (online) NetworkInfo.DetailedState.CONNECTED else NetworkInfo.DetailedState.DISCONNECTED
        for (type in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            shadowOf(cm).setNetworkInfo(type, ShadowNetworkInfo.newInstance(detailed, type, 0, true, state))
        }
    }

    @Test
    fun offlineSync_afterLastRetry_reportsPE2004() {
        setOnline(false)
        PushEngageTestSupport.setStaticField("siteSyncRetryCount", 3)
        sync()
        assertEquals(0, retries.count)
        val pe2004 = headlines("PE-2004").single()
        assertEquals(Log.WARN, pe2004.type)
        assertEquals("[PE-2004] Could not reach PushEngage after 4 attempts (sync/android: no network connection).",
            pe2004.msg.lineSequence().first())
        // Keyed on the endpoint: an HTTP exhaustion later in the process does not print again.
        setOnline(true)
        PushEngageTestSupport.setStaticField("siteSyncRetryCount", 3)
        syncOnce(MockResponse().setResponseCode(503))
        assertEquals(1, headlines("PE-2004").size)
    }

    @Test
    fun offlineSubscriberAdd_afterLastRetry_reportsPE2004() {
        setOnline(false)
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 3)
        addSubscriber()
        assertEquals(0, retries.count)
        assertEquals("[PE-2004] Could not reach PushEngage after 4 attempts (subscriber/add: no network connection).",
            headlines("PE-2004").single().msg.lineSequence().first())
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    // ---- End to end through Builder.build() and the subscribe path (I-5) ----

    /**
     * Runs [action] with Firebase answering getToken() at once with a new token, so
     * PushEngage.subscribe() goes straight on to callAndroidSync.
     */
    private fun withFirebaseToken(action: () -> Unit) = withFirebase(complete = { listener ->
        @Suppress("UNCHECKED_CAST") val done = Mockito.mock(Task::class.java) as Task<String>
        whenever(done.isSuccessful).thenReturn(true)
        whenever(done.result).thenReturn("fcm-token-2")
        listener.onComplete(done)
    }, action = action)

    /** Runs [action] with Firebase's getToken() handing its listener to [complete]; null never completes it. */
    private fun withFirebase(complete: ((OnCompleteListener<String>) -> Unit)?, action: () -> Unit) {
        val firebaseAppStatic = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic = Mockito.mockStatic(FirebaseMessaging::class.java)
        try {
            val messaging = Mockito.mock(FirebaseMessaging::class.java)
            @Suppress("UNCHECKED_CAST") val tokenTask = Mockito.mock(Task::class.java) as Task<String>
            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.initializeApp(context) }
                .thenReturn(Mockito.mock(FirebaseApp::class.java))
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }.thenReturn(messaging)
            whenever(messaging.token).thenReturn(tokenTask)
            whenever(tokenTask.addOnCompleteListener(any())).thenAnswer { invocation ->
                @Suppress("UNCHECKED_CAST")
                complete?.invoke(invocation.arguments[0] as OnCompleteListener<String>)
                tokenTask
            }
            whenever(tokenTask.addOnFailureListener(any())).thenReturn(tokenTask)
            // A new process (simulateNewProcess) has no instance and no token request in
            // flight; setStaticField would install a stub and turn build() into a re-init.
            if (PushEngage::class.java.getDeclaredField("instance").apply { isAccessible = true }.get(null) != null) {
                PushEngageTestSupport.setStaticField("isFirebaseApiCallInProgress", false)
            }
            action()
        } finally {
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
        }
    }

    @Test
    fun afterSync404_rebuildWithTheSameAppId_syncsAgain_andReportsOnce() {
        syncOnce(notFound())
        server.enqueue(notFound())
        server.enqueue(notFound())

        withFirebaseToken {
            // A relaunch: build() (its auto-subscribe) and a connectivity change
            // (NetworkChangeReceiver calls PushEngage.subscribe() while there is no hash).
            // build() sends its own sync again; the connectivity change does not.
            PushEngage.Builder().addContext(context).setAppId(appId).build()
            PushEngage.subscribe()
        }
        drain()

        assertNotNull("nothing is stored: the App ID is sent again", server.takeRequest(2, TimeUnit.SECONDS))
        assertTrue(server.requestCount >= 2)
        assertEquals("a 4xx is not retried", 0, retries.count)
        assertEquals("printed once per process", 1, headlines("PE-2001").size)
    }

    @Test
    fun afterSync404_rebuildWithADifferentAppId_syncsImmediately() {
        syncOnce(notFound())
        val newAppId = "b5f1c2de-0000-4000-8000-000000000002"
        // build() with a new key clears the cached site URLs, so sync would fall back to the
        // production CDN; point the CDN client at the loopback server instead.
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().setLenient().create()))
            .build()
            .create(RestClient.RTApiInterface::class.java)
        val restClientStatic = Mockito.mockStatic(RestClient::class.java)
        try {
            restClientStatic.`when`<RestClient.RTApiInterface> { RestClient.getBackendCdnClient(ArgumentMatchers.any()) }
                .thenReturn(api)
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(503))
            withFirebaseToken {
                PushEngage.Builder().addContext(context).setAppId(newAppId).build()
                PushEngage.subscribe()
            }
            val request = server.takeRequest(2, TimeUnit.SECONDS)
            assertNotNull("the new App ID syncs at once", request)
            assertEquals("/sites/$newAppId/sync/android", request!!.path)
            drain()
        } finally {
            restClientStatic.close()
        }
    }

    // ---- Emulator findings 2026-10-28 ----

    private fun scheduleSetupReportFallback() {
        PushEngage::class.java.getDeclaredMethod("scheduleSetupReportFallback").apply { isAccessible = true }.invoke(null)
    }

    /** The checklist's "Sync" row. */
    private fun syncRow() = setupReport().lines().single { it.startsWith("  ") && it.contains(" Sync") }

    /**
     * F1: the 10 s fallback fired while the first sync was in flight, printing "no result
     * yet" and using up the once-per-process checklist before the 404 arrived.
     */
    @Test
    fun setupReportFallback_whileTheSyncIsInFlight_waitsForItsOutcome() {
        PELog.setLevel(PELogLevel.DEBUG)
        sync() // nothing enqueued: MockWebServer holds the request until a response is
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        scheduleSetupReportFallback()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals("no checklist while the sync is in flight", 0, setupReports().size)

        server.enqueue(notFound())
        drain()
        assertEquals(1, setupReports().size)
        assertEquals("  ✘ Sync — rejected: HTTP 404 (App ID not found)", syncRow())
        assertEquals(1, headlines("PE-2001").size)
        // The re-armed fallback finds the checklist printed.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
        assertEquals(1, setupReports().size)
    }

    @Test
    fun setupReportFallback_whenTheSyncNeverAnswers_printsNoResultYet_onTheSecondTry() {
        PELog.setLevel(PELogLevel.DEBUG)
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        scheduleSetupReportFallback()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals(0, setupReports().size)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
        assertEquals(1, setupReports().size)
        assertEquals("  • Sync — no result yet", syncRow())
    }

    @Test
    fun setupReportFallback_withNothingInFlight_printsAfterTenSeconds() {
        PELog.setLevel(PELogLevel.DEBUG)
        scheduleSetupReportFallback()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        assertEquals(1, setupReports().size)
    }

    /** A later launch: a new process, so nothing reported earlier is deduped any more. */
    private fun newProcess(): MutableList<Int> {
        PELog.resetForTest()
        com.pushengage.pushengage.helper.PEAppId.forgetSyncRejection()
        ShadowLog.clear()
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> codes += c })
        return codes
    }

    private fun fixLine(code: String) = pushEngageLogs().map { it.msg }
        .dropWhile { !it.startsWith("[$code]") }.drop(1).first()

    // ---- QA #57: App ID changed between launches ----

    /**
     * A later launch of the app: no SDK instance yet, and prefs as the last launch left them.
     * The next build() runs the private constructor, not the re-init branch.
     */
    private fun simulateNewProcess() {
        PushEngage::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        com.pushengage.pushengage.helper.PEAppId.recordBuildVerdict(null)
        com.pushengage.pushengage.helper.PEAppId.forgetSyncRejection()
    }

    /**
     * Runs [action] with the sync (BASE_CDN) client pointed at the mock server: an App ID
     * change clears the cached site URLs, so sync would otherwise go to the production CDN.
     * Every other RestClient method stays real.
     */
    private fun withCdnOnMockServer(action: () -> Unit) {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().setLenient().create()))
            .build()
            .create(RestClient.RTApiInterface::class.java)
        val restClientStatic = Mockito.mockStatic(RestClient::class.java, Mockito.CALLS_REAL_METHODS)
        try {
            restClientStatic.`when`<RestClient.RTApiInterface> { RestClient.getBackendCdnClient(ArgumentMatchers.any()) }
                .thenReturn(api)
            action()
        } finally {
            restClientStatic.close()
        }
    }

    private fun appIdChangedLines() = pushEngageLogs().filter { it.msg.startsWith("[INIT] App ID changed from") }

    @Test
    fun appIdChangedBetweenLaunches_clearsThePreviousSite_andSyncsTheNewAppId() {
        PELog.setLevel(PELogLevel.DEBUG)
        // The last launch registered this device on site A.
        prefs.hash = "site-a-hash"
        prefs.siteId = 76524L
        prefs.projectId = "680968822857"
        prefs.deviceToken = "fcm-token-2"
        simulateNewProcess()
        val newAppId = "d97005dd-f5fe-4fe1-a949-712025e0ca91"
        // By path: the status update telling site A this device unsubscribed races the sync.
        answerByPath()

        withCdnOnMockServer {
            withFirebaseToken { PushEngage.Builder().addContext(context).setAppId(newAppId).build() }
            drain()
        }
        val paths = recordedRequests().map { it.path!! }
        assertTrue("the device re-registers: a sync for the new App ID is sent: $paths",
            paths.contains("/sites/$newAppId/sync/android"))

        assertEquals(newAppId, prefs.siteKey)
        assertEquals("site A's subscriber is forgotten", "", prefs.hash)
        assertEquals(0L, prefs.siteId)
        assertEquals("", prefs.projectId)
        val changed = appIdChangedLines().single()
        assertEquals(Log.INFO, changed.type)
        assertTrue(changed.msg, changed.msg.startsWith("[INIT] App ID changed from '$appId' to '$newAppId'"))
        // An unknown App ID gets what a fresh install with it gets.
        assertEquals(1, headlines("PE-2001").size)
    }

    // --- #57 follow-up: the previous site's subscriber is unsubscribed on the server ---
    // Clearing site A's data on the device left site A's server with an active subscriber for
    // this FCM token, so site A's campaigns still reached an app that now belongs to site B.

    /** Answers by path, since the status update and the sync race each other. */
    private fun answerByPath(statusCode: Int = 200) {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse = when {
                request.path!!.contains("subscriber/updatesubscriberstatus") -> MockResponse().setResponseCode(statusCode)
                    .setHeader("Content-Type", "application/json")
                    .setBody(if (statusCode == 200) """{"error_code":0,"data":{}}""" else """{"error_code":1007,"data":{},"error_message":"Not Found"}""")
                request.path!!.contains("sync/android") -> notFound()
                else -> MockResponse().setResponseCode(200).setBody("""{"error_code":0,"data":{}}""")
            }
        }
    }

    private fun registeredOnSiteA() {
        prefs.hash = "site-a-hash"
        prefs.siteId = 76524L
        prefs.projectId = "680968822857"
        prefs.deviceToken = "fcm-token-2"
    }

    private fun recordedRequests(): List<okhttp3.mockwebserver.RecordedRequest> =
        generateSequence { server.takeRequest(300, TimeUnit.MILLISECONDS) }.toList()

    private fun buildWithNewAppIdInANewLaunch() {
        simulateNewProcess()
        withCdnOnMockServer {
            withFirebaseToken { PushEngage.Builder().addContext(context).setAppId("d97005dd-f5fe-4fe1-a949-712025e0ca91").build() }
            drain()
        }
    }

    @Test
    fun appIdChangedBetweenLaunches_unsubscribesThePreviousSitesSubscriber() {
        registeredOnSiteA()
        answerByPath()

        buildWithNewAppIdInANewLaunch()

        val status = recordedRequests().filter { it.path!!.contains("subscriber/updatesubscriberstatus") }
        assertEquals("one status update tells site A this device unsubscribed", 1, status.size)
        val body = status[0].body.readUtf8()
        assertTrue(body, body.contains("\"site_id\":76524"))
        assertTrue(body, body.contains("\"device_token_hash\":\"site-a-hash\""))
        assertTrue(body, body.contains("\"IsUnSubscribed\":1"))
        assertEquals("site A's subscriber is still forgotten on the device", "", prefs.hash)
    }

    @Test
    fun appIdChanged_previousSiteAnswers404_doesNotRegisterAgain() {
        // RestClient re-registers on a BASE-host 404; that must not happen for this request.
        registeredOnSiteA()
        answerByPath(statusCode = 404)

        buildWithNewAppIdInANewLaunch()

        val paths = recordedRequests().map { it.path!! }
        assertTrue(paths.toString(), paths.any { it.contains("subscriber/updatesubscriberstatus") })
        assertTrue("no re-registration after the 404: $paths", paths.none { it.contains("subscriber/add") })
    }

    @Test
    fun appIdChanged_previousSubscriberAlreadyUnsubscribed_sendsNoStatusUpdate() {
        registeredOnSiteA()
        prefs.setIsManuallyUnsubscribed(true)
        answerByPath()

        buildWithNewAppIdInANewLaunch()

        val paths = recordedRequests().map { it.path!! }
        assertTrue(paths.toString(), paths.none { it.contains("subscriber/updatesubscriberstatus") })
    }

    @Test
    fun appIdChanged_noPreviousSubscriber_sendsNoStatusUpdate() {
        prefs.deviceToken = "fcm-token-2" // a token, but the device never registered on site A
        answerByPath()

        buildWithNewAppIdInANewLaunch()

        val paths = recordedRequests().map { it.path!! }
        assertTrue(paths.toString(), paths.none { it.contains("subscriber/updatesubscriberstatus") })
    }

    @Test
    fun sameAppIdBetweenLaunches_storedWithWhitespace_keepsTheSubscriber() {
        // 1.1.0 and earlier stored the App ID untrimmed; 1.2.0 trims it. Not an App ID change.
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.siteKey = " $appId\n"
        prefs.hash = "h1"
        prefs.siteId = 1L
        prefs.deviceToken = "tok"
        simulateNewProcess()

        PushEngage.Builder().addContext(context).setAppId(appId).build()

        assertEquals("h1", prefs.hash)
        assertEquals(1L, prefs.siteId)
        assertTrue(appIdChangedLines().toString(), appIdChangedLines().isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun sameAppIdOnReInit_storedWithWhitespace_keepsTheSubscriber() {
        // The re-init branch (a second build() in the process) compares trimmed values too.
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.siteKey = " $appId\n"
        prefs.hash = "h1"
        prefs.siteId = 1L

        PushEngage.Builder().addContext(context).setAppId(appId).build()

        assertEquals("h1", prefs.hash)
        assertEquals(1L, prefs.siteId)
        assertTrue(appIdChangedLines().toString(), appIdChangedLines().isEmpty())
    }

    @Test
    fun placeholderAppIdBetweenLaunches_keepsTheStoredAppIdAndSubscriber() {
        prefs.hash = "h1"
        prefs.siteId = 1L
        simulateNewProcess()

        PushEngage.Builder().addContext(context).setAppId("YOUR_APP_ID").build()

        assertEquals(appId, prefs.siteKey)
        assertEquals("h1", prefs.hash)
        assertTrue(appIdChangedLines().isEmpty())
    }

    // ---- QA #58: an unsubscribe is not undone by automatic registration ----

    private fun activeSyncBody() =
        """{"data":{"site_status":"active","site_id":1,"delete_on_notification_disable":false}}"""

    /** Runs [action] with WorkManager stubbed: a saved hash schedules the periodic workers. */
    private fun withStubbedWorkManager(action: () -> Unit) {
        val wm = Mockito.mockStatic(androidx.work.WorkManager::class.java)
        try {
            wm.`when`<androidx.work.WorkManager> { androidx.work.WorkManager.getInstance(ArgumentMatchers.any()) }
                .thenReturn(Mockito.mock(androidx.work.WorkManager::class.java))
            action()
        } finally {
            wm.close()
        }
    }

    @Test
    fun unsubscribe_beforeTheDeviceIsRegistered_isRemembered() {
        // Path 1: no hash yet (offline, no FCM token). The unsubscribe must stick, or
        // maybeAutoSubscribe, NetworkChangeReceiver and pending retries register later.
        val cb = PushEngageTestSupport.RecordingCallback()
        PushEngage.unsubscribe(cb)
        assertTrue(cb.successInvoked)
        assertTrue("the unsubscribe is remembered", prefs.isManuallyUnsubscribed())
        assertEquals("nothing is sent: there is no subscriber yet", 0, server.requestCount)
    }

    @Test
    fun syncAfterTheUserUnsubscribed_sendsNoRegistration() {
        // Path 2: a sync retry that was pending when the user unsubscribed answers 200.
        PELog.setLevel(PELogLevel.DEBUG)
        prefs.deviceToken = "tok"
        syncOnce(MockResponse().setResponseCode(503))
        assertEquals(1, retries.count)
        prefs.setIsManuallyUnsubscribed(true)

        server.enqueue(MockResponse().setResponseCode(200).setBody(activeSyncBody()))
        retries.runNext()
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("sync/android"))
        drain()

        assertNull("no subscriber/add after the unsubscribe", server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertTrue(prefs.isManuallyUnsubscribed())
        assertEquals("", prefs.hash)
    }

    @Test
    fun registrationInFlight_answeredAfterTheUserUnsubscribed_keepsTheUnsubscribe() {
        // subscriber/add went out, then the user unsubscribed before its answer. The server
        // now has an active subscriber the user opted out of: the SDK keeps the flag, stores
        // the hash, and sends the same "unsubscribed" status update unsubscribe() sends.
        prefs.siteId = 1L
        prefs.deviceToken = "tok"
        server.enqueue(MockResponse().setResponseCode(200)
            .setBody("""{"data":{"subscriber_hash":"late-hash"}}""")
            .setHeadersDelay(SLOW_ANSWER_MS, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"error_code":0,"data":{}}"""))

        withStubbedWorkManager {
            PushEngage.callAddSubscriberAPI()
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("subscriber/add"))
            val cb = PushEngageTestSupport.RecordingCallback()
            PushEngage.unsubscribe(cb) // no hash yet: answered locally
            assertTrue(cb.successInvoked)
            drainSlow()
        }

        assertTrue("the late registration does not undo the unsubscribe", prefs.isManuallyUnsubscribed())
        assertEquals("late-hash", prefs.hash)
        val status = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("the new subscriber is marked unsubscribed on the server", status)
        assertTrue(status!!.path, status.path!!.contains("subscriber/updatesubscriberstatus"))
        val body = status.body.readUtf8()
        assertTrue(body, body.contains("\"device_token_hash\":\"late-hash\""))
        assertTrue(body, body.contains("\"IsUnSubscribed\":1"))
        val cb = PushEngageTestSupport.RecordingCallback()
        PushEngage.getSubscriptionStatus(cb)
        assertEquals(false, cb.successObject)
    }

    @Test
    fun subscribeWithCallback_afterUnsubscribe_registersAgain() {
        // Explicit intent still wins: subscribe(activity, callback) after unsubscribe()
        // registers and clears the flag.
        prefs.setIsManuallyUnsubscribed(true)
        prefs.siteId = 1L
        prefs.deviceToken = "tok"
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":{"subscriber_hash":"h-again"}}"""))

        withStubbedWorkManager {
            val cb = PushEngageTestSupport.RecordingCallback()
            PushEngage.subscribe(null, cb)
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("subscriber/add"))
            drain()
            assertTrue(cb.successInvoked)
        }

        assertFalse(prefs.isManuallyUnsubscribed())
        assertEquals("h-again", prefs.hash)
    }

    // ---- QA #59: subscribe(activity, callback) before the FCM token and site id exist ----

    /**
     * subscribe(activity, callback) on a device with no FCM token and no site id yet (the
     * user denied the prompt at launch, so nothing ran), through the permission prompt. As
     * the real PEPermissionFragment does, the grant starts PushEngage.subscribe() before the
     * callback runs; the FCM token arrives later. Returns the callback.
     */
    private fun subscribeThroughThePromptBeforeTheTokenArrives(): PushEngageTestSupport.RecordingCallback {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(nm).setNotificationsEnabled(false) // denied earlier
        var tokenListener: OnCompleteListener<String>? = null
        val cb = PushEngageTestSupport.RecordingCallback()
        val permission = Mockito.mockStatic(PEPermissionFragment::class.java)
        try {
            permission.`when`<Unit> { PEPermissionFragment.requestPermission(ArgumentMatchers.any(), ArgumentMatchers.any()) }
                .thenAnswer {
                    shadowOf(nm).setNotificationsEnabled(true) // "Allow"
                    PushEngage.subscribe()
                    (it.arguments[1] as PushEngagePermissionCallback).onPermissionResult(true, null)
                }
            withFirebase(complete = { tokenListener = it }) { PushEngage.subscribe(null, cb) }
        } finally {
            permission.close()
        }
        drain()
        assertEquals("nothing is sent before the FCM token is in", 0, server.requestCount)

        // The token arrives: the sync, then one registration with the site id it stored.
        @Suppress("UNCHECKED_CAST") val done = Mockito.mock(Task::class.java) as Task<String>
        whenever(done.isSuccessful).thenReturn(true)
        whenever(done.result).thenReturn("fcm-token-2")
        server.enqueue(MockResponse().setResponseCode(200).setBody(activeSyncBody()))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":{"subscriber_hash":"h-new"}}"""))
        withStubbedWorkManager {
            assertNotNull("subscribe() asked Firebase for the token", tokenListener)
            tokenListener!!.onComplete(done)
            assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.contains("sync/android"))
            val add = server.takeRequest(2, TimeUnit.SECONDS)
            assertNotNull(add)
            assertTrue(add!!.path, add.path!!.contains("subscriber/add"))
            val body = add.body.readUtf8()
            assertTrue(body, body.contains("\"site_id\":1"))
            drain()
        }
        assertNull("exactly one registration", server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertEquals(2, server.requestCount)
        return cb
    }

    @Test
    fun subscribeWithCallback_beforeTheTokenAndSiteId_sendsOneRegistration_andNoFalsePE2003() {
        PELog.setLevel(PELogLevel.DEBUG)
        val cb = subscribeThroughThePromptBeforeTheTokenArrives()
        assertTrue("the callback reports the registration is on its way", cb.successInvoked)
        assertTrue(headlines("PE-2003").toString(), headlines("PE-2003").isEmpty())
        assertEquals("h-new", prefs.hash)
    }

    @Test
    fun subscribeWithCallback_afterUnsubscribe_beforeTheTokenAndSiteId_registersAgain() {
        // QA #58 x #59: the sync skips registration while the device is unsubscribed, so the
        // explicit subscribe that hands the registration to the sync must lift that first.
        prefs.setIsManuallyUnsubscribed(true)
        val cb = subscribeThroughThePromptBeforeTheTokenArrives()
        assertTrue(cb.successInvoked)
        assertFalse(prefs.isManuallyUnsubscribed())
        assertEquals("h-new", prefs.hash)
    }

    // ---- QA #64: the checklist printed before the permission prompt is printed again ----

    /** Every checklist printed so far, each rejoined with its rows. */
    private fun setupReportTexts(): List<String> {
        val msgs = pushEngageLogs().map { it.msg }
        return msgs.indices.filter { msgs[it].startsWith("[INIT] Setup check") }.map { setupReportText(msgs.drop(it)) }
    }

    @Test
    fun setupReport_permissionNotGrantedAtBuild_printsAgainOnceTheDeviceRegisters_andThenNoMore() {
        PELog.setLevel(PELogLevel.DEBUG)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        PushEngage.Builder().addContext(context).setAppId(appId).build()
        assertEquals(1, setupReportTexts().size)
        val first = setupReportTexts()[0]
        assertTrue(first, first.contains("✘ Subscribed"))
        assertTrue(first, first.contains("• Sync — not attempted: notifications permission not granted"))

        // The user taps Subscribe → Allow, and the device registers.
        subscribeThroughThePromptBeforeTheTokenArrives()
        assertEquals("one more checklist, for the registration", 2, setupReportTexts().size)
        val second = setupReportTexts()[1]
        assertTrue(second, second.contains("✔ FCM token"))
        assertTrue(second, second.contains("✔ Notifications enabled"))
        assertTrue(second, second.contains("✔ Subscribed"))
        assertTrue(second, second.contains("✔ Sync — ok"))

        // Nothing further in this launch: the build() fallback, or another sync.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
        server.enqueue(MockResponse().setResponseCode(503))
        sync()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        drain()
        assertEquals(2, setupReportTexts().size)
    }

}
