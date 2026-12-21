package com.pushengage.pushengage.DataWorker

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerParameters
import com.pushengage.pushengage.PushEngage
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.helper.PEUtilities
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.model.response.AndroidSyncResponse
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WeeklySyncDataWorkerTest {

    private lateinit var context: Context
    private lateinit var prefs: PEPrefs
    private lateinit var worker: WeeklySyncDataWorker
    private lateinit var backendCdnClient: RestClient.RTApiInterface
    private lateinit var restClientStatic: MockedStatic<RestClient>
    private lateinit var peUtilitiesStatic: MockedStatic<PEUtilities>
    private lateinit var notificationManagerCompatStatic: MockedStatic<NotificationManagerCompat>
    private lateinit var pushEngageStatic: MockedStatic<PushEngage>
    private lateinit var notificationManagerCompat: NotificationManagerCompat

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        PELog.resetForTest()
        ShadowLog.clear()
        prefs = PEPrefs(context)
        prefs.siteKey = "weekly_site_key"
        prefs.setIsManuallyUnsubscribed(true) // Keep true to avoid hash-update API path in tests.
        prefs.setIsSubscriberDeleted(false)

        worker = WeeklySyncDataWorker(context, mock(WorkerParameters::class.java))

        backendCdnClient = mock(RestClient.RTApiInterface::class.java)
        restClientStatic = Mockito.mockStatic(RestClient::class.java)
        restClientStatic.`when`<RestClient.RTApiInterface> { RestClient.getBackendCdnClient(context) }
            .thenReturn(backendCdnClient)

        peUtilitiesStatic = Mockito.mockStatic(PEUtilities::class.java)

        notificationManagerCompat = mock(NotificationManagerCompat::class.java)
        notificationManagerCompatStatic = Mockito.mockStatic(NotificationManagerCompat::class.java)
        notificationManagerCompatStatic.`when`<NotificationManagerCompat> { NotificationManagerCompat.from(context) }
            .thenReturn(notificationManagerCompat)

        pushEngageStatic = Mockito.mockStatic(PushEngage::class.java)
    }

    @After
    fun tearDown() {
        pushEngageStatic.close()
        notificationManagerCompatStatic.close()
        peUtilitiesStatic.close()
        restClientStatic.close()
        PELog.resetForTest()
        com.pushengage.pushengage.helper.PEAppId.forgetSyncRejection()
    }

    @Test
    fun callAndroidSync_whenNetworkUnavailable_skipsApiCall() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(false)

        worker.callAndroidSync()

        verify(backendCdnClient, never()).androidSync(Mockito.anyString())
    }

    @Test
    fun callAndroidSync_whenSiteKeyEmpty_skipsApiCall() {
        // Issue #38: a misconfigured install would fire /sites//sync/android forever via
        // this worker because it's scheduled with KEEP and re-fires regardless of init.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        prefs.siteKey = ""

        worker.callAndroidSync()

        verify(backendCdnClient, never()).androidSync(Mockito.anyString())
    }

    @Test
    fun callAndroidSync_whenSiteKeyBlank_skipsApiCall() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        prefs.siteKey = "   "

        worker.callAndroidSync()

        verify(backendCdnClient, never()).androidSync(Mockito.anyString())
    }

    @Test
    fun callAndroidSync_whenStoredSiteKeyIsPlaceholder_skipsApiCall_andReportsPE1002() {
        // An older SDK version persisted placeholders; this worker must not sync them.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        ShadowLog.clear()
        prefs.siteKey = "00000000-0000-0000-0000-000000000000"

        worker.callAndroidSync()

        verify(backendCdnClient, never()).androidSync(Mockito.anyString())
        assertTrue(ShadowLog.getLogs().any {
            it.tag == PELog.TAG && it.msg.startsWith("[PE-1002] App ID \"00000000-0000-0000-0000-000000000000\" looks like a placeholder.")
        })
    }

    @Test
    fun callAndroidSync_whenActiveSite_updatesPreferences() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        Mockito.`when`(notificationManagerCompat.areNotificationsEnabled()).thenReturn(false)

        val response = activeSyncResponse()
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key"))
            .thenReturn(ImmediateCall(response = Response.success(response)))

        worker.callAndroidSync()

        assertEquals("https://backend.example.com/", prefs.backendUrl)
        assertEquals("https://cdn.example.com/", prefs.backendCdnUrl)
        assertEquals("https://analytics.example.com/", prefs.analyticsUrl)
        assertEquals("https://trigger.example.com/", prefs.triggerUrl)
        assertEquals("https://optin.example.com/", prefs.optinUrl)
        assertEquals("https://log.example.com/", prefs.loggerUrl)
        assertEquals(2002L, prefs.siteId)
        assertEquals("sender-123", prefs.projectId)
        assertEquals(1L, prefs.isNotificationDisabled())
        assertEquals(PEConstants.ACTIVE, prefs.siteStatus)
    }

    @Test
    fun callAndroidSync_whenActiveSite_runsFcmConfigValidator() {
        // The weekly sync catches dashboard drift between subscribes — sender_id or
        // project_id rotated incorrectly on the dashboard would otherwise go unnoticed
        // until the next subscribe() call. Listener fires within a week of the drift.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        Mockito.`when`(notificationManagerCompat.areNotificationsEnabled()).thenReturn(false)

        val response = activeSyncResponse()
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key"))
            .thenReturn(ImmediateCall(response = Response.success(response)))

        worker.callAndroidSync()

        pushEngageStatic.verify {
            PushEngage.runConfigValidation("sender-123", "project-xyz")
        }
    }

    @Test
    fun callAndroidSync_whenActiveSite_persistsFirebaseProjectId() {
        // setFirebaseProjectId must run alongside setProjectId so the cached prefs
        // remain accurate for the next subscribe()'s init-time advisory check.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        Mockito.`when`(notificationManagerCompat.areNotificationsEnabled()).thenReturn(false)

        val response = activeSyncResponse()
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key"))
            .thenReturn(ImmediateCall(response = Response.success(response)))

        worker.callAndroidSync()

        assertEquals("project-xyz", prefs.firebaseProjectId)
    }

    @Test
    fun callAndroidSync_whenSiteInactive_marksSubscriberDeleted() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        val inactiveResponse = inactiveSyncResponse()
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key"))
            .thenReturn(ImmediateCall(response = Response.success(inactiveResponse)))

        worker.callAndroidSync()

        assertTrue(prefs.isSubscriberDeleted())
    }

    // ---- 4xx handling and the rejected-App-ID hold (same rules as PushEngage.callAndroidSync) ----

    private fun headlines(code: String) =
        ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.msg.startsWith("[$code]") }

    private fun errorResponse(code: Int, body: String, contentType: String = "application/json"): Response<AndroidSyncResponse> {
        val raw = okhttp3.Response.Builder()
            .request(Request.Builder().url("https://example.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("x")
            .header("Content-Type", contentType)
            .build()
        return Response.error(body.toResponseBody(contentType.toMediaType()), raw)
    }

    private fun syncReturns(response: Response<AndroidSyncResponse>) {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key")).thenReturn(ImmediateCall(response = response))
    }

    @Test
    fun weeklySync404_logsPE2001() {
        syncReturns(errorResponse(404, """{"error_code":1007,"error_message":"Not Found"}"""))

        worker.callAndroidSync()

        val pe2001 = headlines("PE-2001")
        assertEquals(1, pe2001.size)
        assertEquals(Log.ERROR, pe2001[0].type)
        assertTrue(pe2001[0].msg, pe2001[0].msg.startsWith("[PE-2001] App ID \"weekly_site_key\" was not found on PushEngage (HTTP 404)."))
    }

    @Test
    fun weeklySync404_isRemembered_soThisLaunchDoesNotSendTheSyncAgain() {
        // Shared with PushEngage.callAndroidSync through PEHttpError.reportSyncRejection.
        syncReturns(errorResponse(404, """{"error_code":1007,"error_message":"Not Found"}"""))

        worker.callAndroidSync()

        assertTrue(com.pushengage.pushengage.helper.PEAppId.isRejectedBySync("weekly_site_key"))
    }

    @Test
    fun weeklySync_afterARejectionInThisLaunch_sendsNothing() {
        // Review finding: the worker recorded a rejection but never checked it, so it still
        // sent one more sync the server had already rejected.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        com.pushengage.pushengage.helper.PEAppId.recordSyncRejected("weekly_site_key")

        worker.callAndroidSync()

        verify(backendCdnClient, never()).androidSync(org.mockito.ArgumentMatchers.anyString())
    }

    @Test
    fun weeklySync5xx_isNotRememberedAsARejection() {
        syncReturns(errorResponse(503, ""))

        worker.callAndroidSync()

        assertFalse(com.pushengage.pushengage.helper.PEAppId.isRejectedBySync("weekly_site_key"))
    }

    @Test
    fun weeklySync403Json_isNotBlamedOnTheAppId() {
        // PR review finding: a WAF can answer 403 with a JSON body; the API itself never does.
        syncReturns(errorResponse(403, """{"error_code":1010,"error_message":"Forbidden"}"""))

        worker.callAndroidSync()

        assertTrue(headlines("PE-2005").isEmpty())
        assertTrue(ShadowLog.getLogs().none { it.tag == PELog.TAG && it.type == Log.ERROR })
    }

    @Test
    fun weeklySync400Json_logsPE2005WithTheServerMessage() {
        syncReturns(errorResponse(400, """{"error_code":1003,"error_message":"Bad Request"}"""))

        worker.callAndroidSync()

        assertEquals(
            "[PE-2005] PushEngage rejected the sync request for App ID \"weekly_site_key\" (HTTP 400): Bad Request",
            headlines("PE-2005").single().msg.lineSequence().first())
    }

    @Test
    fun weeklySync403Html_isOperational_noError() {
        syncReturns(errorResponse(403, "<!DOCTYPE html><html>Cloudflare</html>", "text/html; charset=UTF-8"))

        worker.callAndroidSync()

        assertTrue(ShadowLog.getLogs().none { it.tag == PELog.TAG && it.type == Log.ERROR })
    }

    @Test
    fun weeklySync5xx_orNetworkFailure_isQuiet() {
        syncReturns(errorResponse(503, ""))
        worker.callAndroidSync()
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key"))
            .thenReturn(ImmediateCall(failure = IOException("offline")))
        worker.callAndroidSync()

        assertTrue(ShadowLog.getLogs().none { it.tag == PELog.TAG && (it.type == Log.ERROR || it.type == Log.WARN) })
    }

    private fun assertOperational() {
        assertTrue(ShadowLog.getLogs().none {
            it.tag == PELog.TAG && (it.type == Log.ERROR || it.type == Log.WARN || it.msg.startsWith("[PE-200"))
        })
    }

    @Test
    fun weeklySync429Json_isTransient_noHoldNoError() {
        syncReturns(errorResponse(429, """{"error_code":429,"error_message":"Too Many Requests"}"""))
        worker.callAndroidSync()
        assertOperational()
    }

    @Test
    fun weeklySync429Html_isTransient_noHoldNoError() {
        syncReturns(errorResponse(429, "<html>Too Many Requests</html>", "text/html"))
        worker.callAndroidSync()
        assertOperational()
    }

    @Test
    fun weeklySync408_isTransient_noHoldNoError() {
        syncReturns(errorResponse(408, ""))
        worker.callAndroidSync()
        assertOperational()
    }

    @Test
    fun weeklySync403PlainText_isNotAnApiResponse_noError() {
        // Cloudflare's block for a client without `Accept: text/html`: never the App ID's fault.
        syncReturns(errorResponse(403, "error code: 1020", "text/plain; charset=UTF-8"))
        worker.callAndroidSync()
        assertOperational()
    }

    @Test
    fun doWork_whenTheSyncThrows_returnsFailure_andWarnsOnce() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        Mockito.`when`(backendCdnClient.androidSync("weekly_site_key")).thenThrow(RuntimeException("boom"))

        assertEquals(androidx.work.ListenableWorker.Result.failure(), worker.doWork())
        assertEquals(androidx.work.ListenableWorker.Result.failure(), worker.doWork())

        val warnings = ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.type == Log.WARN }
        assertEquals(warnings.map { it.msg }.toString(), 1, warnings.count { it.msg.startsWith("[WORKER] Weekly sync failed") })
    }

    @Test
    fun weeklySync404Html_isANonApiErrorPage_noHoldNoError() {
        syncReturns(errorResponse(404, "<html>Sign in to Wi-Fi</html>", "text/html; charset=UTF-8"))
        worker.callAndroidSync()
        assertOperational()
    }

    @Test
    fun weeklySync_inactiveSite_logsPE2002() {
        syncReturns(Response.success(inactiveSyncResponse()))

        worker.callAndroidSync()

        assertTrue(prefs.isSubscriberDeleted())
        assertTrue(headlines("PE-2002").single().msg.startsWith("[PE-2002] Site \"weekly_site_key\" is \"inactive\""))
    }

    @Test
    fun weeklySync_emptySiteKey_reportsPE1001() {
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        prefs.siteKey = ""

        worker.callAndroidSync()

        assertEquals(1, headlines("PE-1001").size)
    }

    // ---- Emulator findings 2026-10-28 ----

    @Test
    fun weeklySync_whilePlaceholderWasRejectedByBuildInThisProcess_doesNotReportPE1001() {
        // build("YOUR_APP_ID") printed PE-1002 and stored nothing; "missing" would contradict it.
        peUtilitiesStatic.`when`<Boolean> { PEUtilities.checkNetworkConnection(context) }.thenReturn(true)
        prefs.siteKey = ""
        com.pushengage.pushengage.helper.PEAppId.recordBuildVerdict("YOUR_APP_ID")
        try {
            worker.callAndroidSync()
        } finally {
            com.pushengage.pushengage.helper.PEAppId.recordBuildVerdict(null)
        }

        verify(backendCdnClient, never()).androidSync(Mockito.anyString())
        assertTrue(headlines("PE-1001").isEmpty())
    }

    private fun activeSyncResponse(): AndroidSyncResponse {
        val response = AndroidSyncResponse()
        val api = response.Api(
            "https://backend.example.com/",
            "https://cdn.example.com/",
            "https://analytics.example.com/",
            "https://trigger.example.com/",
            "https://optin.example.com/",
            "https://log.example.com/"
        )
        val data = response.Data(
            2002L,
            PEConstants.ACTIVE,
            "Site Name",
            "site-subdomain",
            0L,
            0L,
            "sender-123",
            false,
            api,
            false
        )
        data.setFirebaseProjectId("project-xyz")
        response.data = data
        response.errorCode = 0L
        return response
    }

    private fun inactiveSyncResponse(): AndroidSyncResponse {
        val response = AndroidSyncResponse()
        val api = response.Api("", "", "", "", "", "")
        val data = response.Data(
            2002L,
            "inactive",
            "Site Name",
            "site-subdomain",
            0L,
            0L,
            "sender-123",
            false,
            api,
            false
        )
        response.data = data
        response.errorCode = 0L
        return response
    }

    private class ImmediateCall<T>(
        private val response: Response<T>? = null,
        private val failure: Throwable? = null
    ) : Call<T> {
        private var canceled = false

        override fun clone(): Call<T> = ImmediateCall(response, failure)

        override fun execute(): Response<T> {
            if (failure != null) throw IOException(failure)
            return response ?: throw IllegalStateException("No response configured")
        }

        override fun enqueue(callback: Callback<T>) {
            if (failure != null) {
                callback.onFailure(this, failure)
            } else if (response != null) {
                callback.onResponse(this, response)
            } else {
                callback.onFailure(this, IllegalStateException("No response configured"))
            }
        }

        override fun isExecuted(): Boolean = false

        override fun cancel() {
            canceled = true
        }

        override fun isCanceled(): Boolean = canceled

        override fun request(): Request = Request.Builder().url("https://example.com").build()

        override fun timeout(): Timeout = Timeout.NONE
    }
}
