package com.pushengage.pushengage.notificationhandling

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.pushengage.pushengage.Service.NotificationService
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import com.pushengage.pushengage.model.PEActionButton
import com.pushengage.pushengage.model.PENotification
import com.pushengage.pushengage.model.PENotificationAction
import com.pushengage.pushengage.model.PENotificationActionType
import com.pushengage.pushengage.model.PENotificationOpenResult
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.json.JSONArray
import java.math.BigDecimal
import java.util.UUID


internal class PENotificationHandlerActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A notification click can start a cold process in which build() never ran: read
        // the debuggable flag before the first log line so the build default level applies.
        PELog.init(applicationContext)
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
        if (TextUtils.isEmpty(url)) {
            //deepLink or url not available, app is launched with additional data. User can handle navigation in their launch screen.
            launchMainPackage(data, url)
            return false
        }
        try {
            // A notification payload URL is attacker-reachable (authored by the backend or
            // a dashboard user). Opening it with a bare ACTION_VIEW handed the notification's
            // data to any app registered for the scheme and could reach components that
            // never agreed to be opened from a link. A push link now gets exactly the power
            // of a link on a web page:
            //  - http/https: open as a browsable link. The data extra goes only to the
            //    host's own App Link handler, never to a browser or another app.
            //  - content:, file:, intent:, javascript:, data: and android-app: are never
            //    opened: a web page cannot open them either. The app is launched instead.
            //  - another scheme the host handles (its own deep links, e.g. app://...):
            //    open it inside the host's own package, with the data extra.
            //  - otherwise (tel:, mailto:, market:, another app's deep link): open it as a
            //    browsable link, like a browser does, so only apps that accept browser
            //    links are reached, and without the data extra.
            //  - nothing accepts it: launch the app with the URL, so the launch screen can
            //    handle navigation itself.
            // normalizeScheme(): Android matches intent-filter schemes case-sensitively, so
            // "HTTPS://…" or "APP://…" reached no browser and no host screen at all.
            val uri = Uri.parse(url).normalizeScheme()
            val scheme = uri.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                val i = Intent(Intent.ACTION_VIEW, uri)
                i.addCategory(Intent.CATEGORY_BROWSABLE)
                i.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                if (i.resolveActivity(packageManager)?.packageName == packageName) {
                    i.setPackage(packageName)
                    i.putExtra(PEConstants.DATA_EXTRA, Gson().toJson(data))
                    makeUnique(i)
                }
                startActivity(i)
                return true
            }
            if (scheme == null || scheme in NEVER_OPENED_SCHEMES) {
                PELog.d(PESubsystem.NOTIFICATION) {
                    if (scheme == null) "Notification URL has no scheme; launching the app with it so the launch screen can handle it"
                    else "Notification URLs with '$scheme:' are not opened; launching the app with the URL so the launch screen can handle it"
                }
                launchMainPackage(data, url)
                return false
            }
            val own = Intent(Intent.ACTION_VIEW, uri)
            own.setPackage(packageName)
            own.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            own.putExtra(PEConstants.DATA_EXTRA, Gson().toJson(data))
            makeUnique(own)
            if (own.resolveActivity(packageManager) != null) {
                startActivity(own)
                return true
            }
            // Not resolved first: on Android 11+ package visibility hides other
            // apps from resolveActivity, but startActivity still reaches them.
            val link = Intent(Intent.ACTION_VIEW, uri)
            link.addCategory(Intent.CATEGORY_BROWSABLE)
            link.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            try {
                startActivity(link)
                return true
            } catch (e: ActivityNotFoundException) {
                PELog.d(PESubsystem.NOTIFICATION) {
                    "No app opens '$scheme:' links; launching the app with the URL so the launch screen can handle it (add an intent-filter to open it directly)"
                }
                launchMainPackage(data, url)
            }
        } catch (e: Exception) {
            PELog.d(PESubsystem.NOTIFICATION, e) { "Could not open the notification URL; launching the app with it instead" }
            launchMainPackage(data, url)
        }
        return false
    }

    /**
     * Makes a link into the app open its screen on every tap. This activity runs in its own
     * task (taskAffinity=""), so a link that cold-starts the app becomes the root intent of
     * the app's task. A later tap on the same link then matches that root, and Android only
     * brings the task to the front on whatever screen is open (START_TASK_TO_FRONT), while
     * the open result still says the SDK opened the link. A unique identifier makes each tap
     * a different intent, so the screen opens on top, as it does for any other link. Android
     * 9 and older have no identifier and keep the old behaviour.
     */
    private fun makeUnique(link: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            link.identifier = UUID.randomUUID().toString()
        }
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
            PELog.wOnceInDebug(PESubsystem.NOTIFICATION, "open-result-action-buttons", e) {
                "Notification open result: could not read the action buttons; the result has none"
            }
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
            PELog.w(PESubsystem.NOTIFICATION, e) { "Launch main package: could not launch the app from the notification" }
        }
    }

    private companion object {
        /**
         * Schemes a notification URL never opens, even in the host: they read local or
         * other apps' data (content:, file:), target components directly (intent:,
         * android-app:) or run code (javascript:, data:). A browser does not open them from a
         * web page either.
         */
        val NEVER_OPENED_SCHEMES = setOf("content", "file", "intent", "android-app", "javascript", "data")
    }
}
