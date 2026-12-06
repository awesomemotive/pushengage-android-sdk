package com.pushengage.pushengage.model

/**
 * One tap on a PushEngage notification, passed to
 * [com.pushengage.pushengage.Callbacks.PushEngageNotificationOpenHandler].
 */
class PENotificationOpenResult(
    /** The notification that was tapped. */
    val notification: PENotification,
    /** What was tapped and where it points. */
    val notificationAction: PENotificationAction
) {
    override fun toString(): String =
        "PENotificationOpenResult(notification=$notification, notificationAction=$notificationAction)"
}

/** The content of a tapped notification, as it was sent. */
class PENotification(
    /** The notification's ID in PushEngage. */
    val tag: String?,
    val title: String?,
    val body: String?,
    /**
     * The notification's link (not a button's): its own link, or else its common link, the
     * link a body tap opens. Null if it has neither.
     */
    val launchUrl: String?,
    /**
     * The additional data sent with the notification; empty if there is none. Values that were
     * not strings in the payload are given as their JSON text (`5`, `true`, `["a"]`).
     */
    val additionalData: Map<String, String>,
    /** The notification's action buttons, in the order they are shown. */
    val actionButtons: List<PEActionButton>
) {
    override fun toString(): String =
        "PENotification(tag=$tag, title=$title, body=$body, launchUrl=$launchUrl, " +
            "additionalData=$additionalData, actionButtons=$actionButtons)"
}

/** An action button on a notification. */
class PEActionButton(
    /** "action1" for the first button, "action2" for the second, and so on. */
    val id: String,
    val label: String?,
    /** The button's own link, or null if it has none (a tap then uses the notification's common link, if any). */
    val url: String?
) {
    override fun toString(): String = "PEActionButton(id=$id, label=$label, url=$url)"
}

/** What a tap did. */
class PENotificationAction(
    /** [PENotificationActionType.OPENED] for the notification body, [PENotificationActionType.TAKEN] for a button. */
    val actionType: PENotificationActionType,
    /** The tapped button's [PEActionButton.id], or null for a tap on the body. */
    val actionId: String?,
    /**
     * The link this tap points at. For a body tap, the notification's link, else its common
     * link. For a button tap, the button's own link, else the notification's common link: a
     * button with neither has no link, even when the notification's body has one.
     */
    val url: String?,
    /**
     * True if the SDK already opened [url], so the app must not navigate to it again. False
     * when the app's manifest sets `com.pushengage.auto_handle_deeplink_url` to false (the app
     * opens links itself), when there is no link, or when the SDK could not open it.
     */
    val urlOpenedBySdk: Boolean
) {
    override fun toString(): String =
        "PENotificationAction(actionType=$actionType, actionId=$actionId, url=$url, urlOpenedBySdk=$urlOpenedBySdk)"
}

enum class PENotificationActionType {
    /** The notification body was tapped. */
    OPENED,
    /** An action button was tapped. */
    TAKEN
}
