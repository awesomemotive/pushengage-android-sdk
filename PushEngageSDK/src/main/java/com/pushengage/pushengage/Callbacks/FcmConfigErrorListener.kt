package com.pushengage.pushengage.Callbacks

/**
 * Receives PushEngage configuration errors — not only FCM ones, despite the
 * name, which is kept for compatibility. `errorCode` is one of [com.pushengage.pushengage.PEErrorCodes];
 * `message` is the same text printed to logcat, three lines: `[PE-nnnn] what happened`,
 * then `Fix:` and `Docs:` lines. Fires even when the log level is NONE, and once per
 * error per app launch.
 *
 * Codes: 1xxx App ID / configuration · 2xxx server rejected the site or subscriber ·
 * 3xxx device state · 5xxx Firebase configuration (5001–5004, values unchanged).
 *
 * Device and network states — the device is offline ([com.pushengage.pushengage.PEErrorCodes.SERVER_UNREACHABLE]),
 * notification permission is not granted ([com.pushengage.pushengage.PEErrorCodes.PERMISSION_NOT_GRANTED]),
 * the user switched notifications off ([com.pushengage.pushengage.PEErrorCodes.NOTIFICATIONS_DISABLED]) —
 * are logged but never delivered here, in any build: there is nothing to fix in the
 * integration, and a wrapper that forwards this listener (Flutter, React Native) would
 * otherwise hear the permission state on every launch until the user grants it.
 * [com.pushengage.pushengage.PEErrorCodes.PLAY_SERVICES_UNAVAILABLE] is delivered only when
 * the host app is debuggable (a test device without Google Play services); in a release
 * build it is logged at DEBUG only.
 *
 * A listener registered after errors were reported first receives the most recent
 * ones (up to 32) before `setFcmConfigErrorListener` returns. Each error is delivered
 * to a listener exactly once; replayed and live deliveries may interleave; an error in
 * flight when the listener is cleared may still reach the old listener.
 *
 * Threading: invoked synchronously on whichever thread produced the error — OkHttp
 * dispatcher for sync-time mismatches, an arbitrary background thread for FIS
 * BAD_CONFIG results, the thread that called `Builder.build()` for App ID errors
 * (after the SDK is initialized, so the callback may call back into PushEngage), the
 * thread that called `setFcmConfigErrorListener` for replayed errors. Keep it fast and
 * do not block; marshal to the UI thread inside the callback before touching UI.
 *
 * Stale-data note: the init-time advisory check runs against cached preferences
 * from the previous successful sync. If a developer has just fixed a dashboard
 * misconfig but the SDK has not yet completed a fresh sync, the cached values
 * may still show the old mismatch and trigger this listener — the subsequent
 * sync will not re-fire. Debounce or wait for stable state before taking
 * destructive action.
 */
fun interface FcmConfigErrorListener {
    fun onFcmConfigError(errorCode: Int, message: String)
}
