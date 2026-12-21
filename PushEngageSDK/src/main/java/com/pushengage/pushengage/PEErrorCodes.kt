package com.pushengage.pushengage

/**
 * Stable integration-error codes delivered to [com.pushengage.pushengage.Callbacks.FcmConfigErrorListener]
 * and printed as `[PE-nnnn]` in logcat. Full list with fixes: docs/android-error-codes.md.
 *
 * 1xxx App ID / configuration · 2xxx the server rejected the site or subscriber ·
 * 3xxx device state · 5xxx Firebase configuration.
 */
object PEErrorCodes {
    const val APP_ID_MISSING = 1001
    const val APP_ID_PLACEHOLDER = 1002
    const val CALLED_BEFORE_BUILD = 1003
    const val APP_ID_UNEXPECTED_FORMAT = 1004

    const val SITE_NOT_FOUND = 2001
    const val SITE_INACTIVE = 2002
    const val SUBSCRIBER_REJECTED = 2003
    const val SERVER_UNREACHABLE = 2004
    const val SYNC_REJECTED = 2005

    const val PERMISSION_NOT_GRANTED = 3001
    const val NOTIFICATIONS_DISABLED = 3002
    const val PLAY_SERVICES_UNAVAILABLE = 3003
    const val CONFLICTING_MESSAGING_SERVICE = 3004

    const val FCM_SENDER_ID_MISMATCH = 5001
    const val FCM_PROJECT_ID_MISMATCH = 5002
    const val FCM_LOCAL_CONFIG_INVALID = 5003
    const val FCM_CONFIG_BOTH_MISMATCH = 5004
}
