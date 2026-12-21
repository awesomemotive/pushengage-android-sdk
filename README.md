<p align="center">
  <a href="https://www.pushengage.com">
    <img src="https://assetscdn.pushengage.com/site_assets/img/pushengage-logo.png" width="300" alt="PushEngage"/>
  </a>
</p>

<p align="center">
  <strong>Android Push Notification SDK</strong><br/>
  Add rich push notifications to your Android app in minutes.
</p>

<p align="center">
  <a href="https://jitpack.io/#awesomemotive/pushengage-android-sdk"><img src="https://jitpack.io/v/awesomemotive/pushengage-android-sdk.svg?style=flat-square" alt="JitPack"/></a>
  <a href="#"><img src="https://img.shields.io/badge/platform-Android%204.1%2B-brightgreen.svg?style=flat-square" alt="Platform"/></a>
  <a href="#"><img src="https://img.shields.io/badge/language-Java%20%7C%20Kotlin-blue.svg?style=flat-square" alt="Language"/></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-green.svg?style=flat-square" alt="License"/></a>
</p>

---

## Why PushEngage?

PushEngage is a complete push notification platform that supports **both web and mobile** from a single dashboard. Unlike using Firebase Cloud Messaging directly, PushEngage gives you a full marketing toolkit on top: audience segmentation, automated drip campaigns, A/B testing, analytics, and a no-code campaign builder that non-technical marketers can use.

**Key features of the Android SDK:**

- **Rich Notifications** -- images, action buttons, custom sounds, and large icons
- **In-App Messaging** -- banners, modals and full-screen messages designed on the dashboard and shown inside your app
- **Deep Linking** -- route users to specific activities or fragments
- **Android 13+ Permission Handling** -- built-in runtime permission request with callbacks
- **User Identification** -- tie subscribers to your own user IDs via `identify` / `logout`
- **Custom Event Tracking** -- send custom in-app events to trigger or exit campaign workflows
- **Audience Segmentation** -- static and dynamic segments based on user behavior
- **Triggered Campaigns** -- send notifications based on in-app events
- **Goal Tracking** -- measure conversion events tied to notifications
- **Price Drop & Inventory Alerts** -- e-commerce trigger notifications
- **Subscriber Attributes** -- store custom key-value data per subscriber
- **Notification Analytics** -- track views, clicks, and conversions from the PushEngage dashboard
- **Java & Kotlin** -- full support for both languages

---

## Installation

### Gradle (via JitPack)

**Step 1:** Add the JitPack repository and Google Services classpath.

If your project is not using [centralized repository declaration](https://docs.gradle.org/current/userguide/declaring_repositories.html#sub:centralized-repository-declaration), add the following to your root `build.gradle`:

```groovy
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // Add this line
        classpath "com.google.gms:google-services:4.3.10"
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}
```

If your project is using [centralized repository declaration](https://docs.gradle.org/current/userguide/declaring_repositories.html#sub:centralized-repository-declaration), add the following to your `settings.gradle`:

```groovy
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url 'https://jitpack.io' }
    }
}
```

And add the Google Services classpath to your project-level `build.gradle` (or `build.gradle.kts`):

```groovy
plugins {
    id 'com.google.gms.google-services' version '4.3.10' apply false
}
```

**Step 2:** Add the dependency and Firebase plugin to your app-level `build.gradle`:

```groovy
plugins {
    id 'com.android.application'
    id 'com.google.gms.google-services'
}

dependencies {
    implementation 'com.github.awesomemotive:pushengage-android-sdk:1.2.0'
    implementation platform('com.google.firebase:firebase-bom:26.1.1')
}
```

> **Note:** PushEngage uses Firebase Cloud Messaging for delivery. Make sure your `google-services.json` is in your app module.

---

## Quick Start

### 1. Initialize the SDK

Create a custom `Application` class and initialize PushEngage in `onCreate`:

**Kotlin:**

```kotlin
import com.pushengage.pushengage.PushEngage

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        PushEngage.Builder()
            .addContext(this)
            .setAppId("YOUR_APP_ID")
            .build()
    }
}
```

**Java:**

```java
import com.pushengage.pushengage.PushEngage;

public class MyApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();

        new PushEngage.Builder()
            .addContext(this)
            .setAppId("YOUR_APP_ID")
            .build();
    }
}
```

Then register the application class in your `AndroidManifest.xml`:

```xml
<application
    android:name=".MyApplication"
    ... >
    <!-- your activities -->
</application>
```

### 2. Request Notification Permission (Android 13+)

**Kotlin:**

```kotlin
PushEngage.requestNotificationPermission(this) { granted, error ->
    if (granted) {
        Log.d("PushEngage", "Permission granted, user subscribed!")
    } else {
        Log.d("PushEngage", "Permission denied")
    }
}
```

**Java:**

```java
PushEngage.requestNotificationPermission(this, new PushEngagePermissionCallback() {
    @Override
    public void onPermissionResult(boolean granted, Error error) {
        if (granted) {
            Log.d("PushEngage", "Permission granted, user subscribed!");
        } else {
            Log.d("PushEngage", "Permission denied");
            if (error != null) {
                Log.e("PushEngage", "Error: " + error.getMessage());
            }
        }
    }
});
```

The SDK automatically handles the permission request for Android 13+ and calls `PushEngage.subscribe()` when permission is granted. On earlier Android versions, notifications are enabled by default.

### 3. Check Permission Status

**Kotlin:**

```kotlin
val status = PushEngage.getNotificationPermissionStatus()
// Returns "granted" or "denied"
```

**Java:**

```java
String status = PushEngage.getNotificationPermissionStatus();
// Returns "granted" or "denied"
```

---

## API Overview

| Category | Methods |
|----------|---------|
| **Setup** | `Builder.addContext().setAppId().build()`, `setSmallIconResource`, `setBadgeCount`, `setFcmConfigErrorListener`, `getSdkVersion` |
| **Logging** | `setLogLevel`, `setLogHandler` (`enableLogging` is deprecated) |
| **Notification Taps** | `setNotificationOpenHandler` |
| **Permissions** | `requestNotificationPermission`, `getNotificationPermissionStatus` |
| **Subscription** | `subscribe`, `unsubscribe`, `getSubscriptionStatus`, `getSubscriptionNotificationStatus` |
| **User Identity** | `identify`, `logout`, `addProfileId` |
| **Subscriber Data** | `getSubscriberId`, `getSubscriberDetails`, `getDeviceTokenHash` |
| **Attributes** | `addSubscriberAttributes`, `setSubscriberAttributes`, `getSubscriberAttributes`, `deleteSubscriberAttributes` |
| **Segments** | `addSegment`, `removeSegment`, `addDynamicSegment` |
| **Events** | `sendTriggerEvent`, `sendGoal`, `trackEvent`, `addAlert` |
| **Campaigns** | `automatedNotification` (enable/disable) |
| **In-App Messaging** | `triggerIAMEvent`, `setIAMCustomActionHandler`, `setIAMInsetsProvider` |

Full API reference: [Android SDK Documentation](https://www.pushengage.com/api/mobile-sdk/android-sdk)

---

## SDK Methods

### Track Event

Track a custom event for the current subscriber. Custom events are used to trigger or exit workflows based on subscriber activity in your app, such as adding items to a cart, completing a purchase, or any custom action you define.

### Identify

Associate the current subscriber with one or more user-identifying fields so campaigns and segments can be personalized using your own first-party data. Valid keys are restricted to a fixed set of subscriber fields — `first_name`, `last_name`, `email`, `phone`, `gender`, `dob`, `language`, `profile_id`, `country`, `city`, `state`, `zip` — with String, Number, or Boolean values.

### Logout

Clear identifying fields from the current subscriber while keeping the device subscribed for push. Call this when the user signs out of your app to detach their PII from the push subscription. Passing `null` or an empty list removes the default PII set (`first_name`, `last_name`, `email`, `phone`, `gender`, `dob`, `profile_id`); pass a list of field names to scope the removal.

### Set Badge Count

Control the numeric badge associated with notifications the SDK builds afterwards. Pass `0` to clear the badge; pass a positive integer to set it. The value is applied via `NotificationCompat.Builder.setNumber(count)` and surfaces in the system long-press menu — negative values are coerced to `0`.

### Set FCM Config Error Listener

Register a callback that receives the SDK's configuration errors as they are detected: a missing, placeholder or unknown App ID, an inactive site, a rejected subscriber registration, a competing `FirebaseMessagingService`, and a mismatch between your app's local Firebase configuration and the one registered for your PushEngage site. Despite the name it is not limited to Firebase. `errorCode` is one of the `PEErrorCodes` constants and `message` is the same `[PE-nnnn]` text printed to logcat (see [Logging and troubleshooting](#logging-and-troubleshooting)); compare on `errorCode`, not the text. Each error is delivered once per app launch, and a listener registered late first receives the errors already reported. When a Firebase mismatch is detected at sync time, the SDK also skips the subscriber-add call so a permanently-undeliverable subscriber is not created on the server. Pass `null` to clear a previously-registered listener.

### Handling Notification Taps

Register a handler to hear about every tap on a PushEngage notification, on its body or on one of its action buttons. Set it in `Application.onCreate`:

```java
PushEngage.setNotificationOpenHandler(result -> {
    PENotification notification = result.getNotification();     // tag, title, body, launchUrl, additionalData, actionButtons
    PENotificationAction action = result.getNotificationAction(); // actionType (OPENED/TAKEN), actionId, url, urlOpenedBySdk
    if (!action.getUrlOpenedBySdk() && action.getUrl() != null) {
        // navigate to the screen for action.getUrl()
    }
});
```

- The handler is called on the main thread. A body tap has `actionType` `OPENED` and no `actionId`; a button tap has `TAKEN` and `actionId` `"action1"`, `"action2"`, and so on. `url` is the link the tap points at: for a body tap the notification's link, else its common link; for a button tap the button's own link, else the notification's common link (a button with neither has no `url`, even when the notification has a link).
- Taps that happen before a handler is set, such as the tap that started your app, are kept and delivered in order once you set one. They are kept in memory only: at most the latest 32, and none survive the app's process being killed, so set the handler early, in `Application.onCreate`.
- Click analytics are recorded as before. Sponsored notifications are always opened by the SDK and are not delivered to the handler.

**Who opens the link.** By default the SDK still opens the notification's link itself, as it does without a handler, and the handler gets `urlOpenedBySdk = true`. It opens a link of any kind, web or app link. The iOS SDK defaults the other way: it leaves links to the app unless `PushEngageAutoHandleDeeplinkURL` is set, and then opens only `http` and `https` links. If your app runs on both, set the switch on each platform rather than relying on the defaults. To open links yourself, add this to your app's `AndroidManifest.xml`, inside `<application>`:

```xml
<meta-data
    android:name="com.pushengage.auto_handle_deeplink_url"
    android:value="false" />
```

The SDK then only launches your app (with the `url` and `data` intent extras, as for a notification without a link) and the handler gets `urlOpenedBySdk = false`. The handler can run while your app is still being launched, before its first screen exists, so store the route in the handler and open it once your first screen is showing, as the example app's `NotificationTapDemo` does. Starting the target screen from the handler itself only works when your app is already running: on a cold start, a launcher or splash screen that opens your main screen puts it on top of the one the handler started.

---

## In-App Messaging

The SDK includes support for In-App Messaging, allowing you to display rich HTML messages to users within your app. Messages are designed and targeted on the PushEngage dashboard, and work without a push subscription or notification permission.

### Automatic Activity Tracking

The SDK automatically tracks your application's activities to display in-app messages at the appropriate time. The SDK handles:

- Activity lifecycle management
- Configuration changes (orientation, keyboard visibility, etc.)
- Proper display timing based on user's current context

No additional configuration is required to enable this functionality. The SDK automatically detects when activities are created, resumed, or destroyed, and will display in-app messages in the currently active activity.

### Triggering In-App Messages

To trigger an in-app message:

```java
// Simple trigger
PushEngage.triggerIAMEvent("event_name");

// Trigger with parameters
Map<String, Object> parameters = new HashMap<>();
parameters.put("param_key", "param_value");
PushEngage.triggerIAMEvent("event_name", parameters, new PushEngageResponseCallback() {
    @Override
    public void onSuccess(Object response) {
        Log.d(TAG, "Successfully triggered in-app message");
    }

    @Override
    public void onFailure(Integer errorCode, String errorMessage) {
        Log.e(TAG, "Failed to trigger in-app message: " + errorMessage);
    }
});
```

### Handling Custom Actions

To handle custom actions from in-app messages:

```java
PushEngage.setIAMCustomActionHandler(new IAMCustomActionHandler() {
    @Override
    public void onCustomAction(String actionId, Map<String, Object> parameters) {
        // "action" is the Action name entered for the button on the dashboard —
        // route on it. actionId is the button's internal key (e.g. "t04B05"),
        // generated by the dashboard; don't route on it.
        Object action = parameters.get("action");
        if ("open_offers".equals(action)) {
            // navigate to your offers screen
        }
    }
});
```

### Open URL Actions

Buttons with an **Open URL** action open `http`/`https` links in the external browser; a URL without a scheme is treated as `https`. Other schemes, including custom app deep links such as `myapp://…`, are not opened. To navigate inside your app, use a **Custom action** and route on `parameters.get("action")` in your handler.

### Keeping Banners Clear of Your Navigation

Top and bottom banner messages keep a 16dp margin from the system bars. If your app has its own bars at the screen edge, such as a bottom navigation bar, a toolbar or a mini player, set an insets provider so banners sit clear of them:

```java
// Fixed space on every screen
PushEngage.setIAMInsetsProvider(message -> new PEIAMInsets(0, 64));

// Or measure the current screen
PushEngage.setIAMInsetsProvider(message -> {
    View nav = message.getActivity().findViewById(R.id.bottom_nav);
    if (nav == null || !nav.isShown()) return PEIAMInsets.ZERO;
    float density = message.getActivity().getResources().getDisplayMetrics().density;
    // Leave out the bar's bottom padding: in an edge-to-edge app it is the system navigation
    // bar, which the SDK already keeps clear of.
    return new PEIAMInsets(0, Math.round((nav.getHeight() - nav.getPaddingBottom()) / density));
});
```

- The SDK asks the provider on the main thread right before each top or bottom banner appears, and again after a configuration change such as rotation. `message` carries the campaign's `messageId`, its `position` (`TOP` or `BOTTOM`) and the `activity` it is shown on.
- Return the extra space in dp, on top of the system bars and the 16dp margin. Only `top` is used for top banners and only `bottom` for bottom banners; add heights up for stacked bars.
- Center and full-screen messages never call the provider. Negative values count as 0, the space is capped at half the screen height, and a provider that throws is treated as 0.
- Pass `null` to remove the provider. Without one, banners are laid out exactly as before.

### Notification Permission Actions

In-App Message actions that request notification permission (Android 13+/API 33+) are fully self-contained: the SDK receives the permission result itself and automatically subscribes the user on grant. No `onRequestPermissionsResult` forwarding or other host-app code is required.

---

## Logging and troubleshooting

All SDK output goes to logcat under the `PushEngage` tag. You do not need to turn anything on:

- **Debuggable builds** log at `DEBUG`: initialization, sync, subscription, one line per HTTP request and response, and a setup checklist when the launch's first sync or registration result is known.
- **Release builds** log at `WARN`: only problems you need to act on. A correctly configured release app prints nothing.

Change the level before `build()`:

**Kotlin:**

```kotlin
import com.pushengage.pushengage.logging.PELogLevel

PushEngage.setLogLevel(PELogLevel.VERBOSE) // adds HTTP headers and bodies (redacted)
PushEngage.setLogLevel(PELogLevel.NONE)    // silences the SDK entirely
```

**Java:**

```java
import com.pushengage.pushengage.logging.PELogLevel;

PushEngage.setLogLevel(PELogLevel.VERBOSE); // adds HTTP headers and bodies (redacted)
PushEngage.setLogLevel(PELogLevel.NONE);    // silences the SDK entirely
```

`enableLogging(true)` still works and means `DEBUG`, but is deprecated. `enableLogging(false)` now restores the build default rather than silencing the SDK; use `PELogLevel.NONE` for that.

**Full logs on any build, without a rebuild** (useful on a release build or a customer's device), as long as the app does not call `setLogLevel` itself:

```bash
adb shell setprop log.tag.PushEngage VERBOSE   # then restart the app
adb logcat -s PushEngage
adb shell setprop log.tag.PushEngage ""        # back to the default
```

**Integration errors** print with a code, the fix, and a link to that code's entry in the error-code reference, for example with an App ID the server does not know:

```
E PushEngage: [PE-2001] App ID "0f3a9c2e-1b7d-4e8a-9c5f-2d6b8e1a4c70" was not found on PushEngage (HTTP 404).
E PushEngage:     Fix: Check the App ID matches Dashboard → Site Settings → Installation. Not retried until the next app launch.
E PushEngage:     Docs: https://www.pushengage.com/api/mobile-sdk/android/error-codes#PE-2001
```

Each error prints once per app launch, and again on every launch until it is fixed. The first digit of the code tells you where to look:

| Codes | Area |
|-------|------|
| 1xxx | App ID and setup: missing, placeholder or malformed App ID, API called before `build()` |
| 2xxx | The PushEngage server rejected the site or subscriber: unknown App ID, inactive site, rejected registration or sync, or the server could not be reached after retries |
| 3xxx | Device state: notification permission, notifications turned off, Google Play services, another `FirebaseMessagingService` receiving your push messages |
| 5xxx | Firebase configuration: `google-services.json` does not match the Sender ID or service account on your PushEngage dashboard, or Firebase rejected it |

The configuration errors among them also reach `setFcmConfigErrorListener` (see above); device and network states such as no connectivity, notification permission not granted or notifications turned off are logged only. FCM tokens, subscriber hashes, profile IDs, emails and phone numbers written with `+` are masked in every line at every level, and the standard personal fields (`phone`, `dob`, `first_name`, `last_name`, `gender` and common spellings) are masked by name. Other attribute values print as sent at VERBOSE, so use VERBOSE only while debugging and don't forward VERBOSE lines from a log handler to a remote service.

**Your own logger.** `setLogHandler` sends every SDK line, after level filtering and masking, to Timber, Crashlytics or any logger you use instead of logcat; pass `null` to go back to logcat:

```kotlin
PushEngage.setLogHandler { level, tag, message, throwable ->
    when (level) {
        PELogLevel.ERROR -> Timber.tag(tag).e(throwable, message)
        PELogLevel.WARN -> Timber.tag(tag).w(throwable, message)
        else -> Timber.tag(tag).d(throwable, message)
    }
}
```

**Contacting support?** Run `adb shell setprop log.tag.PushEngage VERBOSE`, restart the app, reproduce the problem and attach the `PushEngage` logcat lines. Tokens and hashes are already masked in them.

---

## Example Project

Check out the complete example app in the **`app/`** directory, demonstrating notification permissions, subscriber management, segments, and triggered campaigns. It also has a **Notification Taps** screen (build with `-PpeAutoHandleDeeplinkUrl=false` to let the app open links) and a **Banner Insets Demo** on the In-App Messaging screen.

---

## Documentation

- [Installation & Setup Guide](https://www.pushengage.com/documentation/android-push-notification-sdk-setup/) -- step-by-step setup with Firebase
- [Android SDK API Reference](https://www.pushengage.com/api/mobile-sdk/android-sdk) -- complete API docs
- [PushEngage Dashboard](https://app.pushengage.com) -- manage campaigns and analytics

---

## Requirements

| Requirement | Minimum |
|-------------|---------|
| Android | 4.1+ (API 16) |
| Target SDK | 34 |
| Firebase | Required (FCM for delivery) |
| Java | 11+ |
| Kotlin | 1.6+ |

---

## Support

Having trouble? We're here to help.

- **Issues & Bugs** -- [Open a GitHub issue](https://github.com/awesomemotive/pushengage-android-sdk/issues)
- **General Support** -- Contact us from your [PushEngage dashboard](https://app.pushengage.com) or email [care@pushengage.com](mailto:care@pushengage.com)

---

## License

MIT -- see [LICENSE](LICENSE) for details.
