package com.pushengage.pushengage.helper;

public class PEConstants {
    public static final String SDK_VERSION = "1.2.0";

    public static final String PROD = "PRODUCTION";
    public static final String STG = "STAGING";

    public static final String BASE = "BASE";
    public static final String BASE_CDN = "BASE_CDN";
    public static final String TRIGGER = "TRIGGER";
    public static final String LOG = "LOG";
    public static final String ANALYTICS = "ANALYTICS";

    public static final String WEEKLY_SYNC_DATA = "WEEKLY_SYNC_DATA";
    public static final String DAILY_SYNC_DATA = "DAILY_SYNC_DATA";

    public static final String MOBILE = "mobile";
    public static final String TABLET = "tablet";
    public static final String ANDROID_SDK = "android-sdk";
    public static final String ANDROID = "android";

    public static final String RECORD_SUBSCRIPTION_FAILED = "recordSubscriptionFailed";
    public static final String NOTIFICATION_REFETCH_FAILED = "notificationRefetchFailed";
    public static final String VIEW_COUNT_TRACKING_FAILED = "viewCountTrackingFailed";
    public static final String CLICK_COUNT_TRACKING_FAILED = "clickCountTrackingFailed";

    public static final String ACTIVE = "active";
    public static final String SITE_NOT_ACTIVE = "Site not active";
    public static final String USER_NOT_SUBSCRIBED = "User not subscribed";
    public static final String VALID = "VALID";
    public static final String NETWORK_ISSUE = "Internet Not Available";

    public static final Integer RETRY_DELAY = 60000;

    public static final String DEFAULT_CHANNEL_ID = "Default Channel";
    public static final String DEFAULT_CHANNEL_NAME = "Default Channel";
    // Headroom below the platform per-package channel cap (5000 on Android 12L+). The SDK
    // refuses to create further server-chosen channels past this, so a hostile backend
    // cannot drive the host package over the OS limit (audit finding: unbounded channels).
    public static final int MAX_NOTIFICATION_CHANNELS = 4500;

    public static final String STG_BASE_CDN_URL = "https://staging-dexter.pushengage.com/p/v1/";
    public static final String STG_BASE_URL = "https://staging-dexter.pushengage.com/p/v1/";
    public static final String STG_ANALYTICS_URL = "https://staging-dexter.pushengage.com/p/v1/";
    public static final String STG_TRIGGER_URL = "https://x9dlvh1zcg.execute-api.us-east-1.amazonaws.com/beta/streams/staging-trigger/records/";
    public static final String STG_LOG_URL = "https://notify.pushengage.com/v1/";

    // In-App Messaging base host (metadata + campaigns + analytics all live here).
    // Distinct from the notification CDN above — IAM is served from its own host.
    public static final String STG_IAM_URL = "https://staging-dexter2.pushengage.com/p/v1/";
    // Production IAM is served by the clients API host, not the notification CDN.
    public static final String PROD_IAM_URL = "https://clients-api.pushengage.com/p/v1/";

    public static final String PROD_BASE_CDN_URL = "https://dexter-cdn.pushengage.com/p/v1/";
    public static final String PROD_BASE_URL = "https://clients-api.pushengage.com/p/v1/";
    public static final String PROD_ANALYTICS_URL = "https://noti-analytics.pushengage.com/p/v1/";
    public static final String PROD_TRIGGER_URL = "https://m4xrk918t5.execute-api.us-east-1.amazonaws.com/beta/streams/production_triggers/records/";
    public static final String PROD_LOG_URL = "https://notify.pushengage.com/v1/";

    // Intent extras
    public static final String URL_EXTRA = "url";
    public static final String TAG_EXTRA = "tag";
    public static final String DATA_EXTRA = "data";
    public static final String ID_EXTRA = "id";
    public static final String ACTION_EXTRA = "action";
    // Carried to PENotificationHandlerActivity only, to build the notification open result.
    // Prefixed so they cannot collide with extras the host app reads from its own intents.
    public static final String TITLE_EXTRA = "pe_title";
    public static final String BODY_EXTRA = "pe_body";
    public static final String LAUNCH_URL_EXTRA = "pe_launch_url";
    public static final String ACTION_BUTTONS_EXTRA = "pe_action_buttons";
    public static final String SPONSORED_EXTRA = "pe_sponsored";

    // AndroidManifest <meta-data> key: false = the app opens notification links itself
    // (from its notification open handler); absent or true = the SDK opens them.
    public static final String AUTO_HANDLE_DEEPLINK_URL_META_DATA = "com.pushengage.auto_handle_deeplink_url";

    // In-App Messaging Constants
    public static final String IAM_SYNC_WORK = "IAM_SYNC_WORK";
    public static final String IAM_ANALYTICS_SYNC_WORK = "IAM_ANALYTICS_SYNC_WORK";

    // Default In-App Messaging Trigger Events
    public static final String IAM_TRIGGER_APP_OPEN = "app_open";
    public static final String IAM_TRIGGER_APP_RESUME = "app_resume";
    public static final String IAM_TRIGGER_SESSION_START = "session_start";

    // In-App Messaging Action Parameters
    public static final String IAM_PARAM_URL = "url";
    public static final String IAM_PARAM_ACTION_ID = "id";
    public static final String IAM_PARAM_ACTION = "action";

    // IAM API relative paths (appended to the discovered/base host, which already
    // ends in /p/v1/). The metadata endpoint is fetched from the BASE_CDN host;
    // campaigns/analytics use the hosts the metadata response advertises.
    public static final String IAM_PATH_METADATA = "iam/campaigns/metadata";
    public static final String IAM_PATH_CAMPAIGNS = "iam/campaigns";
    public static final String IAM_PATH_ANALYTICS = "iam/campaigns/analytics";
}
