package com.pushengage.pushengage.logging

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.pushengage.pushengage.helper.PEAppId
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * The first sync attempt's outcome, as the checklist's "Sync" row shows it. Each call site
 * that can be the first to print the checklist ([PESetupReport.logOnce]) passes the outcome
 * it knows. The marker is ✔ / ✘ for a definite result and • for "not attempted" or
 * "no result yet", which are not failures in themselves.
 */
internal class PESyncOutcome private constructor(
    val marker: Char,
    val text: String,
    /** "Not attempted": a checklist printed with it can be printed once more ([PESetupReport.logOnce]). */
    val isNotAttempted: Boolean = false,
    /** "No result yet": not an outcome, so it never prints that once-more checklist. */
    val isPending: Boolean = false,
) {
    override fun toString(): String = "$marker $text"

    companion object {
        @JvmStatic fun ok() = PESyncOutcome('✔', "ok")
        @JvmStatic fun notNeeded() = PESyncOutcome('✔', "not needed: already registered")

        /** [status] is [com.pushengage.pushengage.helper.PEHttpError.describe]'s text, e.g. "HTTP 503". */
        @JvmStatic fun httpFailed(status: String, retrying: Boolean) = failed(status, retrying)
        @JvmStatic fun networkError(retrying: Boolean) = failed("network error", retrying)
        @JvmStatic fun unusableResponse(retrying: Boolean) = failed("empty or incomplete response", retrying)
        @JvmStatic fun noNetwork(retrying: Boolean) =
            PESyncOutcome('✘', "no network, " + if (retrying) "retrying" else "retries used up")

        @JvmStatic fun rejected(code: Int) =
            PESyncOutcome('✘', "rejected: HTTP $code" + if (code == 404) " (App ID not found)" else "")
        @JvmStatic fun skipped(reason: String) = PESyncOutcome('✘', "skipped: $reason")
        @JvmStatic fun notAttempted(reason: String) = PESyncOutcome('•', "not attempted: $reason", isNotAttempted = true)
        /** Nothing known yet: the first attempt has not finished (or never started). */
        @JvmStatic fun pending() = PESyncOutcome('•', "no result yet", isPending = true)

        private fun failed(what: String, retrying: Boolean) =
            PESyncOutcome('✘', "failed: $what, " + if (retrying) "retrying" else "retries used up")
    }
}

/**
 * One-glance "am I set up?" checklist. Printed once per process at DEBUG by the first call
 * site that knows the launch's outcome (see `PushEngage.reportSetupOnce`), or twice when the
 * first one could only say "not attempted" (see [logOnce]). Never contains the FCM token or
 * the subscriber hash.
 */
internal object PESetupReport {
    private const val NOT_PRINTED = 0
    /** Printed with a "not attempted" outcome: the first real outcome prints once more. */
    private const val PROVISIONAL = 1
    private const val FINAL = 2
    private val printed = AtomicInteger(NOT_PRINTED)

    /**
     * The checklist, one row per line, no trailing newline. Never throws. [syncOutcome] is
     * the first sync attempt's outcome; without one there is no "Sync" row.
     */
    @JvmStatic
    @JvmOverloads
    fun render(context: Context, prefs: PEPrefs, syncOutcome: PESyncOutcome? = null): String {
        val rows = ArrayList<String>()
        fun row(marker: Char, label: String, detail: String = "") {
            rows += "  $marker $label${if (detail.isEmpty()) "" else " — $detail"}"
        }
        fun row(ok: Boolean, label: String, detail: String = "") = row(if (ok) '✔' else '✘', label, detail)
        fun check(label: String, block: () -> Unit) {
            try { block() } catch (_: Throwable) { row(false, label, "could not be checked") }
        }

        val appId = safe { prefs.siteKey }.orEmpty()
        check("App ID") {
            // A placeholder build() rejected in this process is not stored: say what was passed.
            val rejectedPlaceholder = PEAppId.placeholderRejectedByBuild(appId)
            when {
                rejectedPlaceholder != null ->
                    row(false, "App ID", "placeholder \"$rejectedPlaceholder\" rejected (PE-${PEError.APP_ID_PLACEHOLDER.code})")
                appId.isBlank() -> row(false, "App ID", "missing")
                PEAppId.isPlaceholder(appId) -> row(false, "App ID", "\"$appId\" looks like a placeholder")
                else -> row(true, "App ID", appId)
            }
        }
        check("Firebase configured") {
            val firebase = FirebaseApp.getApps(context).isNotEmpty()
            row(firebase, "Firebase configured", if (firebase) "" else "no FirebaseApp; google-services.json missing?")
        }
        check("FCM token") { row(prefs.deviceToken.orEmpty().isNotEmpty(), "FCM token") }
        check("Notifications enabled") {
            val permissionMissing = Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            when {
                permissionMissing -> row(false, "Notifications enabled", "POST_NOTIFICATIONS not granted")
                else -> row(NotificationManagerCompat.from(context).areNotificationsEnabled(), "Notifications enabled")
            }
        }
        check("Site status") {
            // Stored by the last successful sync; before one there is nothing to judge.
            val status = prefs.siteStatus.orEmpty()
            when {
                status.isEmpty() -> row('•', "Site status", "not known yet (no successful sync)")
                else -> row(status.equals(PEConstants.ACTIVE, ignoreCase = true), "Site status", status)
            }
        }
        check("Subscribed") {
            // A stored hash alone is not a subscription: unsubscribe() and a server-side
            // delete both keep it.
            when {
                prefs.hash.orEmpty().isEmpty() -> row(false, "Subscribed")
                prefs.isManuallyUnsubscribed() == true -> row(false, "Subscribed", "unsubscribed by the app")
                prefs.isSubscriberDeleted() == true -> row(false, "Subscribed", "deleted on the server (notifications off or site inactive)")
                else -> row(true, "Subscribed")
            }
        }
        if (syncOutcome != null) row(syncOutcome.marker, "Sync", syncOutcome.text)
        return "Setup check (SDK ${PEConstants.SDK_VERSION}):\n" + rows.joinToString("\n")
    }

    /**
     * Prints [render] at DEBUG, once per process, with the "Sync" row always present
     * ([PESyncOutcome.pending] when [syncOutcome] is null). Does nothing, and keeps the
     * report for later, while DEBUG is off: a release build pays one level check, and a
     * level raised later in the process (setLogLevel, setprop) still gets the report.
     * Never throws.
     * <p>
     * One exception to "once": a checklist printed with a "not attempted" outcome (at
     * build(), before the user has allowed notifications) is printed once more for the first
     * real sync or registration outcome of the launch, so the developer also sees the setup
     * that works (QA #64). "No result yet" and another "not attempted" do not count.
     */
    @JvmStatic
    @JvmOverloads
    fun logOnce(context: Context, prefs: PEPrefs, syncOutcome: PESyncOutcome? = null) {
        try {
            if (!PELog.isEnabled(PELogLevel.DEBUG)) return
            val outcome = syncOutcome ?: PESyncOutcome.pending()
            val claimed = printed.compareAndSet(NOT_PRINTED, if (outcome.isNotAttempted) PROVISIONAL else FINAL) ||
                (!outcome.isNotAttempted && !outcome.isPending && printed.compareAndSet(PROVISIONAL, FINAL))
            if (!claimed) return
            PELog.d(PESubsystem.INIT) { render(context, prefs, outcome) }
        } catch (_: Throwable) {
            // A diagnostic must never take the SDK down.
        }
    }

    /** "Oct 27 14:05": local time zone, US month names. */
    @JvmStatic
    fun formatTime(millis: Long): String = SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date(millis))

    @JvmStatic
    fun resetForTest() { printed.set(NOT_PRINTED) }

    private inline fun <T> safe(block: () -> T): T? = try { block() } catch (_: Throwable) { null }
}
