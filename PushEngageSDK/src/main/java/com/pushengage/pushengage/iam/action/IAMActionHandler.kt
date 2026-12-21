package com.pushengage.pushengage.iam.action

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.pushengage.pushengage.Callbacks.PushEngagePermissionCallback
import com.pushengage.pushengage.permissionhandling.PEPermissionFragment
import com.pushengage.pushengage.permissionhandling.PEPermissionHelperActivity
import com.pushengage.pushengage.iam.model.IAMAction
import com.pushengage.pushengage.iam.model.IAMActionType
import com.pushengage.pushengage.iam.network.IAMJson
import com.pushengage.pushengage.iam.util.IAMScalarString
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PERedactor
import com.pushengage.pushengage.logging.PESubsystem
import org.json.JSONObject

/**
 * Handles different types of actions for in-app messages
 */
internal class IAMActionHandler(private val activity: Activity) {

    private var customActionHandler: IAMCustomActionHandler? = null
    private var permissionResultCallback: IAMPermissionResultCallback? = null

    /**
     * Sets a handler for custom actions
     */
    fun setCustomActionHandler(handler: IAMCustomActionHandler) {
        customActionHandler = handler
    }

    /**
     * Sets a callback for permission results
     */
    fun setPermissionResultCallback(callback: IAMPermissionResultCallback) {
        PELog.v(PESubsystem.IAM) { "IAMActionHandler: Setting permission result callback" }
        permissionResultCallback = callback
    }

    /**
     * Handles an action based on its type
     */
    fun handleAction(action: IAMAction, actionId: String): Boolean {
        return when (action.type) {
            IAMActionType.OPEN_URL -> handleUrlAction(action, actionId)
            IAMActionType.REQUEST_NOTIFICATION_PERMISSION -> handleNotificationPermissionAction(actionId)
            IAMActionType.CUSTOM -> handleCustomAction(actionId, action)
            IAMActionType.DISMISS -> true // Dismiss is handled by the display manager
        }
    }

    /**
     * Handles opening URLs
     */
    private fun handleUrlAction(action: IAMAction, actionId: String): Boolean {
        try {
            val parameters = action.parameters
            if (parameters == null || !parameters.containsKey("url")) {
                PELog.wOnceInDebug(PESubsystem.IAM, "iam-action-url-invalid", null) {
                    "An in-app message link button has no URL; the tap did nothing"
                }
                return false
            }

            val urlObj = parameters["url"]
            PELog.v(PESubsystem.IAM) { "URL parameter found: $urlObj (${urlObj?.javaClass?.name})" }
            
            // Extract the URL string regardless of type (handles both String and JSONObject)
            val url = urlObj?.toString() ?: ""
            if (url.isEmpty()) {
                PELog.wOnceInDebug(PESubsystem.IAM, "iam-action-url-invalid", null) {
                    "An in-app message link button has an empty URL; the tap did nothing"
                }
                return false
            }
            
            PELog.v(PESubsystem.IAM) { "Attempting to open URL: $url" }

            // Validate URL
            val uri = Uri.parse(url)
            if (uri.scheme == null) {
                // If no scheme is provided, default to https
                PELog.v(PESubsystem.IAM) { "No scheme in URL, defaulting to https" }
                val updatedUrl = "https://$url"
                return openUrlWithIntent(updatedUrl, actionId)
            } else if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) {
                PELog.wOnceInDebug(PESubsystem.IAM, "iam-action-url-invalid", null) {
                    "An in-app message link uses the unsupported scheme '${uri.scheme}' (only http and https open); the tap did nothing"
                }
                return false
            }

            // Open the validated URL
            return openUrlWithIntent(url, actionId)
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.IAM, "iam-action-url-open", e) { "An in-app message link could not be opened" }
            return false
        }
    }

    /**
     * Opens a URL with an Intent
     */
    private fun openUrlWithIntent(url: String, actionId: String): Boolean {
        // Deliberately no resolveActivity() pre-check. From Android 11 (API 30)
        // package-visibility filtering makes resolveActivity() return null for
        // ACTION_VIEW unless the app declares a matching <queries> element, so the
        // check reported "no browser" on every modern device even when one existed.
        // Attempting the launch and catching ActivityNotFoundException is both
        // accurate and the documented approach.
        return try {
            // normalizeScheme(): Android matches intent-filter schemes case-sensitively, so a
            // campaign link written "HTTPS://…" (accepted by the case-insensitive check above)
            // reached no browser at all. Same fix as the push click path.
            val uri = Uri.parse(url).normalizeScheme()
            // Query, fragment and userinfo are dropped: links can carry tokens there (full URL at VERBOSE above).
            PELog.d(PESubsystem.IAM) { "Opening in-app message link: ${PERedactor.urlForLog(url, hostOnly = false)}" }

            // FLAG_ACTIVITY_NEW_TASK is required: the message may already be
            // dismissed, or the host may hand us a non-Activity context.
            // CATEGORY_BROWSABLE: the URL is campaign-authored, so it may only resolve to
            // apps that opted in to handling web link-outs, not to any activity that happens
            // to match the URI.
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            // A device state (no browser installed or enabled), not something the host can fix.
            PELog.d(PESubsystem.IAM, e) {
                "An in-app message link could not be opened: no app on this device handles ${PERedactor.urlForLog(url, hostOnly = false)}"
            }
            false
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.IAM, "iam-action-url-open", e) { "An in-app message link could not be opened" }
            false
        }
    }

    /**
     * Handles notification permission requests
     */
    private fun handleNotificationPermissionAction(actionId: String): Boolean {
        PELog.v(PESubsystem.IAM) { "IAMActionHandler: handleNotificationPermissionAction called with actionId=$actionId" }
        return try {
            if (Build.VERSION.SDK_INT >= 33) { // Android 13 (TIRAMISU) is API level 33
                val permissionState = androidx.core.content.ContextCompat.checkSelfPermission(
                    activity,
                    "android.permission.POST_NOTIFICATIONS"
                )

                if (permissionState == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    // Permission is already granted
                    PELog.d(PESubsystem.IAM) { "IAMActionHandler: Notification permission already granted" }
                    return true
                }

                // Self-contained request: the SDK's own fragment (for
                // ComponentActivity/FragmentActivity hosts) or invisible helper
                // activity receives the system result ITSELF and auto-subscribes
                // on grant. A raw ActivityCompat.requestPermissions against the
                // host activity delivered the result to the host's
                // onRequestPermissionsResult, which silently went nowhere unless
                // the app remembered to forward it to the SDK.
                val relay = PushEngagePermissionCallback { granted, _ ->
                    PELog.d(PESubsystem.IAM) {
                        "IAMActionHandler: Notification permission ${if (granted) "granted" else "denied"}"
                    }
                    permissionResultCallback?.onPermissionResult(
                        NOTIFICATION_PERMISSION_REQUEST_CODE, granted
                    )
                }
                if (activity is androidx.activity.ComponentActivity) {
                    PEPermissionFragment.requestPermission(activity, relay)
                } else {
                    PEPermissionHelperActivity.requestPermission(activity, relay)
                }
                return true
            } else {
                // For older versions, no runtime permission needed
                PELog.d(PESubsystem.IAM) { "IAMActionHandler: Runtime notification permission not required for this Android version" }
                return true
            }
        } catch (e: Exception) {
            PELog.wOnce(PESubsystem.IAM, "iam-action-permission", e) {
                "An in-app message permission button could not request the notification permission"
            }
            false
        }
    }

    /**
     * Handles custom actions by delegating to the handler
     */
    private fun handleCustomAction(actionId: String, action: IAMAction): Boolean {
        val handler = customActionHandler
        if (handler == null) {
            PELog.wOnce(PESubsystem.IAM, "iam-custom-action-handler-missing", null) {
                "An in-app message button with a custom action was tapped (\"$actionId\"), but no handler " +
                    "is set, so the tap did nothing. Fix: call PushEngage.setIAMCustomActionHandler(...) " +
                    "at startup, e.g. in Application.onCreate."
            }
            return false
        }

        try {
            // Scalars go out as text, so the RN/Flutter bridges (which stringify
            // whatever they receive) and native consumers all see the same value
            // iOS delivers: a campaign's {"discount": 20} is "20", not Gson's
            // Double "20.0".
            val parameters = action.parameters?.let { IAMScalarString.normalizeValues(it) } ?: emptyMap()
            handler.onCustomAction(actionId, parameters)
            return true
        } catch (e: Exception) {
            PELog.w(PESubsystem.IAM, e) {
                "Your IAMCustomActionHandler.onCustomAction threw for action \"$actionId\"; the SDK caught it"
            }
            return false
        }
    }

    /** For log lines: no query string or fragment (they can carry tokens), at most 200 chars. */
    companion object {
        /**
         * Request code for notification permission
         */
        const val NOTIFICATION_PERMISSION_REQUEST_CODE = 100
        
        /**
         * Creates an IAMAction from a JSON object
         */
        @JvmStatic
        fun createActionFromJson(actionJson: JSONObject): IAMAction? {
            return try {
                // Parse via Gson so the wire values and their legacy alternates
                // declared on IAMActionType apply (a manual valueOf() would only
                // accept enum constant names).
                val action = IAMJson.gson.fromJson(actionJson.toString(), IAMAction::class.java)
                @Suppress("SENSELESS_COMPARISON")
                if (action == null || action.type == null) {
                    // Never the raw action JSON at WARN: it is campaign content (URLs, custom data).
                    if (!actionJson.isNull("type") && actionJson.optString("type").isNotBlank()) {
                        // A type added by a newer backend (forward compatibility), not a fault.
                        PELog.d(PESubsystem.IAM) {
                            "An in-app message button has an action type this SDK does not know " +
                                "('${actionJson.optString("type").take(50)}'); the tap does nothing"
                        }
                    } else {
                        PELog.wOnceInDebug(PESubsystem.IAM, "iam-action-type", null) {
                            "An in-app message button has no action type; the tap did nothing"
                        }
                    }
                    return null
                }
                action
            } catch (e: Exception) {
                PELog.wOnceInDebug(PESubsystem.IAM, "iam-action-parse", e) {
                    "An in-app message button action could not be read; the tap did nothing"
                }
                null
            }
        }
    }
} 