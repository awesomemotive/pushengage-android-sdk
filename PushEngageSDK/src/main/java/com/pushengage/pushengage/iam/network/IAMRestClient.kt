package com.pushengage.pushengage.iam.network

import com.pushengage.pushengage.helper.PEBaseUrl
import com.pushengage.pushengage.logging.PEHttpLogger
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * Builds Retrofit [IAMApi] clients for the IAM backend. Kept separate from the
 * notification RestClient so IAM uses [IAMJson] (ISO-8601 dates + the enum wire
 * values from the contract) rather than a plain Gson.
 *
 * A client is bound to one base host (a URL ending in `/p/v1/`); the caller
 * picks the host — BASE_CDN for metadata, the metadata-advertised backend_cdn
 * for campaigns, iam_analytics for analytics.
 */
internal object IAMRestClient {

    private const val TIMEOUT_SECONDS = 30L

    private val okHttpClient: OkHttpClient by lazy {
        val builder = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // Through PEHttpLogger like RestClient: redacted, under the SDK tag, and the SDK
        // level is read on every request. The client is a process-wide singleton built on
        // first use, so deciding once at build time would keep printing bodies after the
        // host lowered the level (and never print them if it was raised later).
        builder.addInterceptor(PEHttpLogger.liveInterceptor())
        builder.build()
    }

    /**
     * @param baseUrl a host ending in `/`, e.g. `https://dexter-cdn.pushengage.com/p/v1/`
     */
    @JvmStatic
    fun api(baseUrl: String): IAMApi = Retrofit.Builder()
        // An unusable URL is passed through unchanged so baseUrl throws as before; callers
        // pick their host through PEBaseUrl.usableOrNull and fall back first.
        .baseUrl(PEBaseUrl.usableOrNull(baseUrl) ?: baseUrl)
        .client(okHttpClient)
        .addConverterFactory(GsonConverterFactory.create(IAMJson.gson))
        .build()
        .create(IAMApi::class.java)
}
