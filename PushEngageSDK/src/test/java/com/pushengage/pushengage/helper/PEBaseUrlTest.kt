package com.pushengage.pushengage.helper

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit

/**
 * PR review finding on C4: a base URL with a query or fragment after a path without a
 * trailing slash (e.g. `https://host/p/v1?x`) passed the old check, then made
 * Retrofit.Builder.baseUrl throw on every launch. A real URL must never be dropped.
 */
class PEBaseUrlTest {

    private fun retrofitAccepts(url: String): Boolean = try {
        Retrofit.Builder().baseUrl(url); true
    } catch (e: IllegalArgumentException) {
        false
    }

    /** The check this branch had before the fix: append "/" to the text, then parse. */
    private fun previousCheck(url: String): String? {
        val normalized = if (url.endsWith("/")) url else "$url/"
        return normalized.toHttpUrlOrNull()?.toString()
    }

    private val urlsThatAlreadyWorked = listOf(
        "https://clients-api.pushengage.com/p/v1/",
        "https://clients-api.pushengage.com/p/v1",
        "https://dexter-cdn.pushengage.com/p/v1/",
        "https://h.com/p/v1/?x=1",
        "https://h.com/p/v1/#f",
        "http://10.0.2.2:8788/p/v1",
        "HTTPS://H.COM/P/V1",
        "https://h.com/p/v1//",
        "https://[::1]/v1/",
        "https://h.com:8443/p/v1/",
        "https://h.com",
        "https://h.com?x",
    )

    private fun requestUrl(base: String, endpoint: String) = base.toHttpUrl().resolve(endpoint).toString()

    @Test
    fun everyUrlThatAlreadyWorked_sendsRequestsToExactlyTheSameAddress() {
        for (url in urlsThatAlreadyWorked) {
            val before = previousCheck(url)!!
            assertTrue("precondition: $url worked before", retrofitAccepts(before))
            val after = PEBaseUrl.usableOrNull(url)
            assertNotNull("$url must still be used", after)
            for (endpoint in listOf("subscriber/add", "sites/abc/sync/android", "notification/click?x=1")) {
                assertEquals("same request address for $url + $endpoint", requestUrl(before, endpoint), requestUrl(after!!, endpoint))
            }
        }
    }

    @Test
    fun queryOrFragmentAfterAPathWithoutSlash_keepsTheServersHost_insteadOfCrashing() {
        for (url in listOf("https://h.com/p/v1?x", "https://h.com/p/v1#frag", "https://h.com/p/v1?", "https://h.com/p/v1#")) {
            val before = previousCheck(url)!!
            assertTrue("precondition: the old check accepted $url but Retrofit throws", !retrofitAccepts(before))

            val usable = PEBaseUrl.usableOrNull(url)
            assertNotNull("$url must not be dropped", usable)
            assertTrue("Retrofit accepts it", retrofitAccepts(usable!!))
            assertEquals(
                "requests go to the server's host and path",
                "https://h.com/p/v1/subscriber/add",
                usable.toHttpUrl().resolve("subscriber/add").toString()
            )
        }
    }

    @Test
    fun surroundingWhitespace_isIgnored() {
        // The old check appended "/" after a trailing space, so requests went to ".../v1/%20/...".
        for (url in listOf(" https://h.com/p/v1/ ", "https://h.com/p/v1\n", "\thttps://h.com/p/v1")) {
            assertEquals("https://h.com/p/v1/subscriber/add", requestUrl(PEBaseUrl.usableOrNull(url)!!, "subscriber/add"))
        }
    }

    @Test
    fun unusableUrls_areRejected() {
        for (url in listOf(null, "", "   ", "ftp://h.com/p/v1/", "https://", "not a url", "https://h.com:99999/", "javascript:alert(1)", "//h.com/v1/")) {
            assertNull("unusable: $url", PEBaseUrl.usableOrNull(url))
        }
    }

    @Test
    fun anythingReturned_isAlwaysAcceptedByRetrofit() {
        val inputs = urlsThatAlreadyWorked + listOf(
            "https://h.com/p/v1?x", "https://h.com/p/v1#frag", "https://h.com/a b/", "https://h.com/p/%zz/",
            "https://user:pw@h.com/v1/", "https://h.com/p/v1/..", "https://h.com/p/v1/./", "https://h.com/p/v1\n"
        )
        for (url in inputs) {
            PEBaseUrl.usableOrNull(url)?.let { assertTrue("Retrofit accepts the result for $url", retrofitAccepts(it)) }
        }
    }
}
