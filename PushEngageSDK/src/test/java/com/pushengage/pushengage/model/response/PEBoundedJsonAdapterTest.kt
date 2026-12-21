package com.pushengage.pushengage.model.response

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for audit finding C3: Object-typed `data` fields were parsed by Gson's
 * recursive ObjectTypeAdapter, so a deeply nested server response threw StackOverflowError
 * on the OkHttp thread and crashed the host app (reproduced on an API 34 emulator from the
 * launch-time subscriber-details call).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEBoundedJsonAdapterTest {

    private val lenientGson = GsonBuilder().setLenient().create()

    private fun nested(depth: Int) = "{\"error_code\":0,\"data\":" + "[".repeat(depth) + "]".repeat(depth) + "}"

    /** Runs [block] on a small stack, so any per-level recursion would overflow. */
    private fun onSmallStack(block: () -> Unit): Throwable? {
        val error = AtomicReference<Throwable?>()
        val t = Thread(null, { try { block() } catch (e: Throwable) { error.set(e) } }, "c3-small-stack", 256L * 1024L)
        t.start(); t.join(30_000)
        return error.get()
    }

    @Test
    fun deeplyNestedData_failsWithParseError_notStackOverflow() {
        for (cls in listOf(NetworkResponse::class.java, FetchResponse::class.java)) {
            val e = onSmallStack { lenientGson.fromJson(nested(100_000), cls) }
            assertTrue("${cls.simpleName}: expected JsonParseException, got $e", e is JsonParseException)
        }
    }

    @Test
    fun nestingLimitBoundary() {
        val ok = lenientGson.fromJson(nested(PEBoundedJsonAdapter.MAX_DEPTH), NetworkResponse::class.java)
        assertTrue(ok.data is ArrayList<*>)
        val e = runCatching { lenientGson.fromJson(nested(PEBoundedJsonAdapter.MAX_DEPTH + 1), NetworkResponse::class.java) }
        assertTrue(e.exceptionOrNull() is JsonParseException)
    }

    @Test
    fun realisticData_matchesGsonsOwnObjectParsing() {
        val data = "{\"segments\":[\"vip\",\"beta\"],\"attributes\":{\"plan\":\"pro\",\"visits\":12,\"opt_in\":true," +
            "\"meta\":{\"tags\":[1,2.5,null],\"empty\":{}}},\"city\":\"Pune\",\"has_unsubscribed\":0,\"none\":null}"
        val parsed = lenientGson.fromJson("{\"error_code\":0,\"data\":$data}", NetworkResponse::class.java).data
        val reference = Gson().fromJson(data, Any::class.java)
        assertEquals(reference, parsed)
        assertEquals(reference.javaClass, parsed.javaClass)
    }

    @Test
    fun scalarAndNullData() {
        assertEquals("text", lenientGson.fromJson("{\"data\":\"text\"}", NetworkResponse::class.java).data)
        assertEquals(3.0, lenientGson.fromJson("{\"data\":3}", NetworkResponse::class.java).data)
        assertNull(lenientGson.fromJson("{\"data\":null}", NetworkResponse::class.java).data)
        assertNull(lenientGson.fromJson("{}", NetworkResponse::class.java).data)
    }

    @Test
    fun fetchResponse_roundTripsIntoPayload_likePEServiceHandler() {
        val body = "{\"error_code\":0,\"data\":{\"t\":\"Title\",\"b\":\"Body\",\"tag\":\"dummy_tag\",\"pb\":\"x\"}}"
        val fetch = lenientGson.fromJson(body, FetchResponse::class.java)
        val payload = Gson().fromJson(Gson().toJson(fetch.data), FCMPayloadModel::class.java)
        assertEquals("Title", payload.title)
        assertEquals("dummy_tag", payload.tag)
    }

    @Test
    fun sdkClient_deeplyNestedResponse_surfacesParseError() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(nested(100_000)))
        server.start()
        try {
            PEPrefs(context).setAnalyticsUrl(server.url("/").toString())
            val e = onSmallStack {
                RestClient.getAnalyticsClient(context, null)
                    .notificationView("h", "t", "android", "mobile", "1.0.1", "UTC").execute()
            }
            assertTrue("expected a parse error through the real SDK client, got $e", e is JsonParseException)
        } finally {
            server.shutdown()
        }
    }
}
