package com.pushengage.PushNotificationDemo

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import com.pushengage.pushengage.PushEngage
import com.pushengage.pushengage.model.PENotificationOpenResult

/**
 * Example of `PushEngage.setNotificationOpenHandler` (sample-app only).
 *
 * Every tap is written to the event log (tag [LOG_TAG]); NotificationTapsActivity lists them.
 *
 * When the SDK did not open the link itself (manifest `com.pushengage.auto_handle_deeplink_url`
 * = false, built with `-PpeAutoHandleDeeplinkUrl=false`), the app navigates: the handler only
 * stores the route, and the next activity that resumes opens it. The handler runs while the app
 * is being launched, before its screens exist (here the splash screen would cover anything
 * started straight away), so storing the route and opening it from a resumed screen is the
 * pattern that works for taps that start the app and taps while it runs.
 */
object NotificationTapDemo {

    const val LOG_TAG = "NotificationTap"

    @Volatile
    private var pendingRoute: PENotificationOpenResult? = null

    fun register(app: Application) {
        PushEngage.setNotificationOpenHandler { result ->
            SdkEventLog.get().info(LOG_TAG, describe(result))
            if (!result.notificationAction.urlOpenedBySdk && result.notificationAction.url != null) {
                pendingRoute = result
            }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity is SplashActivity || activity is NotificationTargetActivity) return
                val route = pendingRoute ?: return
                pendingRoute = null
                activity.startActivity(NotificationTargetActivity.intent(activity, route))
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    fun describe(result: PENotificationOpenResult): String {
        val n = result.notification
        val a = result.notificationAction
        val what = if (a.actionId == null) "body" else "button ${a.actionId}"
        return buildString {
            append("$what tapped on \"${n.title}\" (tag ${n.tag})\n")
            append("url: ${a.url ?: "none"}, opened by SDK: ${a.urlOpenedBySdk}\n")
            if (n.additionalData.isNotEmpty()) append("data: ${n.additionalData}\n")
            if (n.actionButtons.isNotEmpty()) {
                append("buttons: ${n.actionButtons.joinToString { "${it.id}=${it.label}" }}")
            }
        }.trimEnd()
    }

    /** What the manifest switch is in this build (absent = true). */
    fun autoHandleSwitch(activity: Activity): String {
        val info = activity.packageManager.getApplicationInfo(activity.packageName,
                android.content.pm.PackageManager.GET_META_DATA)
        val value = info.metaData?.get("com.pushengage.auto_handle_deeplink_url")
        return value?.toString() ?: "not set (SDK opens links)"
    }
}
