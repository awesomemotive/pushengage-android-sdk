package com.pushengage.pushengage.notificationhandling

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.pushengage.pushengage.Service.NotificationService
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PELogger
import com.pushengage.pushengage.model.PEActionButton
import com.pushengage.pushengage.model.PENotification
import com.pushengage.pushengage.model.PENotificationAction
import com.pushengage.pushengage.model.PENotificationActionType
import com.pushengage.pushengage.model.PENotificationOpenResult
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.json.JSONArray
import java.math.BigDecimal


internal class PENotificationHandlerActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Handle the new tap, not the one this activity was first started with.
        intent?.let { setIntent(it) }
        handleIntent()
    }

    /**
     * Handle navigation based on intent data
     */
    private fun handleIntent() {
        val tag = intent.getStringExtra(PEConstants.TAG_EXTRA)
        val url = intent.getStringExtra(PEConstants.URL_EXTRA)
        val data = intent.getSerializableExtra(PEConstants.DATA_EXTRA) as HashMap<String, String>?
        val action = intent.getStringExtra(PEConstants.ACTION_EXTRA)
        val id = intent.getIntExtra(PEConstants.ID_EXTRA, -1)

        val serviceIntent = Intent(this, NotificationService::class.java)
        serviceIntent.putExtra(PEConstants.TAG_EXTRA, tag)
        serviceIntent.putExtra(PEConstants.ID_EXTRA, id)
        serviceIntent.putExtra(PEConstants.ACTION_EXTRA, action)
        serviceIntent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        startService(serviceIntent)

        // Sponsored notifications are always opened by the SDK and never reach the app's
        // notification open handler (as on iOS). Otherwise the app's manifest decides who opens
        // the link: the SDK (default), or the app, from its handler.
        val sponsored = intent.getBooleanExtra(PEConstants.SPONSORED_EXTRA, false)
        if (sponsored) {
            openUrlOrLaunchApp(url, data)
        } else {
            val urlOpenedBySdk = if (PENotificationOpenDispatcher.autoHandleDeeplinkUrl(this)) {
                openUrlOrLaunchApp(url, data)
            } else {
                launchMainPackage(data, url)
                false
            }
            PENotificationOpenDispatcher.dispatch(buildOpenResult(tag, url, data, action, urlOpenedBySdk))
        }
        finish()
    }

    /**
     * Opens the notification's link, or launches the app with it when there is none or it
     * cannot be opened.
     * @return whether the link was opened
     */
    private fun openUrlOrLaunchApp(url: String?, data: HashMap<String, String>?): Boolean {
        if (!TextUtils.isEmpty(url)) {
            try {
                val i = Intent(Intent.ACTION_VIEW)
                i.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                i.data = Uri.parse(url)
                val gson = Gson()
                val data = gson.toJson(data)
                i.putExtra(PEConstants.DATA_EXTRA, data)
                startActivity(i)
                return true
            } catch (e: Exception) {
                PELogger.error("Handle navigation",e)
                launchMainPackage(data, url)
            }
        } else {
            //deepLink or url not available, app is launched with additional data. User can handle navigation in their launch screen.
            launchMainPackage(data, url)
        }
        return false
    }

    private fun buildOpenResult(tag: String?,
                                url: String?,
                                data: HashMap<String, String>?,
                                action: String?,
                                urlOpenedBySdk: Boolean): PENotificationOpenResult {
        val notification = PENotification(
                tag = tag,
                title = intent.getStringExtra(PEConstants.TITLE_EXTRA),
                body = intent.getStringExtra(PEConstants.BODY_EXTRA),
                launchUrl = intent.getStringExtra(PEConstants.LAUNCH_URL_EXTRA)?.takeIf { it.isNotEmpty() },
                additionalData = stringValues(data),
                actionButtons = parseActionButtons(intent.getStringExtra(PEConstants.ACTION_BUTTONS_EXTRA)))
        val actionId = action?.takeIf { it.isNotEmpty() }
        val notificationAction = PENotificationAction(
                actionType = if (actionId == null) PENotificationActionType.OPENED else PENotificationActionType.TAKEN,
                actionId = actionId,
                url = url?.takeIf { it.isNotEmpty() },
                urlOpenedBySdk = urlOpenedBySdk)
        return PENotificationOpenResult(notification, notificationAction)
    }

    /**
     * The additional data with every value as a string. The SDK reads the payload's `ad` JSON
     * into a map without checking value types, so a sender that puts in `{"count":5}` gives a
     * number, which reached the app's `Map<String, String>` as a ClassCastException. Values
     * that are not strings are given as their JSON text: `5`, `true`, `["a",1]`, `{"w":5}`,
     * `null`.
     */
    private fun stringValues(data: Map<*, *>?): Map<String, String> {
        if (data.isNullOrEmpty()) return emptyMap()
        // Keep nulls inside objects and write `<`, `=`, `&` as they are, so the text is the
        // JSON the sender wrote.
        val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
        val result = LinkedHashMap<String, String>()
        for ((key, value) in data) {
            if (key == null) continue
            result[key.toString()] = when (value) {
                is String -> value
                is Number, is Boolean -> plainNumbers(value).toString()
                else -> gson.toJson(plainNumbers(value))
            }
        }
        return result
    }

    /**
     * Gson reads every JSON number as a Double, so 5 arrives as 5.0, and a Double of 1e7 or
     * more prints in exponent form (`1.23456785E7`). Gives numbers back, also inside lists and
     * objects, in a form that prints as plain digits: `5`, `12345678.5`, `1234567890123456`.
     * A Double keeps only about 16 significant digits, so a longer number is already rounded.
     */
    private fun plainNumbers(value: Any?): Any? = when (value) {
        is Double -> if (value % 1.0 == 0.0 && Math.abs(value) < 9.0e18) value.toLong()
                     else BigDecimal(BigDecimal.valueOf(value).toPlainString())
        is Map<*, *> -> value.entries.associateTo(LinkedHashMap()) { (k, v) -> k to plainNumbers(v) }
        is List<*> -> value.map { plainNumbers(it) }
        else -> value
    }

    /** The payload's `ab` JSON; ids match the `action` analytics sends ("action1", ...). */
    private fun parseActionButtons(json: String?): List<PEActionButton> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val gson = Gson()
            val array = JSONArray(json)
            (0 until array.length()).map { i ->
                val button = gson.fromJson(array.getJSONObject(i).toString(), FCMPayloadModel.ActionButton::class.java)
                PEActionButton(id = PEConstants.ACTION_EXTRA + (i + 1),
                        label = button?.label,
                        url = button?.url?.takeIf { it.isNotEmpty() })
            }
        } catch (e: Exception) {
            PELogger.error("Notification open result: could not read the action buttons", e)
            emptyList()
        }
    }

    /**
     * Launch main package
     * @param data additionalData received in payload
     * @param url Deeplink/Notification url received in payload
     */
    private fun launchMainPackage(data: HashMap<String, String>?, url: String?) {
        try {
            val packageName = packageName
            val intent = applicationContext.packageManager.getLaunchIntentForPackage(packageName)
            intent?.putExtra(PEConstants.DATA_EXTRA, data)
            intent?.putExtra(PEConstants.URL_EXTRA, url)
            applicationContext.startActivity(intent)
        } catch (e: Exception) {
            PELogger.error("Launch main package", e)
        }
    }

}
