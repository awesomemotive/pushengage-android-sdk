package com.pushengage.pushengage.helper

import com.pushengage.pushengage.model.response.AddSubscriberResponse
import com.pushengage.pushengage.model.response.AndroidSyncResponse

/**
 * Reads the sync and add-subscriber responses defensively.
 *
 * A 2xx response is not proof of a complete body: Retrofit hands back a null body for
 * HTTP 204, and Gson leaves fields null when the server omits them. These callbacks run
 * on the host app's main thread, so dereferencing such a body throws there and kills the
 * host process (on every launch, for a fresh install, since the hash is never saved).
 * Everything here treats a missing piece as "no usable data" instead of throwing.
 */
internal object PESyncResponse {

    /**
     * The sync response's data block, or null when the body, the data block or
     * `site_status` is missing. A null result means "treat this as a failed sync".
     */
    @JvmStatic
    fun usableData(body: AndroidSyncResponse?): AndroidSyncResponse.Data? {
        val data = body?.data ?: return null
        return if (data.siteStatus.isNullOrEmpty()) null else data
    }

    /**
     * Writes an active site's values to prefs. Fields the server omitted are skipped
     * or given their documented default, so a partial body cannot throw while unboxing
     * into the primitive SharedPreferences setters.
     */
    @JvmStatic
    fun applyActiveSite(data: AndroidSyncResponse.Data, prefs: PEPrefs) {
        data.api?.let { api ->
            prefs.setBackendUrl(api.backend)
            prefs.setBackendCdnUrl(api.backendCdn)
            prefs.setAnalyticsUrl(api.analytics)
            prefs.setTriggerUrl(api.trigger)
            prefs.setOptinUrl(api.optin)
            prefs.setLoggerUrl(api.log)
        }
        data.siteId?.let { prefs.setSiteId(it) }
        prefs.setProjectId(data.firebaseSenderId)
        prefs.setFirebaseProjectId(data.firebaseProjectId)
        prefs.setDeleteOnNotificationDisable(data.deleteOnNotificationDisable ?: false)
        prefs.setSiteStatus(data.siteStatus)
        prefs.setGeoFetch(data.geoLocationEnabled ?: false)
        prefs.setEu(data.isEu ?: 0L)
    }

    /** The subscriber hash from an add-subscriber response, or null when absent or blank. */
    @JvmStatic
    fun usableHash(body: AddSubscriberResponse?): String? =
        body?.data?.subscriberHash?.takeIf { it.isNotBlank() }
}
