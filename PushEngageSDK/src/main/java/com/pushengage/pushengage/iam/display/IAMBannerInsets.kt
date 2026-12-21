package com.pushengage.pushengage.iam.display

import android.app.Activity
import com.pushengage.pushengage.iam.PEIAMInsets
import com.pushengage.pushengage.iam.PEIAMInsetsProvider
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.iam.PEIAMMessageInfo
import com.pushengage.pushengage.iam.PEIAMPosition
import com.pushengage.pushengage.iam.model.IAMPosition
import kotlin.math.roundToInt

/** Holds the app's banner insets provider and turns its answer into pixels. */
internal object IAMBannerInsets {

    @Volatile
    var provider: PEIAMInsetsProvider? = null

    /**
     * Extra pixels a banner keeps from its own edge (top for TOP, bottom for BOTTOM). 0 without
     * a provider, for CENTER and FULL (the provider is not asked), for a negative value, or when
     * the provider throws. Capped at half of [availableHeightPx].
     */
    fun resolvePx(position: IAMPosition,
                  messageId: String?,
                  activity: Activity?,
                  density: Float,
                  availableHeightPx: Int): Int {
        val publicPosition = when (position) {
            IAMPosition.TOP -> PEIAMPosition.TOP
            IAMPosition.BOTTOM -> PEIAMPosition.BOTTOM
            else -> return 0
        }
        val current = provider ?: return 0
        if (activity == null) return 0
        // Nullable: a provider written in Java can still return null.
        val insets: PEIAMInsets? = try {
            current.insetsFor(PEIAMMessageInfo(messageId ?: "", publicPosition, activity))
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.IAM, "iam-insets-provider", e) { "In-app message insets provider threw; using the standard layout" }
            return 0
        }
        if (insets == null) return 0
        val dp = if (publicPosition == PEIAMPosition.TOP) insets.top else insets.bottom
        if (dp <= 0) return 0
        return minOf((dp * density).roundToInt(), maxOf(0, availableHeightPx) / 2)
    }
}
