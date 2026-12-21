package com.pushengage.pushengage.core

import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.gson.Gson
import com.pushengage.pushengage.Database.DaoInterface
import com.pushengage.pushengage.Database.PERoomDatabase
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEAppId
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import com.pushengage.pushengage.model.request.FetchRequest
import com.pushengage.pushengage.model.request.UpgradeSubscriberRequest
import okhttp3.ResponseBody
import org.json.JSONObject
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

internal class PEFirebaseMessagingService : FirebaseMessagingService() {
    private val TAG = "PEFirebaseMsgService"
    private var additionalData: HashMap<String, String>? = null
    private var prefs: PEPrefs? = null
    private val gson = Gson()
    private var peRoomDatabase: PERoomDatabase? = null
    private var daoInterface: DaoInterface? = null

    override fun onCreate() {
        super.onCreate()
        // A push can start a cold process in which Builder.build() has not run yet.
        PELog.init(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        PELog.v(PESubsystem.NOTIFICATION) { "From: " + message.from }
        initializeDependencies()
        setPayloadInPreferences(message)

        if (hasDataPayload(message)) {
            PELog.v(PESubsystem.NOTIFICATION) { "RemoteMessage data payload: " + message.data }
        }
        try {
            val jsonObject = (message.data as? Map<*, *>?)?.let { JSONObject(it) }
            val payload: FCMPayloadModel = gson.fromJson(jsonObject?.toString(), FCMPayloadModel::class.java)
            val originalChannelId = payload.channelId
            val isDefaultChannel = originalChannelId.isNullOrEmpty()
            val resolvedChannelId = if (originalChannelId.isNullOrEmpty()) PEConstants.DEFAULT_CHANNEL_ID else originalChannelId
            additionalData = gson.fromJson(payload.additionalData, HashMap::class.java) as? HashMap<String, String>?
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            if (notificationManager != null) {
                prefs?.let { prefs ->
                    daoInterface?.let {daoInterface ->
                    val peNotificationManager: PENotificationManagerType = PENotificationManager(this, payload, additionalData, gson, prefs, daoInterface, notificationManager)
                    val notificationBuilder = peNotificationManager.createNotificationBuilder()

                    val areNotificationsEnabled: Boolean = areNotificationsEnabled()
                    peNotificationManager.determineNotificationSubscriberChanges(areNotificationsEnabled)
                    processPayloadData(areNotificationsEnabled, payload, resolvedChannelId, isDefaultChannel, peNotificationManager, notificationBuilder)
                } }

            }
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.NOTIFICATION, "fcm-onMessageReceived", e) { "Could not process a received push; that notification is not shown" }
        }
    }

    override fun onNewToken(token: String) {
        upgradeToken(token)
    }

    /**
     * Initialize PE SharedPreferences
     */
    private fun initializeDependencies() {
        prefs = PEPrefs(this)
        peRoomDatabase = PERoomDatabase.getDatabase(applicationContext)
        daoInterface = peRoomDatabase?.daoInterface()
    }

    /**
     * Set payload in PE SharedPreferences
     *
     * @param remoteMessage FCM payload received
     */
    private fun setPayloadInPreferences(remoteMessage: RemoteMessage) {
        prefs?.payload = remoteMessage.data.toString()
    }

    /**
     * Check for data field in payload
     * @param remoteMessage FCM payload received
     */
    private fun hasDataPayload(remoteMessage: RemoteMessage): Boolean {
        return remoteMessage.data.isNotEmpty()
    }

    /**
     * Check if notifications are enabled or not
     */
    private fun areNotificationsEnabled(): Boolean {
        val notificationManagerCompat = NotificationManagerCompat.from(applicationContext)
        return notificationManagerCompat.areNotificationsEnabled()
    }

    /**
     * Process FCM payload
     * @param areNotificationsEnabled whether notifications are enabled or not
     * @param resolvedChannelId channel id to use downstream (sentinel if payload had none)
     * @param isDefaultChannel true if the original payload omitted channelId — signals that no
     *                         channel-fetch API call should be made; the OS default channel is used
     */
    private fun processPayloadData(areNotificationsEnabled: Boolean,
                                   payload: FCMPayloadModel,
                                   resolvedChannelId: String,
                                   isDefaultChannel: Boolean,
                                   peNotificationManager: PENotificationManagerType,
                                   notificationBuilder: NotificationCompat.Builder) {
        if (!payload.reFetch.isNullOrEmpty() && payload.reFetch.equals("1", ignoreCase = true)) {
            val fetchRequest = FetchRequest(payload.tag, payload.postbackData)

            payload.notificationId?.let { notificationId ->
                peNotificationManager.getSponsoredNotificationInfo(fetchRequest, resolvedChannelId, notificationId, false) { fetchedPayload: FCMPayloadModel, isSponsored: Boolean ->
                    sendNotification(fetchedPayload, isSponsored, resolvedChannelId, isDefaultChannel, peNotificationManager, notificationBuilder)
                }
            }

        } else {
            if (areNotificationsEnabled) {
                peNotificationManager.trackNotificationViewed(payload.tag, false)
            }
            sendNotification(payload, false, resolvedChannelId, isDefaultChannel, peNotificationManager, notificationBuilder)
        }
    }

    /**
     * Create and show a simple notification containing the received FCM message.
     * @param payload FCM payload received
     * @param isSponsored is sponsored one
     * @param resolvedChannelId channel id to bind the notification to
     * @param isDefaultChannel true when the original payload had no channelId — skip API fetch
     */
    private fun sendNotification(payload: FCMPayloadModel,
                                 isSponsored: Boolean,
                                 resolvedChannelId: String,
                                 isDefaultChannel: Boolean,
                                 peNotificationManager: PENotificationManagerType,
                                 notificationBuilder: NotificationCompat.Builder) {
        try {
            peNotificationManager.setChannelInformation(resolvedChannelId, payload, isDefaultChannel, notificationBuilder, false)
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.NOTIFICATION, "fcm-sendNotification", e) { "Could not post a received push; that notification is not shown" }
        }
    }

    /**
     * API call to upgrade token when new token is generated.
     *
     * Only for an existing subscriber: on a fresh install (or with an App ID the server never
     * accepted) there is no subscriber hash and no site ID, and the upgrade was sent as
     * `{"device_token_hash":"","site_id":0}` with an empty App ID header, which the API
     * answers with a 400. Nothing is lost by skipping it: `PushEngage.subscribe()` asks
     * Firebase for the token on every build(), stores it, and the registration
     * (subscriber/add) sends it.
     *
     * @param token
     */
    private fun upgradeToken(token: String) {
        val prefs = PEPrefs(this)
        this.prefs = prefs
        val appId = prefs.siteKey
        if (appId.isNullOrBlank() || PEAppId.isPlaceholder(appId) ||
            prefs.hash.isNullOrEmpty() || (prefs.siteId ?: 0L) == 0L) {
            PELog.d(PESubsystem.FCM) { "onNewToken: not registered yet; the token is sent with the next registration" }
            return
        }
        PELog.d(PESubsystem.FCM) { "onNewToken: upgrading subscriber with new FCM token" }
        var upgradeSubscriberRequest = UpgradeSubscriberRequest()
        val subscription = upgradeSubscriberRequest.Subscription(token, prefs.projectId)
        upgradeSubscriberRequest = UpgradeSubscriberRequest(prefs.hash, subscription, prefs.siteId)
        val addRecordsResponseCall = RestClient.getBackendClient(applicationContext).upgradeSubscriber(upgradeSubscriberRequest)
        addRecordsResponseCall.enqueue(object : Callback<ResponseBody?> {
            override fun onResponse(call: Call<ResponseBody?>, response: Response<ResponseBody?>) {
                PELog.d(PESubsystem.SUBSCRIBE) { "upgradeSubscriber response: ${response.code()} ${if (response.isSuccessful) "success" else "failed"}" }
                if (response.isSuccessful) {
                    prefs.setDeviceToken(token)
                }
            }

            override fun onFailure(call: Call<ResponseBody?>, t: Throwable) {
                PELog.d(PESubsystem.SUBSCRIBE, t) { "upgradeSubscriber failed" }
            }
        })
    }
}