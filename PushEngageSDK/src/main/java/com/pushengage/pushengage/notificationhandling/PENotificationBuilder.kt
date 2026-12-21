package com.pushengage.pushengage.notificationhandling

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Color
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.Builder
import com.google.gson.Gson
import com.pushengage.pushengage.R
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.model.PENotificationPriority
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.json.JSONArray
import org.json.JSONException


internal interface PENotificationBuilderType {
    /**
     * Create notification builder from payload
     * @param payload FCM payload received
     * @param additionalData Map of additional data
     */
    fun createNotificationBuilder(payload: FCMPayloadModel,
                                  additionalData: HashMap<String, String>?) : Builder
    /**
     * Set notification icons and images
     * @param payload FCM payload received
     * @param notificationBuilder Object of notification builder
     * @param completion Callback for completion
     */
    fun setNotificationImages(payload: FCMPayloadModel,
                              notificationBuilder: Builder,
                              completion: ()->Unit)
}

internal class PENotificationBuilder(private val context: Context,
                                     private val gson: Gson,
                                     private val prefs: PEPrefs,
                                     private val imageLoader: PENotificationImageLoaderType = PENotificationImageLoader(context)): PENotificationBuilderType {
    private val className = this::class.java.simpleName

    override fun createNotificationBuilder(payload: FCMPayloadModel,
                                           additionalData: HashMap<String, String>?) : Builder {
        val channelId = getChannelId(payload)
        val notificationBuilder = Builder(context, channelId)
                .setAutoCancel(true)

        createClickPendingIntent(payload, additionalData, notificationBuilder)
        createActionButtons(payload, notificationBuilder, additionalData)
        setContentTitleAndText(payload, notificationBuilder)
        setSmallIcon(payload, notificationBuilder)
        setAccentColor(payload, notificationBuilder)
        setNotificationPriority(payload, notificationBuilder)
        setGroupKey(payload, notificationBuilder)
        setBadgeCount(notificationBuilder)

        return notificationBuilder
    }

    /**
     * Apply the badge count set via PushEngage.setBadgeCount(int). Android has no
     * system numeric badge API, so the value is only surfaced in the launcher
     * long-press shortcut menu.
     */
    private fun setBadgeCount(notificationBuilder: Builder) {
        val badgeCount = prefs.badgeCount
        if (badgeCount > 0) {
            notificationBuilder.setNumber(badgeCount)
        }
    }

    override fun setNotificationImages(payload: FCMPayloadModel,
                                       notificationBuilder: Builder, completion: ()->Unit) {
        imageLoader.setNotificationImages(payload, notificationBuilder, completion)
    }

    /**
     * Get channelId from payload
     * @param payload FCM payload received
     */
    private fun getChannelId(payload: FCMPayloadModel): String {
        val channelId = payload.channelId
        return if (channelId.isNullOrEmpty()) PEConstants.DEFAULT_CHANNEL_ID else channelId
    }

    /**
     * Create notification click PendingIntent from payload
     * @param payload FCM payload
     * @param additionalData Map of additional data
     */
    private fun createClickPendingIntent(payload: FCMPayloadModel,
                                         additionalData: HashMap<String, String>?,
                                         notificationBuilder: Builder) {
        val clickIntent = Intent(context, PENotificationHandlerActivity::class.java)

        if (!payload.url.isNullOrEmpty()) {
            clickIntent.putExtra(PEConstants.URL_EXTRA, payload.url)
        } else if (!payload.commonUrl.isNullOrEmpty()) {
            clickIntent.putExtra(PEConstants.URL_EXTRA, payload.commonUrl)
        }

        if (!payload.tag.isNullOrEmpty()) {
            clickIntent.putExtra(PEConstants.TAG_EXTRA, payload.tag)
        }

        clickIntent.putExtra(PEConstants.DATA_EXTRA, additionalData)
        clickIntent.putExtra(PEConstants.ID_EXTRA, payload.notificationId)
        putOpenResultExtras(clickIntent, payload)

        val clickPendingIntent = payload.notificationId?.let { id ->
            PendingIntent.getActivity(context.applicationContext,
                    id,
                    clickIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        }
        notificationBuilder.setContentIntent(clickPendingIntent)
    }

    /**
     * Create notification action buttons from payload
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun createActionButtons(payload: FCMPayloadModel,
                                    notificationBuilder: Builder,
                                    additionalData: HashMap<String, String>?) {
        val actionButtonsJSON = payload.actionButtons

        if (!actionButtonsJSON.isNullOrEmpty()) {
            try {
                val jsonArray = JSONArray(actionButtonsJSON)
                for (i in 0 until jsonArray.length()) {
                    val jsonObject = jsonArray.getJSONObject(i)
                    val actionButton = gson.fromJson(jsonObject.toString(), FCMPayloadModel.ActionButton::class.java)

                    val actionButtonIntent = createActionIntent(payload, actionButton, i, additionalData)
                    val actionButtonsPendingIntent = PendingIntent.getActivity(
                            context.applicationContext,
                            1200 + i,
                            actionButtonIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    val iconResourceId = getActionButtonIconResourceId(actionButton.icon)
                    //action button icons are not available from Android 7(API level 24) onwards
                    notificationBuilder.addAction(iconResourceId, actionButton.label, actionButtonsPendingIntent)
                }
            } catch (e: JSONException) {
                PELog.wOnce(PESubsystem.NOTIFICATION, "action-buttons", e) { "The push payload's action buttons are malformed; the remaining buttons are skipped" }
            }
        }
    }

    /**
     * Create notification action buttons from payload
     * @param payload FCM payload
     * @param actionButton Object having info about action button
     * @param index Index of action button
     * @param additionalData Map of additional data
     */
    private fun createActionIntent(payload: FCMPayloadModel,
                                   actionButton: FCMPayloadModel.ActionButton,
                                   index: Int,
                                   additionalData: HashMap<String, String>?) : Intent {
        val actionButtonIntent = Intent(context, PENotificationHandlerActivity::class.java)
        // Android matches PendingIntents on request code and intent action/data, not extras. The
        // button request codes are shared (1200 + index), so a per-notification action keeps each
        // notification's buttons separate; otherwise FLAG_UPDATE_CURRENT lets the newest
        // notification overwrite the tag, URL and id of every older one still in the shade.
        actionButtonIntent.action = "${context.packageName}.pushengage.ACTION_BUTTON.${payload.notificationId}.$index"
        if(!actionButton.url.isNullOrEmpty()) {
            actionButtonIntent.putExtra(PEConstants.URL_EXTRA, actionButton.url)
        } else if(!payload.commonUrl.isNullOrEmpty()) {
            actionButtonIntent.putExtra(PEConstants.URL_EXTRA, payload.commonUrl)
        }
        actionButtonIntent.putExtra(PEConstants.DATA_EXTRA, additionalData)
        actionButtonIntent.putExtra(PEConstants.TAG_EXTRA, payload.tag)
        actionButtonIntent.putExtra(PEConstants.ACTION_EXTRA, PEConstants.ACTION_EXTRA + (index + 1))
        actionButtonIntent.putExtra(PEConstants.ID_EXTRA, payload.notificationId)
        putOpenResultExtras(actionButtonIntent, payload)
        return actionButtonIntent
    }

    /**
     * What PENotificationHandlerActivity needs, beyond the tap's own extras, to tell the app's
     * notification open handler about the tap: the notification's content and whether it is
     * sponsored. A payload that asks for a re-fetch (`rf` = 1) is a sponsored notification.
     */
    private fun putOpenResultExtras(intent: Intent, payload: FCMPayloadModel) {
        intent.putExtra(PEConstants.TITLE_EXTRA, payload.title)
        intent.putExtra(PEConstants.BODY_EXTRA, payload.body)
        intent.putExtra(PEConstants.LAUNCH_URL_EXTRA,
                if (!payload.url.isNullOrEmpty()) payload.url else payload.commonUrl)
        intent.putExtra(PEConstants.ACTION_BUTTONS_EXTRA, payload.actionButtons)
        intent.putExtra(PEConstants.SPONSORED_EXTRA, payload.reFetch.equals("1", ignoreCase = true))
    }

    /**
     * Retrieve action button icon from app resources
     * @param iconName Name of icon
     */
    private fun getActionButtonIconResourceId(iconName: String?): Int {
        if (iconName.isNullOrEmpty()) return 0
        return try {
            val resources: Resources = context.applicationContext.resources
            resources.getIdentifier(iconName, "drawable", context.applicationContext.packageName)
        } catch (e: Exception) {
            PELog.d(PESubsystem.NOTIFICATION, e) { "Retrieve action button icon failed; using no icon" }
            return 0
        }
    }

    /**
     * Set notification title and text
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun setContentTitleAndText(payload: FCMPayloadModel,
                                       notificationBuilder: Builder) {
        if (!payload.title.isNullOrEmpty()) {
            notificationBuilder.setContentTitle(payload.title)
        }
        if (!payload.body.isNullOrEmpty()) {
            notificationBuilder.setContentText(payload.body)
        }
    }

    /**
     * Set notification small icon
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun setSmallIcon(payload: FCMPayloadModel, notificationBuilder: Builder) {
        try {
            val resources: Resources = context.applicationContext.resources
            var icon = if (payload.smallIcon.isNullOrEmpty())
                prefs.smallIconResource
            else
                payload.smallIcon

            var smallIconResourceId = resources.getIdentifier(
                    icon,
                    "drawable", context.applicationContext.packageName)
            //if small icon name is invalid, set it from prefs
            if(smallIconResourceId == 0) {
                smallIconResourceId = resources.getIdentifier(prefs.smallIconResource, "drawable", context.applicationContext.packageName)
            }
            notificationBuilder.setSmallIcon(smallIconResourceId)
        } catch (e: Exception) {
            notificationBuilder.setSmallIcon(R.drawable.ic_stat_notification_default)
        }
    }

    /**
     * Set notification accent color. The API accepts 3- and 6-character hex colours
     * ("F00", "FF0000"); Color.parseColor understands only #RRGGBB and #AARRGGBB, so a
     * 3-digit value is expanded first. A value that still does not parse keeps the default
     * colour: its IllegalArgumentException used to drop the whole notification (QA #60).
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun setAccentColor(payload: FCMPayloadModel, notificationBuilder: Builder) {
        val accent = payload.accentColor
        if (accent.isNullOrEmpty()) return
        var hex = accent.trim().removePrefix("#")
        if (hex.length == 3) hex = hex.map { "$it$it" }.joinToString("")
        try {
            notificationBuilder.color = Color.parseColor("#$hex")
        } catch (e: IllegalArgumentException) {
            PELog.d(PESubsystem.NOTIFICATION) { "Push accent colour '$accent' is not a colour; using the default" }
        }
    }

    /**
     * Set notification priority
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun setNotificationPriority(payload: FCMPayloadModel, notificationBuilder: Builder) {
        try {
            when (payload.priority) {
                PENotificationPriority.HIGH.priority -> notificationBuilder.priority = NotificationCompat.PRIORITY_MAX
                PENotificationPriority.MIN.priority -> notificationBuilder.priority = NotificationCompat.PRIORITY_MIN
                else -> notificationBuilder.priority = NotificationCompat.PRIORITY_DEFAULT
            }
        } catch (e: Exception) {
            notificationBuilder.priority = NotificationCompat.PRIORITY_DEFAULT
        }
    }

    /**
     * Set notification group key
     * @param payload FCM payload
     * @param notificationBuilder Object of NotificationCompat.Builder
     */
    private fun setGroupKey(payload: FCMPayloadModel, notificationBuilder: Builder) {
        // NotificationCompat.Builder.setGroup only stores the key, so nothing here can throw.
        val groupKey = payload.groupKey
        if (!groupKey.isNullOrEmpty()) {
            notificationBuilder.setGroup(groupKey)
        }
    }

}