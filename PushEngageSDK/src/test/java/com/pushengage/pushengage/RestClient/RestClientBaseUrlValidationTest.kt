package com.pushengage.pushengage.RestClient

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for audit finding C4: a malformed server-supplied base URL persisted to prefs
 * (non-https scheme, or missing trailing slash) made Retrofit.Builder.baseUrl throw when any
 * later client was built, crashing the host app and leaving the SDK unable to repair itself.
 * getBaseUrl now validates the persisted value and falls back to the environment default.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestClientBaseUrlValidationTest {

    private lateinit var context: Context
    private lateinit var prefs: PEPrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = PEPrefs(context)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Builds a client and makes a call on a worker thread; returns anything that escapes. */
    private fun buildAndCall(): Throwable? {
        val error = AtomicReference<Throwable?>()
        val t = Thread {
            try {
                // Build the client (this is where baseUrl() used to throw) and issue a call.
                // A real network failure surfaces through onFailure, not as a thrown exception.
                RestClient.getBackendClient(context)
                    .updateSubscriberStatus(UpdateSubscriberStatusRequest(1L, "h", 1L, false))
                    .execute()
            } catch (e: java.io.IOException) {
                // expected when the fallback host is unreachable in the test env — not the crash
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        t.start(); t.join(15_000)
        return error.get()
    }

    @Test
    fun malformedScheme_doesNotThrow_fallsBackToDefault() {
        prefs.setBackendUrl("ftp://10.0.2.2/no-slash")
        assertNull("a bad persisted URL must not throw when the client is built", buildAndCall())
    }

    @Test
    fun missingTrailingSlash_doesNotThrow() {
        prefs.setBackendUrl("https://10.0.2.2/no-slash")
        assertNull(buildAndCall())
    }

    @Test
    fun emptyPersisted_usesDefaultHost_noThrow() {
        assertNull(buildAndCall())
    }

    @Test
    fun validPersistedHttpsUrl_isUsedForRequests() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.start()
        try {
            prefs.setBackendUrl(server.url("/").toString())
            val err = buildAndCall()
            assertNull(err)
            val recorded = server.takeRequest(10, TimeUnit.SECONDS)
            assertTrue("the valid persisted URL should be used", recorded != null)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun queryAfterAPathWithoutSlash_doesNotThrow_andTheServersHostIsUsed() {
        // PR review finding: "<base>?x" passed the old check and then made baseUrl throw on
        // every launch. It must neither crash nor be dropped for the default host.
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.start()
        try {
            prefs.setBackendUrl(server.url("/base").toString() + "?x")
            assertNull(buildAndCall())
            val recorded = server.takeRequest(10, TimeUnit.SECONDS)
            assertTrue("the server-supplied host should be used", recorded != null)
            assertTrue("path should sit under the base path", recorded!!.path!!.startsWith("/base/"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fragmentAfterAPathWithoutSlash_doesNotThrow() {
        prefs.setBackendUrl("https://10.0.2.2/no-slash#frag")
        assertNull(buildAndCall())
    }

    @Test
    fun missingTrailingSlashHttpsUrl_isNormalizedAndUsed() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.start()
        try {
            // server.url("/base") has no trailing slash; safeBaseUrl should append one.
            prefs.setBackendUrl(server.url("/base").toString())
            val err = buildAndCall()
            assertNull(err)
            val recorded = server.takeRequest(10, TimeUnit.SECONDS)
            assertTrue(recorded != null)
            assertTrue("path should sit under the normalized base", recorded!!.path!!.startsWith("/base/"))
        } finally {
            server.shutdown()
        }
    }
}
