package com.pushengage.pushengage.helper

import com.pushengage.pushengage.logging.PEError
import com.pushengage.pushengage.logging.PELog
import org.json.JSONObject
import retrofit2.Response
import java.nio.charset.Charset
import java.util.Locale

/**
 * Classifies and describes failed Retrofit responses for `PushEngage.callAndroidSync()`,
 * `callAddSubscriberAPI()` and `WeeklySyncDataWorker`. A separate object rather than
 * statics on `PushEngage` (as with [PEAppId]), so a worker test that mocks `PushEngage`'s
 * statics still runs the real checks, and so the public facade gains no API.
 */
internal object PEHttpError {

    /** Longest snippet returned, before the `…`. `PEError.format` caps arguments again. */
    const val MAX_SNIPPET_CHARS = 200

    /** Bytes peeked from the body: enough for [MAX_SNIPPET_CHARS] of multi-byte UTF-8. */
    private const val MAX_PEEK_BYTES = 1024L

    /** Media type the PushEngage API answers with, success or error (`application/json; charset=…`). */
    private const val JSON_MEDIA_TYPE = "application/json"

    /** A UTF-8 byte-order mark, as decoded: Windows-built error pages often start with one. */
    private const val UTF8_BOM = "\uFEFF"

    /**
     * 4xx codes that say "not now" rather than "this request is wrong": 407 Proxy
     * Authentication Required, 408 Request Timeout, 425 Too Early, 429 Too Many Requests.
     * They are retried like a 5xx and never blamed on the App ID.
     *
     * 401 and 403 too: the public API routes the SDK calls carry no authentication, so the
     * API never answers either. One of them comes from a hop in front of it (a WAF, CDN or
     * proxy), which can be configured to answer with a JSON body that looks like the API's.
     */
    @JvmField
    val TRANSIENT_4XX: Set<Int> = setOf(401, 403, 407, 408, 425, 429)

    /**
     * True for a 4xx from the PushEngage API that means "this request is wrong and will stay
     * wrong" (unknown App ID, rejected fields). False for a [TRANSIENT_4XX] code and for a
     * response that is not the API's ([isNonApiResponse]); both are operational. Every call
     * site that reports a configuration error or holds the App ID decides through this function.
     */
    @JvmStatic
    fun isConfigurationError(response: Response<*>): Boolean {
        val code = response.code()
        return code in 400..499 && code !in TRANSIENT_4XX && !isNonApiResponse(response)
    }

    /**
     * Reports a sync response that [isConfigurationError] classified as a configuration error:
     * PE-2001 for a 404 (unknown site), else PE-2005 with the [serverMessage], each once per App
     * ID per process. Also remembers the rejection ([PEAppId.recordSyncRejected]) so this launch
     * does not send the same sync again. Shared by `PushEngage.callAndroidSync()` and
     * `WeeklySyncDataWorker`, so the two cannot drift apart.
     */
    @JvmStatic
    fun reportSyncRejection(siteKey: String, response: Response<*>) {
        PEAppId.recordSyncRejected(siteKey)
        if (response.code() == 404) {
            PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, siteKey, siteKey, response.code())
        } else {
            PELog.integrationErrorKeyed(PEError.SYNC_REJECTED, siteKey, siteKey, response.code(),
                serverMessage(response))
        }
    }

    /**
     * A 4xx that did not come from the PushEngage API, whose errors are always JSON: an
     * error page from a CDN, WAF, captive portal or proxy. Cloudflare answers a blocked
     * network with an HTML page for browsers but with `text/plain` "error code: 1020" for a
     * client like OkHttp that sends no `Accept: text/html`; a hotel Wi-Fi sign-in page is
     * HTML; a proxy may send an empty body. None of them reached the API, so none says
     * anything about the App ID: they are operational, retried, and never blamed on it.
     *
     * The API's response is recognised by an `application/json` Content-Type (the header,
     * else the body's media type); with no Content-Type at all, by a body that starts with
     * `{` after an optional UTF-8 byte-order mark and whitespace. The positive test, not
     * "is it HTML": the WAF's plain-text block is what a negative test let through.
     */
    @JvmStatic
    fun isNonApiResponse(response: Response<*>): Boolean {
        return try {
            if (response.code() !in 400..499) return false
            val type = response.headers()["Content-Type"]
                ?: response.errorBody()?.contentType()?.toString()
            if (type != null) {
                return !type.trim().lowercase(Locale.US).startsWith(JSON_MEDIA_TYPE)
            }
            val body = response.errorBody() ?: return true
            val start = peek(body.source(), Charsets.UTF_8).removePrefix(UTF8_BOM).trimStart()
            !start.startsWith("{")
        } catch (_: Exception) {
            // Unreadable: do not blame the App ID for what cannot be read.
            true
        }
    }

    /**
     * "HTTP <code>" for a DEBUG line about a failed request, noting a non-API response so
     * the log says why a 4xx was retried rather than reported. Never throws.
     */
    @JvmStatic
    fun describe(response: Response<*>): String {
        val code = response.code()
        return when {
            code == 401 || code == 403 || isNonApiResponse(response) -> "HTTP $code (not a PushEngage API response)"
            code in TRANSIENT_4XX -> "HTTP $code (transient)"
            else -> "HTTP $code"
        }
    }

    /**
     * The first [MAX_SNIPPET_CHARS] characters of the error body, for a log message; ""
     * when there is none. Never throws. Peeks rather than reads, so the body is left intact
     * for anything else that reads it (Retrofit has already buffered an error body in
     * memory, so peeking costs no I/O).
     */
    @JvmStatic
    fun errorBodySnippet(response: Response<*>): String {
        return try {
            val body = response.errorBody() ?: return ""
            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val text = peek(body.source(), charset)
            if (text.length > MAX_SNIPPET_CHARS) text.substring(0, MAX_SNIPPET_CHARS) + "…" else text
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * The server's `error_message` (or `message`) from a JSON error body, followed by the
     * first validation detail when there is one; falls back to [errorBodySnippet] when the
     * body is not JSON or has none of these. Never throws.
     *
     * A failed validation answers `{"error_message":"ValidationError","error":{"details":
     * [{"message":"\"device_token\" is required","path":"device_token"}]}}`: the message alone
     * names no field, so "ValidationError: \"device_token\" is required" is returned.
     */
    @JvmStatic
    fun serverMessage(response: Response<*>): String {
        val snippet = errorBodySnippet(response)
        return try {
            val body = response.errorBody() ?: return snippet
            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val json = JSONObject(peek(body.source(), charset))
            val message = listOf("error_message", "message")
                .map { json.optString(it, "") }
                .firstOrNull { it.isNotBlank() }
            val detail = json.optJSONObject("error")?.optJSONArray("details")
                ?.optJSONObject(0)?.optString("message", "").orEmpty()
            when {
                message == null && detail.isBlank() -> snippet
                message == null -> detail
                detail.isBlank() || message.contains(detail) -> message
                else -> "$message: $detail"
            }
        } catch (_: Exception) {
            snippet
        }
    }

    private fun peek(source: okio.BufferedSource, charset: Charset): String {
        val peek = source.peek()
        peek.request(MAX_PEEK_BYTES)
        val n = minOf(peek.buffer.size, MAX_PEEK_BYTES)
        return peek.readString(n, charset)
    }
}
