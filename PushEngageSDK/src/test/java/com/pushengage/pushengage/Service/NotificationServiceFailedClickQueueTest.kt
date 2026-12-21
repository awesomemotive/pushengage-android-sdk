package com.pushengage.pushengage.Service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Database.ClickRequestEntity
import com.pushengage.pushengage.Database.PERoomDatabase
import com.pushengage.pushengage.Receiver.NetworkChangeReceiver
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.model.request.ErrorLogRequest
import com.pushengage.pushengage.model.response.NetworkResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.MockedConstruction
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.IOException
import java.net.UnknownHostException
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.TimeUnit

/**
 * QA #61: a click was queued for replay only when the device looked offline at the moment of
 * the tap. On a network that looks connected but fails (DNS failure, captive portal, 5xx) the
 * click was retried once after [PEConstants.RETRY_DELAY] and then dropped, leaving only an
 * error log. These tests pin the fix: a click that still fails after the retry with a failure
 * that may succeed later is queued exactly once for NetworkChangeReceiver to replay; a delivered
 * click and a click the API rejected for good are never queued.
 *
 * The retry Timer is intercepted (mockConstruction) and its task run straight away, so the
 * tests exercise the real first attempt, retry scheduling and retry without waiting 60 s.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationServiceFailedClickQueueTest {

    private lateinit var context: Context
    private lateinit var sharedDatabase: PERoomDatabase
    private lateinit var analyticsClient: RestClient.RTApiInterface
    private lateinit var logClient: RestClient.RTApiInterface

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        PEPrefs(context).hash = "test_hash"
        // The suite shares one Room instance per JVM (see NotificationServiceClickTrackingTest):
        // clear the table, never close or replace the instance.
        sharedDatabase = PERoomDatabase.getDatabase(context)
        clearClickRequests()
        analyticsClient = Mockito.mock(RestClient.RTApiInterface::class.java)
        logClient = Mockito.mock(RestClient.RTApiInterface::class.java)
        Mockito.`when`(logClient.logs(Mockito.any())).thenReturn(ImmediateCall(Response.success("{}".toResponseBody(null))))
        setNetworkConnected(true)
    }

    @After
    fun tearDown() {
        clearClickRequests()
    }

    // ---- connected but failing: queued once the retry has also failed ----

    @Test
    fun connectedButNetworkFailing_queuesClickAfterTheRetryFails() {
        val outcome = tapAndRetry(
            first = ImmediateCall(failure = UnknownHostException("Unable to resolve host")),
            retry = ImmediateCall(failure = UnknownHostException("Unable to resolve host"))
        )

        assertTrue("the first failure must schedule the retry, not queue", outcome.rowsBeforeRetry.isEmpty())
        val rows = awaitQueuedRows()
        assertEquals("the click must be queued exactly once", 1, rows.size)
        assertEquals("test_tag", rows[0].tag)
        assertEquals("action1", rows[0].action)
        assertEquals("test_hash", rows[0].deviceHash)
        assertEquals(PEConstants.ANDROID, rows[0].deviceType)
        awaitCondition("service did not stop itself after queuing the click") { shadowOf(outcome.service).isStoppedBySelf }
        assertErrorLogSent()
    }

    @Test
    fun serverErrorAfterTheRetry_queuesClick() {
        val outcome = tapAndRetry(
            first = ImmediateCall(Response.error(503, jsonBody("{\"error_message\":\"unavailable\"}"))),
            retry = ImmediateCall(Response.error(500, jsonBody("{\"error_message\":\"oops\"}")))
        )

        assertTrue("the first failure must schedule the retry, not queue", outcome.rowsBeforeRetry.isEmpty())
        val rows = awaitQueuedRows()
        assertEquals(1, rows.size)
        assertEquals("test_tag", rows[0].tag)
        assertErrorLogSent()
    }

    @Test
    fun transient4xxAfterTheRetry_queuesClick() {
        tapAndRetry(
            first = ImmediateCall(Response.error(429, jsonBody("{\"error_message\":\"slow down\"}"))),
            retry = ImmediateCall(Response.error(429, jsonBody("{\"error_message\":\"slow down\"}")))
        )

        assertEquals("a 429 may succeed later, so the click must be queued", 1, awaitQueuedRows().size)
    }

    @Test
    fun captivePortal4xxAfterTheRetry_queuesClick() {
        // A sign-in page or WAF block never reached the API, so it says nothing about the click.
        tapAndRetry(
            first = ImmediateCall(Response.error(400, htmlBody("<html>Sign in to Wi-Fi</html>"))),
            retry = ImmediateCall(Response.error(400, htmlBody("<html>Sign in to Wi-Fi</html>")))
        )

        assertEquals(1, awaitQueuedRows().size)
    }

    // ---- never queued: delivered, or rejected by the API for good ----

    @Test
    fun successOnTheRetry_doesNotQueue() {
        val outcome = tapAndRetry(
            first = ImmediateCall(failure = UnknownHostException("Unable to resolve host")),
            retry = ImmediateCall(Response.success(NetworkResponse()))
        )

        assertTrue(shadowOf(outcome.service).isStoppedBySelf)
        assertNothingQueued()
        Mockito.verify(logClient, Mockito.never()).logs(Mockito.any())
    }

    @Test
    fun successOnTheFirstAttempt_schedulesNoRetryAndDoesNotQueue() {
        val timers = Mockito.mockConstruction(Timer::class.java)
        try {
            withMockedClients(ImmediateCall(Response.success(NetworkResponse()))) {
                val service = startService()
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
            assertTrue("a delivered click must not be retried", timers.constructed().isEmpty())
        } finally {
            timers.close()
        }
        assertNothingQueued()
    }

    @Test
    fun permanentApi4xxAfterTheRetry_doesNotQueue() {
        val outcome = tapAndRetry(
            first = ImmediateCall(Response.error(400, jsonBody("{\"error_message\":\"ValidationError\"}"))),
            retry = ImmediateCall(Response.error(400, jsonBody("{\"error_message\":\"ValidationError\"}")))
        )

        // The rejected path stops the service synchronously, without a queue thread.
        assertTrue(shadowOf(outcome.service).isStoppedBySelf)
        assertNothingQueued()
        assertErrorLogSent()
    }

    // ---- end to end: the queued click is replayed exactly once ----

    @Test
    fun clickQueuedAfterAFailedRetry_isSentExactlyOnceByTheReplay() {
        tapAndRetry(
            first = ImmediateCall(failure = UnknownHostException("Unable to resolve host")),
            retry = ImmediateCall(failure = UnknownHostException("Unable to resolve host"))
        )
        assertEquals(1, awaitQueuedRows().size)

        val server = MockWebServer()
        server.start()
        try {
            val prefs = PEPrefs(context)
            prefs.environment = PEConstants.PROD
            prefs.analyticsUrl = server.url("/").toString()
            prefs.loggerUrl = server.url("/").toString()
            prefs.siteKey = "site_key"
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}").setBodyDelay(500, TimeUnit.MILLISECONDS))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            // A burst of connectivity broadcasts, as Android 14 delivers them.
            val receiver = NetworkChangeReceiver()
            receiver.onReceive(context, Intent("android.net.conn.CONNECTIVITY_CHANGE"))
            receiver.onReceive(context, Intent("android.net.conn.CONNECTIVITY_CHANGE"))

            awaitCondition("queued click was never replayed and deleted", timeoutMs = 10_000) { queuedRows().isEmpty() }
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertTrue("replay did not send the queued click: ${request?.path}", request?.path?.contains("tag=test_tag") == true)
            Thread.sleep(1000) // let any second pass finish before counting
            assertEquals("the queued click must be sent exactly once", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // ---- helpers ----

    private class Outcome(val service: NotificationService, val rowsBeforeRetry: List<ClickRequestEntity>)

    /**
     * Taps a notification on a connected network: [first] answers the immediate attempt, the
     * scheduled retry task is then run at once and [retry] answers it.
     */
    private fun tapAndRetry(first: Call<NetworkResponse>, retry: Call<NetworkResponse>): Outcome {
        val timers: MockedConstruction<Timer> = Mockito.mockConstruction(Timer::class.java)
        try {
            return withMockedClients(first, retry) {
                val service = startService()
                assertEquals("the first failure must schedule exactly one retry", 1, timers.constructed().size)
                val task = ArgumentCaptor.forClass(TimerTask::class.java)
                Mockito.verify(timers.constructed()[0]).schedule(task.capture(), Mockito.eq(PEConstants.RETRY_DELAY.toLong()))
                val rowsBeforeRetry = queuedRows()
                task.value.run()
                assertEquals("the retry must not schedule another retry", 1, timers.constructed().size)
                Outcome(service, rowsBeforeRetry)
            }
        } finally {
            timers.close()
        }
    }

    private fun <T> withMockedClients(vararg calls: Call<NetworkResponse>, block: () -> T): T {
        Mockito.`when`(
            analyticsClient.notificationClick(
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(),
                Mockito.any(), Mockito.any(), Mockito.any()
            )
        ).thenReturn(calls[0], *calls.drop(1).toTypedArray())
        Mockito.mockStatic(RestClient::class.java).use { restClient ->
            restClient.`when`<RestClient.RTApiInterface> {
                RestClient.getAnalyticsClient(Mockito.any(), Mockito.anyMap<String, String>())
            }.thenReturn(analyticsClient)
            restClient.`when`<RestClient.RTApiInterface> { RestClient.getLogClient(Mockito.any()) }.thenReturn(logClient)
            return block()
        }
    }

    private fun startService(): NotificationService {
        val service = Robolectric.setupService(NotificationService::class.java)
        val intent = Intent()
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)
        intent.putExtra(PEConstants.ACTION_EXTRA, "action1")
        service.onStartCommand(intent, 0, 1)
        return service
    }

    private fun jsonBody(json: String): ResponseBody =
        json.toResponseBody("application/json; charset=utf-8".toMediaType())

    private fun htmlBody(html: String): ResponseBody = html.toResponseBody("text/html".toMediaType())

    private fun assertErrorLogSent() {
        val log = ArgumentCaptor.forClass(ErrorLogRequest::class.java)
        Mockito.verify(logClient, Mockito.times(1)).logs(log.capture())
        assertEquals(PEConstants.CLICK_COUNT_TRACKING_FAILED, log.value.name)
    }

    private fun queuedRows(): List<ClickRequestEntity> = sharedDatabase.daoInterface().getAllClick()

    /** Waits for the service's insert thread to write a row, then a little longer to catch a second one. */
    private fun awaitQueuedRows(timeoutMs: Long = 10_000): List<ClickRequestEntity> {
        awaitCondition("no click was queued within ${timeoutMs}ms", timeoutMs) { queuedRows().isNotEmpty() }
        Thread.sleep(300)
        return queuedRows()
    }

    private fun assertNothingQueued() {
        Thread.sleep(500) // a queue write runs on its own thread: give it time to show up
        assertTrue("the click must not be queued: ${queuedRows()}", queuedRows().isEmpty())
    }

    private fun awaitCondition(message: String, timeoutMs: Long = 5000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) fail(message)
            Thread.sleep(25)
        }
    }

    private fun clearClickRequests() {
        sharedDatabase.openHelper.writableDatabase.execSQL("DELETE FROM ClickRequest")
    }

    private fun setNetworkConnected(connected: Boolean) {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowConnectivityManager = shadowOf(connectivityManager)
        val networkInfo = ShadowNetworkInfo.newInstance(
            null,
            ConnectivityManager.TYPE_WIFI,
            0,
            connected,
            if (connected) NetworkInfo.State.CONNECTED else NetworkInfo.State.DISCONNECTED
        )
        shadowConnectivityManager.setActiveNetworkInfo(networkInfo)
        shadowConnectivityManager.setNetworkInfo(ConnectivityManager.TYPE_WIFI, networkInfo)
        shadowConnectivityManager.setNetworkInfo(ConnectivityManager.TYPE_MOBILE, networkInfo)
    }

    /** Answers enqueue() on the calling thread, so the service's callbacks run inside the test. */
    private class ImmediateCall<T>(
        private val response: Response<T>? = null,
        private val failure: Throwable? = null
    ) : Call<T> {
        override fun clone(): Call<T> = ImmediateCall(response, failure)
        override fun execute(): Response<T> {
            if (failure != null) throw IOException(failure)
            return response ?: throw IllegalStateException("No response configured")
        }
        override fun enqueue(callback: Callback<T>) {
            if (failure != null) callback.onFailure(this, failure) else callback.onResponse(this, response!!)
        }
        override fun isExecuted(): Boolean = false
        override fun cancel() {}
        override fun isCanceled(): Boolean = false
        override fun request(): Request = Request.Builder().url("https://example.com").build()
        override fun timeout(): Timeout = Timeout.NONE
    }
}
