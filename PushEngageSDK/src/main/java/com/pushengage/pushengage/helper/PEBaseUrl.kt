package com.pushengage.pushengage.helper

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.Retrofit

/**
 * Turns a base URL (built-in, or supplied by the server and persisted) into one Retrofit is
 * guaranteed to accept, without ever discarding a URL that can be used.
 *
 * Retrofit.Builder.baseUrl throws unless the URL parses and its path ends in `/`. Appending
 * `/` to the string is not enough: for `https://host/p/v1?x` it lands inside the query
 * (`/p/v1?x/`), the path still has no trailing slash, and baseUrl threw on every launch.
 */
internal object PEBaseUrl {

    /**
     * [url] as a Retrofit-usable base URL, with a missing trailing `/` added to its path, or
     * null when Retrofit cannot use it at all (unparseable, or a scheme other than http/https).
     */
    @JvmStatic
    fun usableOrNull(url: String?): String? {
        if (url.isNullOrBlank()) return null
        var parsed: HttpUrl = url.toHttpUrlOrNull() ?: return null
        if (!parsed.encodedPath.endsWith("/")) {
            parsed = parsed.newBuilder().addPathSegment("").build()
        }
        // The exact check that throws at the real call site, so the answer is always right.
        return try {
            Retrofit.Builder().baseUrl(parsed)
            parsed.toString()
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
