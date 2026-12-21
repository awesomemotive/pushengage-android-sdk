# Changelog

All notable changes to the PushEngage Android SDK are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this
project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.2.0] - 2026-12-21

The SDK's logging has been rebuilt so that a misconfigured app tells you what is wrong, and
how to fix it, the first time you run it, without any code change. **Apps that never called
`enableLogging(true)` will now see SDK output in logcat**: the full DEBUG flow in debuggable
builds, and warnings and errors in release builds. A correctly configured release app prints
nothing. Call `PushEngage.setLogLevel(PELogLevel.NONE)` to silence the SDK entirely.

### Added
- **Log levels.** `PushEngage.setLogLevel(PELogLevel)`, with `PELogLevel.VERBOSE`, `DEBUG`,
  `INFO`, `WARN`, `ERROR` and `NONE`. Every line is printed under the single `PushEngage` tag,
  prefixed with the area it comes from (`[SYNC]`, `[IAM]`, `[NETWORK]`, …).
- **Raise the level on any build without a rebuild:** `adb shell setprop log.tag.PushEngage VERBOSE`
  (or `DEBUG`), then restart the app. A level set in code with `setLogLevel` takes precedence.
- **`PushEngage.setLogHandler(PushEngageLogHandler)`** routes every SDK line, after level
  filtering and redaction, to your own logger (Timber, Crashlytics, …). While a handler is set
  the SDK does not also print to logcat; pass `null` to restore logcat.
- **Integration errors with codes.** Problems you need to fix in your integration are printed
  as `[PE-nnnn] what happened`, followed by a `Fix:` line with the exact action and a `Docs:`
  line linking to that code's entry in the
  [error-code reference](https://www.pushengage.com/api/mobile-sdk/android/error-codes). Codes are grouped by where to
  look: 1xxx App ID and setup, 2xxx the server rejected the site or subscriber, 3xxx device
  state, 5xxx Firebase configuration. All codes are constants in `PEErrorCodes`. Each error
  prints once per app launch (2xxx codes once per App ID), not on every retry.
- **App ID checks at `build()`**: a missing App ID (PE-1001), a placeholder such as
  `YOUR_APP_ID` (PE-1002; it is not stored and nothing is sent to the server), and an App ID
  with characters no PushEngage App ID has, such as a space, a URL or quotes (PE-1004, a
  warning; the App ID is still used).
- **PE-1003** when a PushEngage API is called before `Builder.build()`, once per method. The
  call is still ignored, as before.
- **Device-state checks**: notification permission not granted on Android 13+ (PE-3001) or
  notifications switched off for the app (PE-3002), checked at `build()`; Google Play
  services unavailable when FCM cannot issue a token (PE-3003); and another
  `FirebaseMessagingService` in the merged manifest that receives push messages instead of
  PushEngage's (PE-3004), checked at `build()`. In release builds PE-3001, PE-3002 and
  PE-3003 log at DEBUG only, so they do not fill production logcat.
- **Setup checklist** at DEBUG, once per launch, as soon as the outcome of the launch's first
  sync is known: App ID, Firebase configured, FCM token, notifications enabled, site status,
  subscribed, and the sync result. If nothing has printed it 10 seconds after `build()` and a
  token request or sync is still in progress, it waits up to 20 seconds more for the result.
  If that checklist could only say "not attempted" (for example, notification permission not
  granted yet at `build()`), it prints once more for the launch's first real sync or
  registration result. Printed by default in debuggable builds; in release builds only if you
  raise the level.

### Changed
- **Default log level depends on the build:** DEBUG when the app is debuggable, WARN
  otherwise. Before, nothing printed until `enableLogging(true)` was called.
- **Integration errors print without opting in.** WARN and ERROR lines print in every build;
  only `setLogLevel(PELogLevel.NONE)` silences them.
- **`enableLogging(Boolean)` is deprecated.** Use `setLogLevel(...)`. `enableLogging(true)`
  now means DEBUG. `enableLogging(false)` now means "the build default", **not silent**: use
  `setLogLevel(PELogLevel.NONE)` for no output.
- **`enableLogging(true)` no longer turns on WebView remote debugging for in-app messages or
  the in-app message database summary at startup.** Both now need VERBOSE
  (`setLogLevel(PELogLevel.VERBOSE)` or the `setprop` override above), and remote debugging
  also needs a debuggable app. Once switched on, remote debugging stays on for the rest of the
  process.
- **HTTP logging follows the SDK level** and is printed under the `PushEngage` tag
  (`[NETWORK]` prefix) instead of OkHttp's own tag. DEBUG prints one line per request and one
  per response (method, URL, status, time, size); request and response headers and bodies
  print only at VERBOSE. `enableLogging(true)` used to print headers and bodies; it now prints
  the one-line form. FCM tokens, subscriber hashes and IDs, profile IDs, emails, phone numbers
  written with `+` and credential headers are masked in every line. The standard personal
  fields (`phone`, `dob`, `first_name`, `last_name`, `gender` and common spellings such as
  `phone_number`) are masked by field name. Other attribute values, including personal data
  stored under other names, print as sent at VERBOSE: use VERBOSE only while debugging, and do
  not forward VERBOSE lines from a log handler to a remote service.
- **`FcmConfigErrorListener` now receives configuration errors of every area**, not only
  Firebase ones: 1001–1004, 2001–2003, 2005, 3003, 3004 and 5001–5004. The name is kept for
  compatibility, and the existing constants `FCM_SENDER_ID_MISMATCH` (5001),
  `FCM_PROJECT_ID_MISMATCH` (5002), `FCM_LOCAL_CONFIG_INVALID` (5003) and
  `FCM_CONFIG_BOTH_MISMATCH` (5004) keep their names and values. Device and network states are
  logged but never delivered to the listener: PE-2004 (PushEngage unreachable after retries),
  PE-3001 (notification permission not granted) and PE-3002 (notifications switched off).
  PE-3003 (no Play services) is delivered only in debuggable builds.
- **Listener messages are now three lines**: `[PE-nnnn] what happened`, then `Fix:` and
  `Docs:` lines, the same text as logcat. Compare on `errorCode`, not on the message text.
- **Each listener error is delivered once per app launch** (per App ID for 2xxx codes). In
  particular 5001–5004, which used to fire on every sync, now fire once per launch, with
  messages that name both the local and the dashboard value.
- **Notification links open the way a link on a web page does.** `http` and `https` links
  open as before. Your app's own deep links (`myapp://…`) open in your app, even when another
  installed app claims the same scheme. Other links (`tel:`, `mailto:`, `sms:`, `market:`,
  another app's deep link) open in an app that accepts links from a browser; `tel:` only fills
  in the dialer, it never places a call. The notification's additional data (the `data` extra)
  now goes only to your own app, never to a browser or another app. `content:`, `file:`,
  `intent:`, `javascript:`, `data:` and `android-app:` links are no longer opened: your launch
  screen receives the URL in the `url` extra instead, as it does for a link no app can open,
  and a notification open handler gets `urlOpenedBySdk` false for that tap.
  A scheme written in capitals (`HTTPS://…`, `APP://…`) now opens like its lower-case form;
  before, it reached no app and only opened your launch screen.
- **A listener registered late** (for example by a Flutter or React Native wrapper after
  `build()`) first receives the most recent errors already reported in this launch (up to 32).
  The listener also fires when the log level is NONE.

### Fixed
- **A wrong or unknown App ID no longer fails silently.** When the server rejects sync or
  subscriber registration with a 4xx, the SDK reports it (PE-2001 App ID not found, PE-2005
  sync rejected, PE-2003 subscriber rejected) once per launch and does not retry that request
  within the launch; the next launch tries again and reports it again, so an app that missed
  the first launch, or a release build, still shows why push is not working. Nothing is
  stored on the device. A pending retry is dropped if the App ID changed meanwhile. Only a
  JSON response from the PushEngage API counts as a rejection: a 401, 403, 407, 408, 425 or
  429 (the API itself never answers 401 or 403), and any 4xx that is not the API's (an HTML or
  plain-text error page from a CDN, firewall, captive portal or proxy) are retried like a 5xx
  and never blamed on the App ID. A rejected sync is not sent again in that launch, even when
  the network comes back.
- **A site that is not active** (PE-2002) and **PushEngage unreachable after all retries**
  (PE-2004, a warning) are now reported; before, both failed silently.
- **The FCM token and subscriber hashes no longer appear in SDK logs at any level**,
  including HTTP request and response bodies.
- **App IDs are trimmed**, so an App ID pasted with a leading or trailing space or newline
  works.
- **No token-upgrade request before the device is registered.** A new FCM token on a fresh
  install (or with an App ID the server never accepted) used to send
  `subscriber/upgrade` with an empty subscriber hash and site ID 0, which the server rejected
  with HTTP 400. The token is now sent with the registration instead.
- **A placeholder App ID is no longer reported as missing afterwards.** After `build()`
  rejected a placeholder such as `YOUR_APP_ID` (PE-1002), the first sync reported PE-1001
  "App ID is missing" and the setup checklist said "missing"; both now refer to the rejected
  placeholder.
- **Retry timers no longer leak threads.** Each sync or registration retry started a thread
  that lived until the process died; retries now share one background thread.
- **An App ID changed since the last launch re-registers the device.** The first `build()` of
  a launch kept the previous site's subscriber, so no sync was sent, no error was shown and the
  old site's pushes still arrived. The SDK now marks the old site's subscriber unsubscribed on
  the server, clears the old site's cached state, logs "App ID changed", and syncs and
  registers with the new App ID. An App ID that 1.1.0 or earlier stored with
  surrounding whitespace is not treated as a change.
- **`unsubscribe()` is no longer undone by automatic registration.** An unsubscribe before the
  device had a subscriber is now remembered, and a sync (or a pending sync retry) no longer
  registers an unsubscribed device. If a registration already on its way completes after the
  unsubscribe, the SDK marks that new subscriber unsubscribed on the server. `subscribe()` still
  registers the user again.
- **Subscribing right after the permission prompt no longer reports a false PE-2003.** With no
  FCM token or site ID yet, `subscribe(activity, callback)` sent a `subscriber/add` with an empty
  token and site ID 0, which the API rejected, and the SDK printed PE-2003 for a correct
  integration. It now leaves the registration to the token and sync that follow the grant, so
  one registration goes out.
- **In-app message links with an upper-case scheme open.** An Open URL button whose link was
  written `HTTPS://…` passed the SDK's http/https check, but Android matches link schemes
  case-sensitively, so no browser picked it up and the tap only closed the message. The scheme
  is now lower-cased before the link opens, as push notification links already were.
- **A fast double tap on an in-app message button counts once.** A second tap that arrived
  before the message finished closing ran the button's action again (a second custom-action
  callback or a second browser launch) and reported a second click for one display. Each
  display now accepts one button action; later taps, and taps after the message has started
  closing, are ignored.
- **Notification clicks are no longer lost when the network looks connected but requests
  fail.** A click was saved for later only if the device was offline at the tap; on a DNS
  failure, captive portal, timeout or server error it was retried once and then dropped. A
  click that still fails after the retry is now queued and sent when connectivity changes. A
  click the PushEngage API rejects outright is still only logged, since sending it again would
  fail again.
- **A push with a 3-character accent colour (`F00`) is shown.** The API accepts 3- and
  6-character colours, but the SDK understood only 6, and a colour it could not read dropped
  the whole notification. A 3-character colour is now expanded (`F00` becomes `FF0000`), a
  leading `#` is accepted, and a colour that still cannot be read leaves the default colour
  instead of dropping the push.
- **No second sync or registration while the first sync is still on its way.** On a device
  that was not registered yet, a network change during the first sync (Android often reports
  several at startup) started a second sync, and with a valid App ID a second
  `subscriber/add`. A sync for the same App ID is no longer sent while one is waiting for its
  answer.
- **An in-app message's display duration now starts when the message appears**, not when its
  content starts loading. The message stays hidden while it loads (up to 0.8 seconds), so a
  5-second message used to be visible for only about 4.2 to 4.9 seconds. A rotation does not
  restart the timer.
- **A tall top or bottom banner no longer runs under the system bars.** In an edge-to-edge
  app (Flutter, or Android 15+ at targetSdk 35+), a bottom banner could reach under the status
  bar, where its close button cannot be tapped, and a top banner under the navigation bar.
  This was most visible with a large `setIAMInsetsProvider` value. The banner now stays between
  the bars, and content that does not fit scrolls.
- **A full-screen in-app message re-fits when the device rotates while it is shown**, in apps
  that handle rotation themselves (Flutter, React Native). It used to keep the old
  orientation's height: in landscape its buttons were below the screen edge, and back in
  portrait it covered only part of the screen.
- **A push that links into the app opens its screen every time.** After a push link
  cold-started the app, a later push with the same link only brought the app to the front on
  the screen that was last open, while the open handler still reported `urlOpenedBySdk: true`.
  Each tap now opens the linked screen on top, as a different link already did; the back
  stack is unchanged. Needs Android 10 or later; on Android 9 and older the same link still
  only brings the app to the front.
- **Minified apps built with Android Gradle plugin 9 no longer crash at launch.** R8 removed
  the constructor that WorkManager's database is created with, so the app closed at start
  with "Failed to create an instance of androidx.work.impl.WorkDatabase". The SDK's keep
  rules now keep the constructor of every Room database, the SDK's own included. Apps need no
  change of their own.
- **Apps built with Android Gradle plugin 9 and `shrinkResources true` get push again.** The
  resource shrinker removed the Firebase settings that the google-services plugin adds
  (`google_app_id` and others), so Firebase did not start ("Default FirebaseApp failed to
  initialize"), the app never got a push token and could not subscribe. Nothing crashed. The
  SDK now ships a resource keep file for these settings, the same list newer Firebase
  versions ship. Apps need no change of their own.

## [1.1.0] - 2026-12-06

### Added
- **Notification open handler.** `PushEngage.setNotificationOpenHandler` gives the app every tap
  on a notification or one of its action buttons: the notification's tag, title, body, link,
  additional data and buttons, plus what was tapped and the link it points at. Taps that happen
  before the handler is set, such as the tap that starts the app, are delivered once it is set.
  The SDK still opens notification links itself by default; set the manifest meta-data
  `com.pushengage.auto_handle_deeplink_url` to `false` to open them from the handler instead.
  Click analytics are unchanged, and sponsored notifications are always opened by the SDK.
- **Keep banners clear of your app's navigation.** `PushEngage.setIAMInsetsProvider`
  lets the app supply extra space for top and bottom banner in-app messages, so a bottom banner
  no longer has to cover a bottom navigation bar. The SDK asks it right before each banner
  appears and after rotation. Center and full-screen messages are unchanged, and without a
  provider banners are laid out exactly as before.

### Fixed
- **Notification taps keep working after the app was opened from a notification.** When the
  app was closed and the user opened it by tapping a notification that led into the app (your
  own deep link, or a notification without a link), every later notification tap only brought
  the app to the front: the link was not opened and the click was not counted, until the user
  swiped the app away. Each tap now runs in its own short-lived task, so it always opens its
  link and records the click.

## [1.0.1] - 2026-10-07

### Fixed
- **Offline notification tap crash.** Tapping the body of a notification while the device
  was offline crashed the SDK's background `:RegisterReceiverService` process with
  `SQLiteConstraintException: NOT NULL constraint failed: ClickRequest.action`, and that click
  was never reported. Body taps are now queued and reported with an empty action, the service
  stays alive until the queued click is written, and a click that cannot be tracked (no
  notification tag, or the queue write fails) is reported to the SDK's error log instead of
  crashing.
- **Click replay could crash the app at launch.** Re-sending clicks queued while offline ran on
  an unguarded background thread in the app's main process, on every connectivity change
  including the one delivered at SDK initialization. A database failure there is now reported
  to the SDK's error log instead of crashing the app.
- **In-app messages on devices without a working WebView.** Devices whose WebView provider is
  missing, disabled or mid-update threw while creating the message view and crashed the app.
  The message is now skipped and the queue moves on.
- **Offline clicks were counted twice.** A click queued while offline was re-sent once per
  connectivity broadcast and once per app process, so the dashboard showed two clicks for one
  tap. Replay now runs only in the app's main process, one pass at a time, sends each queued
  click once and deletes exactly that row when the server accepts it.
- **Action buttons acted on the wrong notification.** With two or more notifications with
  action buttons in the notification shade, tapping a button on an older one opened the newest
  notification's button URL, credited the click to the newest notification and dismissed it
  instead. Each notification's buttons now keep their own URL, tag and notification id.

### Security
- `NotificationService` is no longer exported. It is only ever started from inside the app,
  and the exported declaration let any installed app dismiss the host app's notifications and
  forge click analytics for its subscriber.

## [1.0.0] - 2026-09-29

### Added
- **In-App Messaging.** Design messages on the PushEngage dashboard and show them inside
  your app — no push subscription required.
  - Four layouts: top banner, bottom banner, center modal and full screen, rendered exactly
    as designed in the dashboard editor.
  - Show a message when the app opens (optionally after a delay) or when your app reports
    an event with `triggerIAMEvent(...)`, including conditions on the event's parameters.
  - Target messages with audience rules, segments and subscriber attributes, schedule start
    and end dates, and control how often each user sees them (one time, recurring or
    capped) and which shows first when several are eligible.
  - Button actions to open a URL, dismiss, or run a custom action in your app via
    `setIAMCustomActionHandler(...)`, which receives the dashboard's action name in
    `parameters["action"]`.
  - A "request notification permission" button that shows the system prompt and
    subscribes the user as soon as they allow it — no extra code in your app.
  - Impressions, clicks and closes reported to the dashboard, queued while offline and
    sent automatically when connectivity returns.
  - Works with edge-to-edge apps on Android 15 and later, and with React Native and
    Flutter apps that initialize the SDK after launch.

### Improved
- Works out of the box in apps minified with R8/ProGuard — the SDK now ships its own
  consumer rules, so no extra configuration is needed.

## [0.1.0] - 2026-06-05

### Added
- **User identification.** `identify(...)` links a subscriber to your own user fields
  (name, email, phone, profile ID and more), and `logout(...)` clears them while keeping
  the device subscribed.
- **Custom event tracking.** `trackEvent(...)` sends in-app actions such as add-to-cart or
  purchase, so they can start or stop workflow campaigns.
- **Notification badge count.** `setBadgeCount(...)` sets the number shown with
  notifications.
- **Firebase configuration check.** `setFcmConfigErrorListener(...)` alerts you when the
  app's Firebase project does not match your PushEngage site, so misconfigured builds are
  caught during integration.

## [0.0.6] - 2025-08-21

### Added
- Notification permission APIs: `requestNotificationPermission()` and
  `getNotificationPermissionStatus()`.
- Subscription control: `subscribe()`, `unsubscribe()`, `getSubscriptionStatus()`,
  `getSubscriptionNotificationStatus()` and `getSubscriberId()`.

### Improved
- Initialization auto-subscribes only when the notification permission allows it.

## [0.0.5] - 2024-06-05

### Added
- Trigger campaigns.
- Goal tracking.

## [0.0.4] - 2023-12-01

### Added
- Android 13 notification permission support.

### Improved
- General performance improvements.

## [0.0.3] - 2021-08-26

### Added
- Method overloads across the public API for simpler calls.

## [0.0.2] - 2021-08-25

### Added
- Initial release: push notifications for Android apps via Firebase Cloud Messaging.

[1.1.0]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/1.1.0
[1.0.0]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/1.0.0
[0.1.0]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.1.0
[0.0.6]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.0.6
[0.0.5]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.0.5
[0.0.4]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.0.4
[0.0.3]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.0.3
[0.0.2]: https://github.com/awesomemotive/pushengage-android-sdk/releases/tag/0.0.2
