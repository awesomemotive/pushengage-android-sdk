package com.pushengage.pushengage.Callbacks

import com.pushengage.pushengage.model.PENotificationOpenResult

/**
 * Receives every tap on a PushEngage notification: its body or one of its action buttons.
 * Register it with `PushEngage.setNotificationOpenHandler`, ideally in `Application.onCreate`.
 *
 * Called on the main thread, after the SDK has started recording the click (it is sent in
 * the background, so it may not have reached PushEngage yet). Taps that arrive before a
 * handler is set (for example the tap that started the app) are kept in memory and delivered,
 * in order, as soon as one is set. Sponsored notifications are always opened by the SDK and
 * are not delivered here.
 *
 * Whether the SDK also opens the notification's link is decided by the app's manifest, not by
 * this handler; see [com.pushengage.pushengage.model.PENotificationAction.urlOpenedBySdk].
 */
fun interface PushEngageNotificationOpenHandler {
    fun onNotificationOpened(result: PENotificationOpenResult)
}
