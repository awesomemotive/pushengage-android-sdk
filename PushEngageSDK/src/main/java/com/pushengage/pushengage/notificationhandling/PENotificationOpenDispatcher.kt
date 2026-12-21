package com.pushengage.pushengage.notificationhandling

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.pushengage.pushengage.Callbacks.PushEngageNotificationOpenHandler
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.model.PENotificationOpenResult

/**
 * Hands notification taps to the app's [PushEngageNotificationOpenHandler].
 *
 * Every result goes through one FIFO queue that is drained on the main thread, so results
 * reach the handler in tap order whichever thread the handler was set from. A tap with no
 * handler set yet stays queued for the life of the process (the tap that starts the app runs
 * before Flutter/React Native code, or an Activity that sets the handler, exists).
 */
internal object PENotificationOpenDispatcher {

    /** Taps kept while no handler is set; the oldest is dropped beyond this. */
    const val MAX_PENDING = 32

    private val lock = Any()
    private val pending = ArrayDeque<PENotificationOpenResult>()
    private var handler: PushEngageNotificationOpenHandler? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun setHandler(newHandler: PushEngageNotificationOpenHandler?) {
        synchronized(lock) { handler = newHandler }
        drainOnMain()
    }

    fun dispatch(result: PENotificationOpenResult) {
        synchronized(lock) {
            if (pending.size >= MAX_PENDING) {
                pending.removeFirst()
                PELog.d(PESubsystem.NOTIFICATION) { "Notification open handler not set: dropped the oldest of $MAX_PENDING waiting taps" }
            }
            pending.addLast(result)
        }
        drainOnMain()
    }

    /**
     * Whether the SDK opens a tapped notification's link itself. True unless the app's manifest
     * sets `com.pushengage.auto_handle_deeplink_url` to false. Read on every tap: the tap can
     * run in a process the app's code has not touched yet, and the read is cheap.
     */
    fun autoHandleDeeplinkUrl(context: Context): Boolean {
        val value = try {
            context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData?.get(PEConstants.AUTO_HANDLE_DEEPLINK_URL_META_DATA)
        } catch (e: Exception) {
            null
        }
        return when (value) {
            is Boolean -> value
            // A string resource or placeholder arrives as a String, in any case ("False").
            is String -> when {
                value.trim().equals("false", ignoreCase = true) -> false
                value.trim().equals("true", ignoreCase = true) -> true
                else -> {
                    PELog.wOnce(PESubsystem.NOTIFICATION, "auto-handle-deeplink-meta", null) {
                        "${PEConstants.AUTO_HANDLE_DEEPLINK_URL_META_DATA} is \"$value\", not true or false: the SDK opens links"
                    }
                    true
                }
            }
            else -> true
        }
    }

    private fun drainOnMain() {
        if (Looper.myLooper() == Looper.getMainLooper()) drain() else mainHandler.post { drain() }
    }

    private fun drain() {
        while (true) {
            val (target, result) = synchronized(lock) {
                val current = handler ?: return
                val next = pending.removeFirstOrNull() ?: return
                current to next
            }
            try {
                target.onNotificationOpened(result)
            } catch (e: Exception) {
                // The click is already being recorded and the app launched; an exception in the
                // app's handler must not stop the taps queued behind it.
                PELog.wOnce(PESubsystem.NOTIFICATION, "notification-open-handler", e) { "Notification open handler threw" }
            }
        }
    }

    /** Test-only: forget the handler and every waiting tap. */
    fun resetForTests() {
        synchronized(lock) {
            handler = null
            pending.clear()
        }
    }
}
