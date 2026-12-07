package com.pushengage.pushengage.iam

import android.app.Activity

/**
 * Supplies the extra space a top or bottom banner in-app message keeps from the screen edge,
 * so it stays clear of the app's own bars (a bottom navigation bar, a toolbar, a mini player).
 * Register it with `PushEngage.setIAMInsetsProvider`.
 *
 * Called on the main thread right before each top or bottom banner is laid out, and again
 * after a configuration change such as rotation, so it can measure the current screen. It is
 * not asked again while a banner stays on screen otherwise. Center and full-screen messages
 * never call it. Keep it quick, and don't hold on to [PEIAMMessageInfo.activity].
 */
fun interface PEIAMInsetsProvider {
    fun insetsFor(message: PEIAMMessageInfo): PEIAMInsets
}

/** The banner the SDK is about to lay out. */
class PEIAMMessageInfo(
    /** The in-app campaign's ID. */
    val messageId: String,
    /** Where the banner is shown. */
    val position: PEIAMPosition,
    /** The activity the banner is shown on, to measure its bars. */
    val activity: Activity
) {
    override fun toString(): String =
        "PEIAMMessageInfo(messageId=$messageId, position=$position, activity=${activity.javaClass.simpleName})"
}

/** Positions the insets provider is asked about. */
enum class PEIAMPosition { TOP, BOTTOM }

/**
 * Extra space in dp, on top of the system bars and the SDK's standard 16dp margin. Only [top]
 * is used for top banners and only [bottom] for bottom banners. Negative values count as 0,
 * and the SDK caps the space at half the screen height so a banner can't be pushed off screen.
 */
data class PEIAMInsets @JvmOverloads constructor(
    val top: Int = 0,
    val bottom: Int = 0
) {
    companion object {
        /** No extra space: the standard layout. */
        @JvmField
        val ZERO = PEIAMInsets()
    }
}
