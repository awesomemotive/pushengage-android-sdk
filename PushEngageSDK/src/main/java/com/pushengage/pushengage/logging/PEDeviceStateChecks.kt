package com.pushengage.pushengage.logging

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight

/**
 * Cheap, offline checks for the setup mistakes and device states the SDK can see locally.
 * Each reports through [PELog.integrationError], so it prints once per process at the
 * catalogue's release-aware level. Never throws.
 *
 * Reports reach host code ([PELog]'s handler and error listener), so callers must not
 * hold `PushEngage`'s INIT_LOCK: `Builder.build()` runs [runAtInit] from its deferred
 * reports, after the lock is released.
 */
internal object PEDeviceStateChecks {
    private const val PE_SERVICE = "com.pushengage.pushengage.core.PEFirebaseMessagingService"
    private const val MESSAGING_EVENT = "com.google.firebase.MESSAGING_EVENT"

    /** Run from `Builder.build()`: PE-3001 / PE-3002 and PE-3004. */
    @JvmStatic
    fun runAtInit(context: Context) {
        try { checkPermission(context) } catch (_: Throwable) { }
        try { checkConflictingMessagingService(context) } catch (_: Throwable) { }
    }

    /**
     * PE-3001 on Android 13+ without POST_NOTIFICATIONS (the actionable cause; it also
     * turns notifications off, so PE-3002 is not reported with it); otherwise PE-3002 when
     * the user has turned notifications off for the app.
     */
    private fun checkPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        } else if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        }
    }

    /**
     * PE-3004 when FCM would deliver this app's messages to another service. FCM picks the
     * service exactly this way: `PackageManager.resolveService` for MESSAGING_EVENT with
     * the package set (firebase-iid `ServiceStarter.resolveServiceClassName`), i.e. the
     * highest priority, ties going to the one declared first in the merged manifest. The
     * SDK's own service declared alone, or winning, is not a conflict.
     */
    private fun checkConflictingMessagingService(context: Context) {
        val intent = Intent(MESSAGING_EVENT).setPackage(context.packageName)
        val winner = context.packageManager.resolveService(intent, 0)?.serviceInfo?.name ?: return
        if (winner != PE_SERVICE) {
            PELog.integrationError(PEError.CONFLICTING_MESSAGING_SERVICE, winner)
        }
    }

    /**
     * PE-3003 when Google Play services is missing, disabled or too old. Called only from
     * the FCM token-failure path: a working token says Play services is fine, and the check
     * is not free (it reads the Play services package).
     */
    @JvmStatic
    fun checkPlayServices(context: Context) {
        try {
            val status = GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context)
            if (status != ConnectionResult.SUCCESS) {
                PELog.integrationError(PEError.PLAY_SERVICES_UNAVAILABLE, status)
            }
        } catch (_: Throwable) {
            // Basement missing or its manifest meta-data stripped: nothing reliable to report.
        }
    }
}
