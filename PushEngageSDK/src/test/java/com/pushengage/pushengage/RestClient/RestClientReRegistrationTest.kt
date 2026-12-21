package com.pushengage.pushengage.RestClient

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for audit finding C2: a 404 from the BASE host triggered a synchronous
 * subscriber/add through a client with the same interceptor, so a 404 on subscriber/add
 * recursed until the OkHttp thread's stack overflowed and the host process died
 * (reproduced on an API 34 emulator: 235 nested subscriber/add, native SIGSEGV).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestClientReRegistrationTest {

    private lateinit var context: Context
    private lateinit var prefs: PEPrefs
    private lateinit var server: MockWebServer
    private val paths = Collections.synchronizedList(mutableListOf<String>())

    /** Response chooser, keyed by the request path; set per test. */
    private var respond: (String) -> MockResponse = { MockResponse().setResponseCode(404).setBody("{}") }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.requestUrl?.encodedPath ?: "?"
                paths.add(p)
                return respond(p)
            }
        }
        server.start()
        prefs = PEPrefs(context)
        prefs.setBackendUrl(server.url("/").toString())
        prefs.setHash("old_hash")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun statusRequest() = UpdateSubscriberStatusRequest(1L, "old_hash", 1L, false)

    /** Runs the call on a deliberately small stack so a recursion would overflow quickly. */
    private fun executeOnSmallStack(): Pair<Int?, Throwable?> {
        val code = AtomicReference<Int?>()
        val error = AtomicReference<Throwable?>()
        val t = Thread(null, {
            try {
                code.set(RestClient.getBackendClient(context).updateSubscriberStatus(statusRequest()).execute().code())
            } catch (e: Throwable) {
                error.set(e)
            }
        }, "c2-small-stack", 256L * 1024L)
        t.start()
        t.join(30_000)
        return code.get() to error.get()
    }

    @Test
    fun everyRequest404_reRegistersOnce_andReturnsOriginal404() {
        val (code, error) = executeOnSmallStack()
        assertNull("nothing may escape the call: $error", error)
        assertEquals(404, code)
        assertEquals("exactly one re-registration attempt: $paths", 1, paths.count { it.endsWith("subscriber/add") })
        assertEquals("old_hash", prefs.hash)
    }

    @Test
    fun reRegistrationSucceeds_replaysOriginalWithNewHash() {
        respond = { p ->
            when {
                p.endsWith("subscriber/add") ->
                    MockResponse().setResponseCode(200).setBody("{\"data\":{\"subscriber_hash\":\"new_hash\"}}")
                paths.count { !it.endsWith("subscriber/add") } == 1 -> MockResponse().setResponseCode(404).setBody("{}")
                else -> MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        val (code, error) = executeOnSmallStack()
        assertNull(error)
        assertEquals(200, code)
        assertEquals("new_hash", prefs.hash)
        assertEquals(3, paths.size)
    }

    @Test
    fun manuallyUnsubscribed_404_doesNotReRegister() {
        prefs.setIsManuallyUnsubscribed(true)
        val (code, error) = executeOnSmallStack()
        assertNull(error)
        assertEquals(404, code)
        assertEquals("no re-registration for a user who unsubscribed: $paths", 0, paths.count { it.endsWith("subscriber/add") })
    }
}
