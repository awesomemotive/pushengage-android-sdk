package com.pushengage.pushengage.helper

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEHttpErrorTest {

    private fun error(code: Int, body: ResponseBody, contentTypeHeader: String? = null): Response<Any> {
        val raw = okhttp3.Response.Builder()
            .request(Request.Builder().url("https://example.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("x")
            .apply { if (contentTypeHeader != null) header("Content-Type", contentTypeHeader) }
            .build()
        return Response.error(body, raw)
    }

    private val json = "application/json".toMediaType()

    @Test
    fun nonApiResponse_isAny4xxThatIsNotTheApisJson() {
        val html = "<html>blocked</html>"
        assertTrue(PEHttpError.isNonApiResponse(error(403, html.toResponseBody(null), "text/html; charset=UTF-8")))
        assertTrue(PEHttpError.isNonApiResponse(error(403, html.toResponseBody(null), " Text/HTML")))
        // Falls back to the body's media type when the header is absent.
        assertTrue(PEHttpError.isNonApiResponse(error(403, html.toResponseBody("text/html".toMediaType()))))
        // Any 4xx, not only 403: a captive portal or proxy answers with its own codes.
        assertTrue(PEHttpError.isNonApiResponse(error(404, html.toResponseBody(null), "text/html")))
        assertTrue(PEHttpError.isNonApiResponse(error(400, html.toResponseBody("text/html".toMediaType()))))
        assertTrue(PEHttpError.isNonApiResponse(error(429, html.toResponseBody(null), "text/html")))
        // Cloudflare's block for a client without `Accept: text/html` (OkHttp): plain text.
        assertTrue(PEHttpError.isNonApiResponse(error(403, "error code: 1020".toResponseBody(null), "text/plain; charset=UTF-8")))
        // No Content-Type at all: only a JSON object body is the API's.
        assertTrue(PEHttpError.isNonApiResponse(error(404, "  <!DOCTYPE html><html></html>".toResponseBody(null))))
        assertTrue(PEHttpError.isNonApiResponse(error(404, "not found".toResponseBody(null))))
        assertTrue(PEHttpError.isNonApiResponse(error(403, "".toResponseBody(null))))
        assertFalse(PEHttpError.isNonApiResponse(error(404, """ {"error_code":1007}""".toResponseBody(null))))
        assertFalse(PEHttpError.isNonApiResponse(error(403, "{}".toResponseBody(json), "application/json")))
        assertFalse(PEHttpError.isNonApiResponse(error(404, "{}".toResponseBody(null), "Application/JSON; charset=utf-8")))
        // A declared JSON type wins over the body.
        assertFalse(PEHttpError.isNonApiResponse(error(400, "<html>".toResponseBody(json), "application/json")))
        // Only 4xx: a 5xx is retried anyway.
        assertFalse(PEHttpError.isNonApiResponse(error(502, html.toResponseBody(null), "text/html")))
    }

    @Test
    fun nonApiResponse_xhtmlContentType_isNotTheApi() {
        val xhtml = "<?xml version=\"1.0\"?><html xmlns=\"http://www.w3.org/1999/xhtml\">blocked</html>"
        assertTrue(PEHttpError.isNonApiResponse(error(403, xhtml.toResponseBody(null), "application/xhtml+xml; charset=utf-8")))
        assertTrue(PEHttpError.isNonApiResponse(error(403, xhtml.toResponseBody("application/xhtml+xml".toMediaType()))))
        assertFalse(PEHttpError.isConfigurationError(error(403, xhtml.toResponseBody(null), "application/xhtml+xml")))
    }

    @Test
    fun nonApiResponse_leadingUtf8Bom_isStrippedBeforeSniffing() {
        assertTrue(PEHttpError.isNonApiResponse(error(404, "\uFEFF<!DOCTYPE html><html></html>".toResponseBody(null))))
        assertFalse(PEHttpError.isNonApiResponse(error(404, "\uFEFF{\"error_code\":1007}".toResponseBody(null))))
        assertFalse(PEHttpError.isNonApiResponse(error(404, "\uFEFF  {\"error_code\":1007}".toResponseBody(null))))
    }

    @Test
    fun productionUnknownAppId404_isAConfigurationError() {
        // GET https://dexter-cdn.pushengage.com/p/v1/sites/<unknown>/sync/android, observed 2026-10-27.
        val body = """{"error_code":1007,"data":{},"error_message":"Not Found","error":{"message":"Not Found","code":1007}}"""
        val response = error(404, body.toResponseBody("application/json; charset=utf-8".toMediaType()),
            "application/json; charset=utf-8")
        assertFalse(PEHttpError.isNonApiResponse(response))
        assertTrue(PEHttpError.isConfigurationError(response))
        assertEquals("Not Found", PEHttpError.serverMessage(response))
    }

    @Test
    fun configurationError_isA4xxFromTheApi_thatIsNotTransient() {
        assertTrue(PEHttpError.isConfigurationError(error(400, "{}".toResponseBody(json))))
        assertTrue(PEHttpError.isConfigurationError(
            error(404, """{"error_code":1007}""".toResponseBody(json), "application/json")))
        assertTrue(PEHttpError.isConfigurationError(error(400, """{"error_code":1}""".toResponseBody(null))))
        // The API never answers 401/403 (no auth on its public routes): a JSON 403 is a WAF's.
        assertFalse(PEHttpError.isConfigurationError(error(403, "{}".toResponseBody(json), "application/json")))
        assertFalse(PEHttpError.isConfigurationError(
            error(401, """{"message":"Unauthorized"}""".toResponseBody(json), "application/json")))
        // Not the API's JSON: a plain-text WAF block or an HTML page says nothing about the App ID.
        assertFalse(PEHttpError.isConfigurationError(error(400, "line one".toResponseBody(null))))
        assertFalse(PEHttpError.isConfigurationError(error(403, "error code: 1020".toResponseBody(null), "text/plain")))
        assertFalse(PEHttpError.isConfigurationError(error(403, "<html/>".toResponseBody(null), "text/html")))
        assertFalse(PEHttpError.isConfigurationError(error(404, "<html/>".toResponseBody(null), "text/html")))
        assertFalse(PEHttpError.isConfigurationError(error(500, "{}".toResponseBody(json))))
        assertFalse(PEHttpError.isConfigurationError(error(503, "".toResponseBody(null))))
    }

    @Test
    fun configurationError_isNeverATransient4xx() {
        assertEquals(setOf(401, 403, 407, 408, 425, 429), PEHttpError.TRANSIENT_4XX)
        for (code in PEHttpError.TRANSIENT_4XX) {
            assertFalse("$code json", PEHttpError.isConfigurationError(
                error(code, """{"error_code":1}""".toResponseBody(json), "application/json")))
            assertFalse("$code empty", PEHttpError.isConfigurationError(error(code, "".toResponseBody(null))))
        }
    }

    @Test
    fun describe_namesTheCode_andWhyItIsOperational() {
        assertEquals("HTTP 503", PEHttpError.describe(error(503, "".toResponseBody(null))))
        assertEquals("HTTP 429 (transient)", PEHttpError.describe(error(429, "{}".toResponseBody(json), "application/json")))
        assertEquals("HTTP 404 (not a PushEngage API response)",
            PEHttpError.describe(error(404, "<html/>".toResponseBody(null), "text/html")))
        assertEquals("HTTP 403 (not a PushEngage API response)",
            PEHttpError.describe(error(403, "error code: 1020".toResponseBody(null), "text/plain")))
        // The API never answers 401/403, so even a JSON one came from a hop in front of it.
        assertEquals("HTTP 403 (not a PushEngage API response)",
            PEHttpError.describe(error(403, "{}".toResponseBody(json), "application/json")))
        assertEquals("HTTP 400", PEHttpError.describe(error(400, "{}".toResponseBody(json), "application/json")))
    }

    @Test
    fun snippet_isCapped_andLeavesTheBodyReadable() {
        val text = "a".repeat(500)
        val r = error(400, text.toResponseBody(json))
        val snippet = PEHttpError.errorBodySnippet(r)
        assertEquals("a".repeat(PEHttpError.MAX_SNIPPET_CHARS) + "…", snippet)
        // Peeked, not consumed.
        assertEquals(text, r.errorBody()!!.string())
    }

    @Test
    fun snippet_shortBody_isReturnedAsIs() {
        assertEquals("""{"error_code":1007}""",
            PEHttpError.errorBodySnippet(error(404, """{"error_code":1007}""".toResponseBody(json))))
        assertEquals("", PEHttpError.errorBodySnippet(error(404, "".toResponseBody(json))))
    }

    @Test
    fun snippet_neverThrows() {
        val throwing = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1
            override fun source(): BufferedSource = throw IllegalStateException("closed")
        }
        assertEquals("", PEHttpError.errorBodySnippet(error(400, throwing)))
        assertEquals("", PEHttpError.serverMessage(error(400, throwing)))
        // Unreadable: not blamed on the App ID.
        assertTrue(PEHttpError.isNonApiResponse(error(403, throwing)))
        assertFalse(PEHttpError.isConfigurationError(error(403, throwing)))
    }

    @Test
    fun serverMessage_prefersErrorMessage_thenFallsBackToSnippet() {
        assertEquals("\"device_token\" is required", PEHttpError.serverMessage(
            error(400, """{"error_code":1,"error_message":"\"device_token\" is required"}""".toResponseBody(json))))
        assertEquals("bad site", PEHttpError.serverMessage(error(400, """{"message":"bad site"}""".toResponseBody(json))))
        assertEquals("""{"error_code":1}""", PEHttpError.serverMessage(error(400, """{"error_code":1}""".toResponseBody(json))))
        assertEquals("not json", PEHttpError.serverMessage(error(400, "not json".toResponseBody(null))))
    }

    /** The backend's real answer to a failed Joi validation on subscriber/add (dexter json-view). */
    private val joiValidationBody = """{"error_code":1003,"data":{},"error_message":"ValidationError",""" +
        """"error":{"message":"ValidationError","code":1003,""" +
        """"details":[{"message":"\"device_token\" is required","path":"device_token"},""" +
        """{"message":"\"timezone\" is required","path":"timezone"}]}}"""

    @Test
    fun serverMessage_namesTheFirstFailingField_ofAValidationError() {
        // PR review finding: the message alone was "ValidationError", which names no field.
        assertEquals("ValidationError: \"device_token\" is required",
            PEHttpError.serverMessage(error(400, joiValidationBody.toResponseBody(json), "application/json")))
    }

    @Test
    fun serverMessage_withADetailButNoMessage_usesTheDetail_andDoesNotRepeatIt() {
        assertEquals("\"x\" is required", PEHttpError.serverMessage(error(400,
            """{"error":{"details":[{"message":"\"x\" is required"}]}}""".toResponseBody(json))))
        assertEquals("\"x\" is required", PEHttpError.serverMessage(error(400,
            """{"error_message":"\"x\" is required","error":{"details":[{"message":"\"x\" is required"}]}}""".toResponseBody(json))))
        // Malformed details are ignored.
        assertEquals("ValidationError", PEHttpError.serverMessage(error(400,
            """{"error_message":"ValidationError","error":{"details":"oops"}}""".toResponseBody(json))))
    }
}
