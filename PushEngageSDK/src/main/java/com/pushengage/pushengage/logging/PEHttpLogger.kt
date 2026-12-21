package com.pushengage.pushengage.logging

import okhttp3.Interceptor
import okhttp3.logging.HttpLoggingInterceptor

/**
 * OkHttp's HTTP log routed through [PELog], so every line is redacted, printed under
 * the "PushEngage" tag with a "[NETWORK]" prefix, and reaches the host's log handler.
 *
 * [HttpLoggingInterceptor] calls the logger once per request/response line and per
 * header, and once for a whole body (any size, possibly multi-line). Each message is
 * split into lines, and each line is redacted whole and only then capped for printing.
 * Capping first would cut a secret in half, and a cut value matches no pattern (a token
 * prefix before `:APA91b`, a `"subscriber_hash":"…` with no closing quote), so it would
 * print as-is; cutting already-masked text is harmless.
 *
 * Every line is emitted at the level that enabled the interceptor ([newInterceptor]):
 * DEBUG for BASIC (one line per request and one per response: method, URL, status, time,
 * size), VERBOSE for BODY (adds headers and bodies). OkHttp's messages are untyped strings,
 * so telling a body line from a header line would mean parsing them; instead the emit level
 * matches the interceptor level, and since [PELog] re-checks the level for each line,
 * nothing is printed if the SDK level is lowered after the client was built.
 */
internal class PEHttpLogger(private val level: PELogLevel) : HttpLoggingInterceptor.Logger {

    override fun log(message: String) {
        try {
            for (raw in message.split('\n')) {
                val line = raw.trimEnd('\r')
                if (line.isEmpty()) continue
                if (level == PELogLevel.VERBOSE) {
                    PELog.v(PESubsystem.NETWORK) { prepare(line) }
                } else {
                    PELog.d(PESubsystem.NETWORK) { prepare(line) }
                }
            }
        } catch (_: Throwable) {
            // Throwable, not Exception, unlike PEHttpError: this runs inside an OkHttp
            // interceptor on the dispatcher thread, where OkHttp's AsyncCall.run fails the
            // call and then rethrows whatever escaped, so an Error (an OutOfMemoryError
            // building a line for a huge body, a StackOverflowError in a regex) would be an
            // uncaught exception that kills the host process over a log line. PEHttpError
            // runs on Retrofit's callback with the response already in hand, where an Error
            // means the process is failing anyway and is not ours to hide.
        }
    }

    companion object {
        /**
         * Longest line printed. Under [LogcatSink.MAX_CHUNK] with room for the
         * "[NETWORK] " prefix and the "…(+N chars)" suffix, so a line stays one logcat entry.
         */
        const val MAX_LINE = 3_900

        /**
         * Header values OkHttp prints as "██". The SDK itself sends none of these (its
         * X-Pe-* headers carry only the client, versions and App ID; the subscriber hash
         * travels in the path, query or body, which [PERedactor] masks), but the CDN sets
         * cookies and a proxy may add credentials.
         */
        private val REDACTED_HEADERS = listOf("Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie")

        /**
         * A logging interceptor for the current SDK level: BODY (headers and bodies) at
         * VERBOSE, BASIC (one line per request and per response) at DEBUG, NONE otherwise.
         * DEBUG is the default in a debuggable app, so it stays at a line per call; headers
         * and bodies are opt-in. The level is read once, here: RestClient builds a new client
         * per request, so a level change applies from the next request on. A client that is
         * built once and kept uses [liveInterceptor] instead.
         */
        @JvmStatic
        fun newInterceptor(): HttpLoggingInterceptor {
            val level = PELog.level()
            val interceptor = HttpLoggingInterceptor(PEHttpLogger(level))
            for (name in REDACTED_HEADERS) interceptor.redactHeader(name)
            interceptor.level = when (level) {
                PELogLevel.VERBOSE -> HttpLoggingInterceptor.Level.BODY
                PELogLevel.DEBUG -> HttpLoggingInterceptor.Level.BASIC
                else -> HttpLoggingInterceptor.Level.NONE
            }
            return interceptor
        }

        /**
         * The same logging for a long-lived client (IAMRestClient's process-wide singleton):
         * the SDK level is read on every request, so the client follows level changes made
         * after it was built.
         */
        @JvmStatic
        fun liveInterceptor(): Interceptor = Interceptor { chain -> newInterceptor().intercept(chain) }

        /**
         * One line, redacted then capped at [MAX_LINE]. A line longer than the redactor's
         * input cap is first shortened at a point that does not split a token-like run, so
         * the redactor's own truncation never cuts a value either.
         */
        internal fun prepare(line: String): String {
            val bounded = if (line.length > PERedactor.MAX_INPUT) {
                line.substring(0, safeCut(line, PERedactor.MAX_INPUT))
            } else {
                line
            }
            val redacted = PERedactor.redact(bounded)
            val dropped = line.length - bounded.length
            if (redacted.length <= MAX_LINE && dropped == 0) return redacted
            var end = minOf(MAX_LINE, redacted.length)
            if (end < redacted.length && Character.isHighSurrogate(redacted[end - 1])) end--
            return redacted.substring(0, end) + "…(+" + (redacted.length - end + dropped) + " chars)"
        }

        /**
         * Largest index ≤ [limit] (< s.length) that does not fall inside a run of token
         * characters or between a surrogate pair. A line that is one long run yields 0.
         */
        private fun safeCut(s: String, limit: Int): Int {
            var cut = limit
            if (isTokenChar(s[cut])) {
                while (cut > 0 && isTokenChar(s[cut - 1])) cut--
            }
            if (cut > 0 && Character.isHighSurrogate(s[cut - 1])) cut--
            return cut
        }

        /** Characters of FCM tokens (plain and URL-encoded), hashes, IDs, emails and phone numbers. */
        private fun isTokenChar(c: Char): Boolean =
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '_' || c == '-' || c == ':' || c == '%' || c == '.' || c == '+' || c == '@'
    }
}
