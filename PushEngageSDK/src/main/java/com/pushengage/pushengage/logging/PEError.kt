package com.pushengage.pushengage.logging

import com.pushengage.pushengage.PEErrorCodes
import java.util.Locale

/**
 * Where the dashboard shows the App ID; every fix that points there uses it. Exposed
 * as [PEError.APP_ID_LOCATION]. File-level rather than in the companion only because
 * Kotlin 1.6 rejects a companion constant in enum entry arguments ("must be initialized").
 *
 * TODO(confirm with dashboard team): this path has not been verified against the
 * current dashboard. Change it here only.
 */
private const val APP_ID_LOCATION_TEXT = "Dashboard → Site Settings → Installation"

/**
 * The catalogue of developer-facing integration errors: the only things that
 * may print at WARN/ERROR by default. Anything not here is DEBUG. Each entry
 * has a stable code, the level it prints at, a message template (`%s` slots),
 * and the exact fix. `docs/android-error-codes.md` is generated from this enum
 * by PEErrorDocsTest, so adding an entry here fails the unit tests until the docs
 * are regenerated.
 *
 * [level] applies when the host app is debuggable; [releaseLevel] (default: the
 * same) when it is not. A device state the developer cannot fix from a release
 * build (permission not granted, notifications off, no Play services) is DEBUG
 * there, so a healthy release app's logcat stays quiet.
 *
 * [notifiesListener] is false for device and network states (offline, permission
 * not granted, notifications switched off by the user): they are logged but not
 * delivered to `FcmConfigErrorListener`, which receives configuration errors only.
 * The permission state is one of them even in a debuggable app: wrappers forward the
 * listener to Dart/JS, which would hear it on every launch until the user grants it.
 * Any other entry whose [releaseLevel] differs from [level] reaches the listener only
 * in a debuggable app ([reachesListener]): in release it is a device state, not an
 * integration mistake, and a wrapper should not be told about it on every install.
 */
internal enum class PEError(
    val code: Int,
    val level: PELogLevel,
    val subsystem: PESubsystem,
    val template: String,
    val fix: String,
    val argCount: Int,
    val releaseLevel: PELogLevel = level,
    val notifiesListener: Boolean = true,
) {
    APP_ID_MISSING(PEErrorCodes.APP_ID_MISSING, PELogLevel.ERROR, PESubsystem.INIT,
        "App ID is missing or blank.",
        "Pass your App ID to PushEngage.Builder().setAppId(...). Find it under $APP_ID_LOCATION_TEXT.", 0),
    APP_ID_PLACEHOLDER(PEErrorCodes.APP_ID_PLACEHOLDER, PELogLevel.ERROR, PESubsystem.INIT,
        "App ID \"%s\" looks like a placeholder.",
        "Replace it with the real App ID from $APP_ID_LOCATION_TEXT.", 1),
    CALLED_BEFORE_BUILD(PEErrorCodes.CALLED_BEFORE_BUILD, PELogLevel.WARN, PESubsystem.INIT,
        "PushEngage.%s() was called before the SDK was initialized; the call was ignored.",
        "Call PushEngage.Builder().addContext(...).setAppId(...).build() in Application.onCreate() before any other PushEngage API.", 1),
    APP_ID_UNEXPECTED_FORMAT(PEErrorCodes.APP_ID_UNEXPECTED_FORMAT, PELogLevel.WARN, PESubsystem.INIT,
        "App ID \"%s\" does not look like a PushEngage App ID (expected up to 64 letters, digits, - or _, usually a UUID such as xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx).",
        "Copy the App ID exactly as shown under $APP_ID_LOCATION_TEXT.", 1),

    SITE_NOT_FOUND(PEErrorCodes.SITE_NOT_FOUND, PELogLevel.ERROR, PESubsystem.SYNC,
        "App ID \"%s\" was not found on PushEngage (HTTP %s).",
        "Check the App ID matches $APP_ID_LOCATION_TEXT. Not retried until the next app launch.", 2),
    SITE_INACTIVE(PEErrorCodes.SITE_INACTIVE, PELogLevel.ERROR, PESubsystem.SYNC,
        "Site \"%s\" is \"%s\"; push is disabled for it.",
        "Reactivate the site in the PushEngage dashboard.", 2),
    SUBSCRIBER_REJECTED(PEErrorCodes.SUBSCRIBER_REJECTED, PELogLevel.ERROR, PESubsystem.SUBSCRIBE,
        "PushEngage rejected the subscriber registration (HTTP %s): %s",
        "Fix the field named in the server message and rebuild. Not retried until the next app launch.", 2),
    SERVER_UNREACHABLE(PEErrorCodes.SERVER_UNREACHABLE, PELogLevel.WARN, PESubsystem.NETWORK,
        "Could not reach PushEngage after %s attempts (%s).",
        "Check the device's connectivity. The SDK retries on the next app launch.", 2,
        notifiesListener = false),
    SYNC_REJECTED(PEErrorCodes.SYNC_REJECTED, PELogLevel.ERROR, PESubsystem.SYNC,
        "PushEngage rejected the sync request for App ID \"%s\" (HTTP %s): %s",
        "Check the App ID and your dashboard site settings. Not retried until the next app launch.", 3),

    PERMISSION_NOT_GRANTED(PEErrorCodes.PERMISSION_NOT_GRANTED, PELogLevel.WARN, PESubsystem.PERMISSION,
        "Notification permission is not granted on this Android 13+ device; until it is, no notification is shown and an unregistered device is not registered.",
        "Call PushEngage.requestNotificationPermission(...) or request android.permission.POST_NOTIFICATIONS yourself.", 0,
        releaseLevel = PELogLevel.DEBUG, notifiesListener = false),
    NOTIFICATIONS_DISABLED(PEErrorCodes.NOTIFICATIONS_DISABLED, PELogLevel.INFO, PESubsystem.PERMISSION,
        "Notifications are turned off for this app in system settings.",
        "Nothing to change in code; the user disabled notifications for the app.", 0,
        releaseLevel = PELogLevel.DEBUG, notifiesListener = false),
    PLAY_SERVICES_UNAVAILABLE(PEErrorCodes.PLAY_SERVICES_UNAVAILABLE, PELogLevel.ERROR, PESubsystem.FCM,
        "Google Play services is unavailable on this device (status %s); FCM cannot issue a token.",
        "Test on a device or emulator with Google Play services (a Play Store system image).", 1,
        releaseLevel = PELogLevel.DEBUG),
    CONFLICTING_MESSAGING_SERVICE(PEErrorCodes.CONFLICTING_MESSAGING_SERVICE, PELogLevel.WARN, PESubsystem.FCM,
        "Another FirebaseMessagingService (%s) takes precedence over PushEngage's in the merged manifest (higher priority, or the same priority and declared first); FCM delivers push messages to it, not to PushEngage.",
        "Remove the other com.google.firebase.MESSAGING_EVENT service from the merged manifest (e.g. <service android:name=\"…\" tools:node=\"remove\"/>), or disable it, so FCM delivers to PushEngage.", 1),

    FCM_SENDER_ID_MISMATCH(PEErrorCodes.FCM_SENDER_ID_MISMATCH, PELogLevel.ERROR, PESubsystem.FCM,
        "FCM Sender ID mismatch: google-services.json has \"%s\" but the PushEngage dashboard has \"%s\". Push notifications will not be delivered.",
        "Set the Sender ID on the PushEngage dashboard to the project_number in google-services.json.", 2),
    FCM_PROJECT_ID_MISMATCH(PEErrorCodes.FCM_PROJECT_ID_MISMATCH, PELogLevel.ERROR, PESubsystem.FCM,
        "FCM project mismatch: google-services.json is for project \"%s\" but the service-account JSON uploaded to PushEngage is for project \"%s\". Push notifications will not be delivered.",
        "Upload a service-account JSON from the same Firebase project as google-services.json.", 2),
    FCM_LOCAL_CONFIG_INVALID(PEErrorCodes.FCM_LOCAL_CONFIG_INVALID, PELogLevel.ERROR, PESubsystem.FCM,
        "Firebase Installations rejected this app's configuration (BAD_CONFIG); FCM cannot issue a token.",
        "Check that google-services.json belongs to this applicationId, and that its API key in Google Cloud Console → Credentials allows the Firebase Installations API and, if restricted, this package name and signing SHA-1.", 0),
    FCM_CONFIG_BOTH_MISMATCH(PEErrorCodes.FCM_CONFIG_BOTH_MISMATCH, PELogLevel.ERROR, PESubsystem.FCM,
        "FCM configuration mismatch: google-services.json has sender \"%s\" / project \"%s\" but the PushEngage dashboard has sender \"%s\" / project \"%s\". Push notifications will not be delivered.",
        "Set the Sender ID on the PushEngage dashboard to the project_number in google-services.json, and upload a service-account JSON from the same Firebase project.", 4);

    val codeString: String get() = "PE-$code"
    val docsUrl: String get() = "$DOCS_BASE#$codeString"

    /** The level this error prints at: [level] in a debuggable host app, [releaseLevel] otherwise. */
    fun effectiveLevel(debuggableApp: Boolean): PELogLevel = if (debuggableApp) level else releaseLevel

    /**
     * True when this error is delivered to `FcmConfigErrorListener` (and kept for replay):
     * [notifiesListener], and either a debuggable host app or no release downgrade.
     */
    fun reachesListener(debuggableApp: Boolean): Boolean =
        notifiesListener && (debuggableApp || releaseLevel == level)

    /**
     * `[PE-nnnn] message` + indented Fix and Docs lines. Exactly what reaches logcat and
     * the listener, before redaction. Always exactly three lines: each argument is
     * flattened to one line and capped (see [sanitizeArg]). Never throws: a missing
     * argument renders as `?`, extra arguments are ignored.
     */
    fun format(vararg args: Any?): String {
        val values = Array(argCount) { i -> if (i < args.size) sanitizeArg(args[i]) else "?" }
        val message = String.format(Locale.US, template, *values)
        return "[$codeString] $message\n    Fix: $fix\n    Docs: $docsUrl"
    }

    companion object {
        /**
         * The Android error-code page of the PushEngage developer docs; each code is an
         * anchor on it (`#PE-2001`). Single place to change if the docs move. The page's
         * source is docs/mobile-sdk/android/error-codes.mdx in pushengage-api-docs, built
         * from docs/android-error-codes.md.
         */
        const val DOCS_BASE = "https://www.pushengage.com/api/mobile-sdk/android/error-codes"

        /**
         * Where the dashboard shows the App ID; used by every fix that points there.
         * TODO(confirm with dashboard team): unverified path; the text lives in
         * APP_ID_LOCATION_TEXT at the top of this file, the one place to change it.
         */
        const val APP_ID_LOCATION = APP_ID_LOCATION_TEXT

        /** Longest argument value kept in a message, before the `…`. */
        const val MAX_ARG_LENGTH = 200

        private val WHITESPACE = Regex("\\s+")

        @JvmStatic fun byCode(code: Int): PEError? = values().firstOrNull { it.code == code }

        /**
         * One argument as a single trimmed line of at most [MAX_ARG_LENGTH] characters,
         * so an HTML error page or a stack trace cannot turn one error into hundreds of
         * logcat lines. Never throws: a `toString()` that throws renders as the class name.
         */
        internal fun sanitizeArg(arg: Any?): String {
            val raw = try { arg.toString() } catch (_: Throwable) { "<${arg?.javaClass?.name}>" }
            val flat = WHITESPACE.replace(raw, " ").trim()
            if (flat.length <= MAX_ARG_LENGTH) return flat
            var end = MAX_ARG_LENGTH
            // Never cut a surrogate pair in half.
            if (Character.isHighSurrogate(flat[end - 1])) end--
            return flat.substring(0, end) + "…"
        }
    }
}
