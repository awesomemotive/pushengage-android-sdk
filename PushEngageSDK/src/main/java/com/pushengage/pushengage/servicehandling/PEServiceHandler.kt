package com.pushengage.pushengage.servicehandling

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.gson.Gson
import com.pushengage.pushengage.Database.ChannelEntity
import com.pushengage.pushengage.Database.DaoInterface
import com.pushengage.pushengage.PushEngage
import com.pushengage.pushengage.R
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.helper.PEUtilities
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import com.pushengage.pushengage.model.request.ErrorLogRequest
import com.pushengage.pushengage.model.request.FetchRequest
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest
import com.pushengage.pushengage.model.response.ChannelResponseModel
import com.pushengage.pushengage.model.response.FetchResponse
import com.pushengage.pushengage.model.response.NetworkResponse
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.util.Timer
import java.util.TimerTask

internal interface PEServiceHandlerType {
    /**
     * API call to Update Subscriber status based on Notification Permission
     *
     * @param updateSubscriberStatusRequest
     */
    fun updateSubscriberStatus(updateSubscriberStatusRequest: UpdateSubscriberStatusRequest)
    /**
     * API call to fetch notification channel information
     *
     * @param channelId Notification channel id
     * @param notificationManager Object of notification manager
     * @param notificationBuilder Object of builder
     * @param payload FCM payload
     * @param completion Callback for completion handling
     */
    fun getChannelInfo(channelId: String,
                       notificationManager: NotificationManager,
                       notificationBuilder: NotificationCompat.Builder,
                       payload: FCMPayloadModel,
                       completion: (isDefault: Boolean)->Unit)

    /**
     * API call to fetch sponsored notifications
     *
     * @param fetchRequest Request model
     * @param channelId Notification channel id
     * @param id Notification id
     * @param isRetry Is it a retry call
     * @param sendNotification Callback for completion handling
     */
    fun getSponsoredNotificationInfo(fetchRequest: FetchRequest,
                  channelId: String,
                  id: Int,
                  isRetry: Boolean,
                  sendNotification: (payload: FCMPayloadModel, isSponsored: Boolean)->Unit)

    /**
     * API call to track notification views
     *
     * @param tag Notification tag
     * @param isRetry Is this a retry call
     */
    fun trackNotificationViewed(tag: String?, isRetry: Boolean)
}
internal class PEServiceHandler(private val context: Context,
                                private val pePrefs: PEPrefs,
                                private val gson: Gson,
                                private val daoInterface: DaoInterface): PEServiceHandlerType {

    private val className = this::class.java.simpleName

    override fun getChannelInfo(channelId: String,
                                notificationManager: NotificationManager,
                                notificationBuilder: NotificationCompat.Builder,
                                payload: FCMPayloadModel,
                                completion: (isDefault: Boolean)->Unit) {
        val channelResponseCall = RestClient.getBackendCdnClient(context).getChannelInfo(pePrefs.siteKey, channelId)
        channelResponseCall.enqueue(object : Callback<ChannelResponseModel> {
            override fun onResponse(call: Call<ChannelResponseModel>, response: Response<ChannelResponseModel>) {
                // This callback runs on the host's main thread. A 2xx body may be empty
                // (HTTP 204 -> null body) or lack channel_id; building the Room row from it
                // used to produce a null @NonNull primary key, and the insert threw
                // SQLiteConstraintException, crashing the host app on every push with this
                // channel. Validate first, and contain any failure by falling back to the
                // default channel instead of throwing out of the callback.
                val data = response.body()?.data
                if (!response.isSuccessful || data == null) {
                    completion(true)
                    return
                }
                try {
                    PELog.v(PESubsystem.NOTIFICATION) { "Channel Information: ${data.options?.importance}" }
                    // Key the row by the requested channelId, never the server-returned id:
                    // a mismatch stored the row under a different key, so getChannel(ci) stayed
                    // null and every push re-fetched and fell back to the default channel.
                    val channelEntity = ChannelEntity(
                            channelId,
                            data.channelName ?: "",
                            data.channelDescription ?: "",
                            data.groupId?.toString() ?: "",
                            data.groupName ?: "",
                            data.options?.importance ?: "",
                            data.options?.sound ?: "",
                            data.options?.soundFile ?: "",
                            data.options?.vibration ?: "",
                            data.options?.vibrationPattern?.toString() ?: "",
                            data.options?.ledColor ?: "",
                            data.options?.ledColorCode ?: "",
                            "",
                            data.options?.badges ?: false,
                            data.options?.lockScreen ?: ""
                    )
                    daoInterface.insert(channelEntity)
                    completion(false)
                } catch (e: Exception) {
                    PELog.wOnce(PESubsystem.NOTIFICATION, "channel-store", e) { "Could not store the settings of notification channel '$channelId'; its pushes use the default channel" }
                    completion(true)
                }
            }

            override fun onFailure(call: Call<ChannelResponseModel>, t: Throwable) {
                completion(true)
            }
        })
    }

    override fun trackNotificationViewed(tag: String?, isRetry: Boolean) {
        val headerMap = hashMapOf("referer" to "https://pushengage.com/service-worker.js")
        val device = if(context.resources.getBoolean(R.bool.is_tablet)) {
            PEConstants.TABLET
        } else {
            PEConstants.MOBILE
        }

        val notificationViewResponseCall = RestClient.getAnalyticsClient(context.applicationContext, headerMap)
                .notificationView(pePrefs.hash, tag, PEConstants.ANDROID, device, PushEngage.getSdkVersion(), PEUtilities.getTimeZone())

        notificationViewResponseCall.enqueue(object : Callback<NetworkResponse> {
            override fun onResponse(call: Call<NetworkResponse>, response: Response<NetworkResponse>) {
                if (response.isSuccessful) {
                    val genericResponse = response.body()
                    PELog.v(PESubsystem.NOTIFICATION) { "Notification View API Success" }
                } else {
                    if (!isRetry) {
                        Timer().schedule(object : TimerTask() {
                            override fun run() {
                                // An uncaught throw here dies on the Timer thread and crashes
                                // the host; contain the retry.
                                try { trackNotificationViewed(tag, true) }
                                catch (e: Throwable) { PELog.d(PESubsystem.NOTIFICATION, e) { "trackNotificationViewed retry failed" } }
                            }
                        }, PEConstants.RETRY_DELAY.toLong())
                    } else {
                        handleErrorResponse(tag, gson.toJson(response.body()), PEConstants.VIEW_COUNT_TRACKING_FAILED)
                        PELog.d(PESubsystem.NOTIFICATION) { "Notification View API Failure: HTTP ${response.code()}" }
                    }
                }
            }

            override fun onFailure(call: Call<NetworkResponse>, t: Throwable) {
                if (!isRetry) {
                    Timer().schedule(object : TimerTask() {
                        override fun run() {
                            try { trackNotificationViewed(tag, true) }
                            catch (e: Throwable) { PELog.d(PESubsystem.NOTIFICATION, e) { "trackNotificationViewed retry failed" } }
                        }
                    }, PEConstants.RETRY_DELAY.toLong())
                } else {
                    handleErrorResponse(tag, t.message, PEConstants.VIEW_COUNT_TRACKING_FAILED)
                    PELog.d(PESubsystem.NOTIFICATION, t) { "Notification View API Failure" }
                }
            }
        })
    }

    override fun getSponsoredNotificationInfo(fetchRequest: FetchRequest,
                  channelId: String,
                  id: Int,
                  isRetry: Boolean,
                  sendNotification: (payload: FCMPayloadModel, isSponsored: Boolean)->Unit) {
        val addRecordsResponseCall = RestClient.getBackendClient(context.applicationContext).fetch(fetchRequest)
        addRecordsResponseCall.enqueue(object : Callback<FetchResponse> {
            override fun onResponse(call: Call<FetchResponse>, response: Response<FetchResponse>) {
                if (response.isSuccessful) {
                    handleSuccessfulResponse(response.body(), channelId, id, sendNotification)
                } else if (response.code() != 404 && !isRetry) {
                    scheduleRetry(fetchRequest, channelId, id, sendNotification)
                } else if (response.code() != 404) {
                    handleErrorResponse(fetchRequest?.tag, gson.toJson(response.body()), PEConstants.NOTIFICATION_REFETCH_FAILED)
                }
            }

            override fun onFailure(call: Call<FetchResponse>, t: Throwable) {
                if (!isRetry) {
                    scheduleRetry(fetchRequest, channelId, id, sendNotification)
                } else {
                    handleErrorResponse(fetchRequest?.tag, t.message, PEConstants.NOTIFICATION_REFETCH_FAILED)
                }
            }
        })
    }

    private fun handleSuccessfulResponse(fetchResponse: FetchResponse?,
                                         channelId: String,
                                         id: Int,
                                         sendNotification: (payload: FCMPayloadModel, isSponsored: Boolean)->Unit) {
        fetchResponse?.data?.let { data ->
            try {
                val json = gson.toJson(data)
                val payloadPOJO = gson.fromJson(json, FCMPayloadModel::class.java)
                payloadPOJO?.channelId = channelId
                payloadPOJO?.notificationId = id
                // The fetched content has no `rf`; mark it so its taps are handled as sponsored.
                payloadPOJO?.reFetch = "1"
                val notificationManagerCompat = NotificationManagerCompat.from(context.applicationContext)
                if (notificationManagerCompat.areNotificationsEnabled()) {
                    trackNotificationViewed(payloadPOJO.tag, false)
                }
                sendNotification(payloadPOJO, true)
            } catch (e: Exception) {
                PELog.wOnce(PESubsystem.NOTIFICATION, "sponsored-process", e) { "Could not process a fetched sponsored push payload; that notification is not shown" }
            }
        }
    }

    private fun scheduleRetry(fetchRequest: FetchRequest,
                              channelId: String,
                              id: Int,
                              sendNotification: (payload: FCMPayloadModel, isSponsored: Boolean)->Unit) {
        Timer().schedule(object : TimerTask() {
            override fun run() {
                try { getSponsoredNotificationInfo(fetchRequest, channelId, id, true, sendNotification) }
                catch (e: Throwable) { PELog.wOnce(PESubsystem.NOTIFICATION, "sponsored-retry", e) { "Retrying the sponsored push fetch failed; that notification is not shown" } }
            }
        }, PEConstants.RETRY_DELAY.toLong())
    }

    private fun handleErrorResponse(tag: String?, error: String?, errorName: String) {
        val errorLogRequest = ErrorLogRequest().apply {
            app = PEConstants.ANDROID_SDK
            name = errorName
            data = Data(tag, pePrefs.hash, PEConstants.MOBILE, PEUtilities.getTimeZone(), error)
        }
        PEUtilities.addLogs(context.applicationContext, className, errorLogRequest)
    }

    override fun updateSubscriberStatus(updateSubscriberStatusRequest: UpdateSubscriberStatusRequest) {
        updateSubscriberStatusRequest.deviceTokenHash = pePrefs.hash
        val updateSubscriberStatusResponseCall = RestClient.getBackendClient(context.applicationContext).updateSubscriberStatus(updateSubscriberStatusRequest)
        updateSubscriberStatusResponseCall.enqueue(object : Callback<NetworkResponse?> {
            override fun onResponse(call: Call<NetworkResponse?>, response: Response<NetworkResponse?>) {
                if(response.isSuccessful) {
                    pePrefs.setIsNotificationDisabled(updateSubscriberStatusRequest.isUnSubscribed)
                } else {
                    PELog.d(PESubsystem.SUBSCRIBE) { "Update Subscriber Status API Failure: HTTP ${response.code()}" }
                }
            }

            override fun onFailure(call: Call<NetworkResponse?>, t: Throwable) {
                PELog.d(PESubsystem.SUBSCRIBE, t) { "Update Subscriber Status API Failure" }
            }
        })
    }

}