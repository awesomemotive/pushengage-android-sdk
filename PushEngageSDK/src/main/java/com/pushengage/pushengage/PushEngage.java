package com.pushengage.pushengage;

import static kotlin.io.TextStreamsKt.readText;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.activity.ComponentActivity;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import com.google.android.gms.tasks.OnCompleteListener;
import com.google.android.gms.tasks.OnFailureListener;
import com.google.android.gms.tasks.Task;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.installations.FirebaseInstallationsException;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener;
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler;
import com.pushengage.pushengage.iam.PEIAMInsets;
import com.pushengage.pushengage.iam.PEIAMInsetsProvider;
import com.pushengage.pushengage.iam.display.IAMBannerInsets;
import com.pushengage.pushengage.Callbacks.PushEngageNotificationOpenHandler;
import com.pushengage.pushengage.model.PENotificationOpenResult;
import com.pushengage.pushengage.notificationhandling.PENotificationOpenDispatcher;
import com.pushengage.pushengage.Callbacks.PushEngageResponseCallback;
import com.pushengage.pushengage.Callbacks.PushEngagePermissionCallback;
import com.pushengage.pushengage.internal.subscriber.PESubscriberFieldsHandler;
import com.pushengage.pushengage.iam.action.IAMCustomActionHandler;
import com.pushengage.pushengage.iam.controller.IAMController;
import com.pushengage.pushengage.iam.controller.IAMControllerFactory;
import com.pushengage.pushengage.iam.controller.IAMControllerImpl;
import com.pushengage.pushengage.iam.display.IAMDisplayManager;
import com.pushengage.pushengage.iam.display.IAMDisplayManagerImpl;
import com.pushengage.pushengage.iam.util.IAMScalarString;
import com.pushengage.pushengage.DataWorker.DailySyncDataWorker;
import com.pushengage.pushengage.DataWorker.WeeklySyncDataWorker;
import com.pushengage.pushengage.permissionhandling.PEPermissionFragment;

import androidx.fragment.app.FragmentActivity;
import com.pushengage.pushengage.Receiver.NetworkChangeReceiver;
import com.pushengage.pushengage.helper.PEAppId;
import com.pushengage.pushengage.helper.PEHttpError;
import com.pushengage.pushengage.helper.PEConstants;
import com.pushengage.pushengage.helper.PEPlatformDetector;
import com.pushengage.pushengage.helper.PEPrefs;
import com.pushengage.pushengage.helper.PEDaemonRetryScheduler;
import com.pushengage.pushengage.helper.PERetryScheduler;
import com.pushengage.pushengage.helper.PESyncResponse;
import com.pushengage.pushengage.RestClient.RestClient;
import com.pushengage.pushengage.helper.PEUtilities;
import com.pushengage.pushengage.logging.PEDeviceStateChecks;
import com.pushengage.pushengage.logging.PEError;
import com.pushengage.pushengage.logging.PELog;
import com.pushengage.pushengage.logging.PELogLevel;
import com.pushengage.pushengage.logging.PESetupReport;
import com.pushengage.pushengage.logging.PESubsystem;
import com.pushengage.pushengage.logging.PESyncOutcome;
import com.pushengage.pushengage.model.request.AddDynamicSegmentRequest;
import com.pushengage.pushengage.model.request.AddProfileIdRequest;
import com.pushengage.pushengage.model.request.AddSegmentRequest;
import com.pushengage.pushengage.model.request.AddSubscriberRequest;
import com.pushengage.pushengage.model.request.ErrorLogRequest;
import com.pushengage.pushengage.model.request.Goal;
import com.pushengage.pushengage.model.request.TrackEvent;
import com.pushengage.pushengage.model.request.RecordsRequest;
import com.pushengage.pushengage.model.request.RemoveSegmentRequest;
import com.pushengage.pushengage.model.request.SegmentHashArrayRequest;
import com.pushengage.pushengage.model.request.TriggerAlert;
import com.pushengage.pushengage.model.request.TriggerCampaign;
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest;
import com.pushengage.pushengage.model.request.UpdateTriggerStatusRequest;
import com.pushengage.pushengage.model.response.AddSubscriberResponse;
import com.pushengage.pushengage.model.response.AndroidSyncResponse;
import com.pushengage.pushengage.model.response.NetworkResponse;
import com.pushengage.pushengage.model.response.RecordsResponse;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import kotlin.io.TextStreamsKt;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import androidx.appcompat.app.AppCompatActivity;

public class PushEngage {

    // Singleton-owned state. Public static methods read these via the `instance` field.
    // No static state holds the SDK's working data — that lives on the singleton
    // so re-init or test-time reflection can't stomp it midway through an in-flight call.
    private Context context;
    private PEPrefs prefs;
    private PEManagerType peManager;
    // Atomic: incremented from Retrofit callbacks (main thread) and the offline branches,
    // which run on the retry scheduler's thread.
    private final AtomicInteger addSubscribeRetryCount = new AtomicInteger(0);
    private final AtomicInteger siteSyncRetryCount = new AtomicInteger(0);
    private final AtomicBoolean isFirebaseApiCallInProgress = new AtomicBoolean(false);
    /**
     * The App ID whose sync/android request is on its way, or null. A second sync for the same
     * App ID is not sent while one is: NetworkChangeReceiver calls subscribe() on every
     * connectivity change while the device is unregistered, so a change during the first sync
     * sent a second sync (and, for a valid App ID, a second subscriber/add). Cleared as soon as
     * the answer (or the failure) arrives.
     */
    private final AtomicReference<String> syncInFlightFor = new AtomicReference<>(null);
    /**
     * The first sync attempt's outcome in this process, for a setup checklist printed after
     * it (by the registration that sync started). Set once, by {@link #recordFirstSyncOutcome}.
     */
    private volatile PESyncOutcome firstSyncOutcome;
    /**
     * True while a launch path that will print the setup checklist is under way: the FCM
     * token request (subscribe()), the sync it starts, and the registration that sync
     * starts. Set when the token is requested or the sync is enqueued; cleared by
     * {@link #reportSetupOnce}, which every outcome of those paths calls. While it is set
     * the build() fallback waits (see {@link #scheduleSetupReportFallback}).
     */
    private final AtomicBoolean setupOutcomeInFlight = new AtomicBoolean(false);
    private BroadcastReceiver networkChangeReceiver;

    // Constants — these legitimately have no per-instance meaning.
    private static final String TAG = "PushEngage";
    private static final int RETRY_COUNT = 3;
    private static final Gson gson = new Gson();
    private static final int DELAY = 180000;

    /**
     * Runs every delayed sync and subscriber/add retry. Package-private and non-final so
     * tests can install a recording fake (PushEngageTestSupport) and run retries on demand.
     */
    static PERetryScheduler retryScheduler = PEDaemonRetryScheduler.INSTANCE;

    // Singleton machinery.
    private static final Object INIT_LOCK = new Object();
    // The singleton transitively references a Context, which trips Lint's StaticFieldLeak
    // check. Safe here: Builder.build()'s constructor captures applicationContext (see the
    // private PushEngage(Context, String) ctor), which is process-scoped and outlives every
    // Activity. No Activity can be leaked through this field.
    @SuppressLint("StaticFieldLeak")
    private static volatile PushEngage instance;

    public enum TriggerAlertAvailabilityType {
        inStock,
        outOfStock
    }

    public enum TriggerStatusType {
        enabled,
        disabled
    }

    public enum TriggerAlertType {
        priceDrop,
        inventory
    }

    public interface SubscriberFields {
        String City = "city";
        String Country = "country";
        String Device = "device";
        String DeviceType = "device_type";
        String ProfileId = "profile_id";
        String Segments = "segments";
        String State = "state";
        String Timezone = "timezone";
        String TsCreated = "ts_created";
    }

    /**
     * Initializes the PushEngage library with the specified Android application
     * context
     * and site key.
     *
     * @param ctx The Android application context in which the library will
     *                operate.
     * @param siteKey The unique identifier for the PushEngage site, already trimmed by
     *                {@link Builder#setAppId(String)}.
     * @param reports Receives the App ID verdict (PE-1001 / PE-1002 / PE-1004) instead of
     *                it being reported here: {@link Builder#build()} runs it once the
     *                singleton is installed and INIT_LOCK is released. In-App Messaging is
     *                initialized by build() itself, not here (see Builder#initLocked).
     */
    private PushEngage(Context ctx, String siteKey, List<Runnable> reports) {
        // Always capture applicationContext so callers passing an Activity don't leak it.
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.context = appCtx;
        this.prefs = new PEPrefs(appCtx);
        // An unusable App ID (missing or placeholder) is never stored. Any previously
        // stored value is preserved so an unrelated re-init path can't blow away a working
        // configuration; the sync call sites enforce their own guard for the fresh-install
        // case where prefs hold nothing.
        if (checkAppId(siteKey, reports)) {
            // The first build() of a launch is where an App ID changed since the last launch
            // (an app update, a settings switch) shows up; without this the previous site's
            // subscriber was kept and no sync was sent (QA #57).
            clearSiteDataIfAppIdChanged(appCtx, this.prefs, siteKey, reports);
            this.prefs.setSiteKey(siteKey);
        }
        registerNetworkReceiver();
        this.peManager = new PEManager(appCtx, this.prefs);
    }

    /**
     * Wipes the previous site's cached subscriber and site state when the stored App ID is a
     * different one, so an unsubscribe()/getSubscriberId() fired before the next sync can't
     * act on the previous site's identifiers and the next sync re-registers this device.
     * Shared by the first build() of a launch (the constructor) and a re-init, so both treat
     * an App ID change the same way. Called under INIT_LOCK with an App ID that passed
     * {@link #checkAppId} (already trimmed by {@link Builder#setAppId}); the INFO line goes to
     * {@code reports}. The sync-rejection latch needs nothing here: checkAppId already reset
     * it for this build() (PEAppId.recordBuildVerdict).
     * <p>
     * The previous site is also told this device unsubscribed: clearing the device alone left
     * that site's server with an active subscriber for the same FCM token, so its campaigns
     * still reached an app that now belongs to another site (QA #57). The request is built
     * before the clear, from the previous site's ID, hash and API host, and sent once, after
     * build() (best effort: if it fails, the previous site keeps the subscriber, as before).
     */
    private static void clearSiteDataIfAppIdChanged(Context context, PEPrefs prefs, String newSiteKey,
            List<Runnable> reports) {
        String stored = prefs.getSiteKey();
        // Trimmed: 1.0.1 stored the App ID untrimmed, and " abc" then "abc" is the same site.
        String previousSiteKey = stored == null ? "" : stored.trim();
        if (previousSiteKey.isEmpty() || previousSiteKey.equals(newSiteKey)) {
            return;
        }
        reports.add(() -> PELog.i(PESubsystem.INIT,
                "App ID changed from '" + previousSiteKey + "' to '" + newSiteKey
                        + "' — cached subscriber state cleared. The next sync will re-register this device."));
        String previousHash = prefs.getHash();
        long previousSiteId = prefs.getSiteId();
        if (context != null && !TextUtils.isEmpty(previousHash) && previousSiteId != 0
                && !prefs.isManuallyUnsubscribed()) {
            // Without re-registration: a 404 (subscriber already gone) must not register this
            // device again on either site.
            Call<NetworkResponse> call = RestClient.getBackendClientWithoutReRegistration(context)
                    .updateSubscriberStatus(new UpdateSubscriberStatusRequest(previousSiteId, previousHash, 1L,
                            prefs.getDeleteOnNotificationDisable()));
            reports.add(() -> call.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> c, @NonNull Response<NetworkResponse> response) {
                    PELog.d(PESubsystem.SUBSCRIBE, response.isSuccessful()
                            ? "Previous App ID's subscriber marked unsubscribed."
                            : "Marking the previous App ID's subscriber unsubscribed failed with " + PEHttpError.describe(response));
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> c, @NonNull Throwable t) {
                    PELog.d(PESubsystem.SUBSCRIBE, "Marking the previous App ID's subscriber unsubscribed failed", t);
                }
            }));
        }
        prefs.clearSiteSpecificData();
        // Errors reported for the previous App ID must print again for the new one. Done
        // now, before the collected reports run.
        PELog.resetDedup();
    }

    /**
     * Package-private constructor used by tests to install a singleton with pre-built
     * dependencies without firing the real-init side effects (receiver registration,
     * PEPrefs construction, auto-subscribe).
     */
    PushEngage(Context appContext, PEPrefs prefs, PEManagerType peManager) {
        this.context = appContext;
        this.prefs = prefs;
        this.peManager = peManager;
    }

    /**
     * Lives outside the constructor so initialization side effects don't fire while
     * shared state is still being assigned. Called after the singleton is installed.
     */
    private static void maybeAutoSubscribe() {
        PushEngage inst = instance;
        if (inst == null || inst.prefs == null) {
            return;
        }
        // When no subscribe() starts, nothing downstream would print the setup checklist, so
        // it prints here. An already-registered device is the usual relaunch.
        if (!TextUtils.isEmpty(inst.prefs.getHash())) {
            reportSetupOnce(inst, PESyncOutcome.notNeeded());
        } else if (!"granted".equals(getNotificationPermissionStatus())) {
            reportSetupOnce(inst, PESyncOutcome.notAttempted("notifications permission not granted"));
        } else if (inst.prefs.isManuallyUnsubscribed()) {
            reportSetupOnce(inst, PESyncOutcome.notAttempted("unsubscribed by the app"));
        } else {
            subscribe();
        }
    }

    /** How long after build() the setup checklist prints if no launch path has printed it. */
    private static final long SETUP_REPORT_FALLBACK_MS = 10_000;
    /** The fallback's one extra wait when a token request or sync is still in flight. */
    private static final long SETUP_REPORT_FALLBACK_REARM_MS = 20_000;

    /**
     * Prints the setup checklist {@link #SETUP_REPORT_FALLBACK_MS} after build() unless a
     * launch path printed it first. While the token request, the sync or the registration
     * it starts is still in flight ({@link #setupOutcomeInFlight}), its outcome will print
     * the checklist, so the fallback does not: it waits once more
     * ({@link #SETUP_REPORT_FALLBACK_REARM_MS}) and then prints whatever is known ("no
     * result yet" for a request that never answers). On the main looper; not a retry, so it
     * does not go through {@link #retryScheduler}. The report's own once-per-process flag
     * makes it harmless when it comes second.
     */
    private static void scheduleSetupReportFallback() {
        postSetupReportFallback(SETUP_REPORT_FALLBACK_MS, true);
    }

    private static void postSetupReportFallback(long delayMs, boolean mayWaitAgain) {
        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                PushEngage inst = instance;
                if (inst == null) return;
                if (mayWaitAgain && inst.setupOutcomeInFlight.get()) {
                    postSetupReportFallback(SETUP_REPORT_FALLBACK_REARM_MS, false);
                    return;
                }
                reportSetupOnce(inst, null);
            }, delayMs);
        } catch (Throwable ignored) {
            // A diagnostic must never fail build().
        }
    }

    /**
     * Standard HTTP-failure dispatcher used by the response-callback APIs.
     * <p>
     * Reads the Retrofit error body once, tries to extract the server's
     * {@code error_code} / {@code error_message} JSON, and falls back to the
     * raw body text so callers see the actual server response rather than the
     * localized "Server Error" placeholder when the payload isn't the expected
     * shape. Only used in HTTP-error paths; the network-failure path keeps its
     * existing Throwable-message behavior.
     */
    private static void dispatchHttpFailure(@NonNull Response<?> response,
                                            @Nullable PushEngageResponseCallback callback,
                                            @NonNull Context context) {
        if (callback == null) return;
        String rawBody = "";
        if (response.errorBody() != null) {
            try {
                rawBody = readText(response.errorBody().charStream());
            } catch (Exception ignored) {
            }
        }
        if (!TextUtils.isEmpty(rawBody)) {
            try {
                JSONObject jsonObj = new JSONObject(rawBody);
                int code = jsonObj.has("error_code")
                        ? jsonObj.optInt("error_code", response.code())
                        : response.code();
                String message = jsonObj.optString("error_message", "");
                if (TextUtils.isEmpty(message)) message = rawBody;
                callback.onFailure(code, message);
                return;
            } catch (Exception ignored) {
                // Not JSON — fall through and surface the raw body.
            }
            callback.onFailure(response.code(), rawBody);
            return;
        }
        callback.onFailure(response.code(), context.getString(R.string.server_error));
    }

    public static class Builder {
        private Context context;
        private String siteKey;

        public Builder addContext(Context context) {
            this.context = context;
            return this;
        }

        /**
         * The App ID from the PushEngage dashboard. Surrounding whitespace (a stray space
         * or newline from a copied value or a resource string) is removed, so validation,
         * storage and the re-init comparison all see the same value.
         */
        public Builder setAppId(String siteKey) {
            this.siteKey = siteKey == null ? null : siteKey.trim();
            return this;
        }

        @Nullable
        public PushEngage build() {
            // What build() has to report (App ID verdicts, the lifecycle line) is collected
            // under INIT_LOCK and reported after it is released, once `instance` is set. The
            // reports reach host code (FcmConfigErrorListener, PushEngageLogHandler), which
            // may call back into the SDK: those calls must see an installed SDK, and a
            // nested build() must find the instance instead of creating a second one.
            List<Runnable> reports = new ArrayList<>();
            synchronized (INIT_LOCK) {
                initLocked(reports);
            }
            for (Runnable report : reports) {
                report.run();
            }
            // Run subscribe-on-init outside the lock so FirebaseApp.initializeApp()'s
            // classpath scan and file I/O don't extend the window where INIT_LOCK
            // blocks concurrent build() calls. The `instance` field is volatile, so
            // its publication from the synchronized block is visible here.
            maybeAutoSubscribe();
            if (instance != null) {
                scheduleSetupReportFallback();
            }
            return instance;
        }

        /**
         * Report 0 of every build(). A failure here (an IAM bug, a missing class in a
         * shrunk build) must not cost the app its push notifications: it is logged and the
         * remaining reports, auto-subscribe and the setup-report fallback still run.
         */
        private static void initInAppMessaging(PushEngage inst) {
            try {
                IAMControllerFactory.getInstance().initialize(inst.context, inst.prefs);
            } catch (RuntimeException | LinkageError e) {
                PELog.w(PESubsystem.IAM, "In-app messaging could not start; push notifications are unaffected", e);
            }
        }

        /** The body of {@link #build()}; caller holds INIT_LOCK. Reports go to {@code reports}. */
        private void initLocked(List<Runnable> reports) {
            final Context appCtx = context == null ? null
                    : context.getApplicationContext() != null ? context.getApplicationContext() : context;
            if (appCtx != null) {
                PELog.init(appCtx);
            }
            if (instance == null) {
                if (context == null) {
                    reports.add(() -> PELog.e(PESubsystem.INIT,
                            "PushEngage.Builder().addContext(...) was not called. build() is a no-op."));
                    return;
                }
                instance = new PushEngage(context, siteKey, reports);
            } else {
                // Re-init: refresh the App ID (when usable) and reset retry counters to
                // preserve pre-refactor behavior where a fresh build() restarted retries.
                // Receiver/prefs/peManager are preserved so pending callbacks aren't orphaned.
                // A missing or placeholder App ID keeps the stored one (and its subscriber state).
                if (checkAppId(siteKey, reports) && instance.prefs != null) {
                    clearSiteDataIfAppIdChanged(instance.context, instance.prefs, siteKey, reports);
                    instance.prefs.setSiteKey(siteKey);
                }
                instance.addSubscribeRetryCount.set(0);
                instance.siteSyncRetryCount.set(0);
            }
            // Re-detect on every build() so wrapper additions/removals across
            // host-app versions propagate without requiring wrapper code changes.
            // setPlatform() does not wipe a previously-set wrapperVersion — that
            // value is owned by the wrapper plugin's own init call.
            if (instance.prefs != null) {
                instance.prefs.setPlatform(PEPlatformDetector.INSTANCE.detect());
            }
            // In-App Messaging starts as the FIRST report of EVERY build(), not only the one
            // that created the instance. It logs through PELog (which can reach host code), so
            // it cannot run here under INIT_LOCK; and once the lock is released another
            // thread's build() can find `instance` already set before this thread's report
            // has run. Queued on every build(), that second build() initializes IAM itself or
            // waits for the init in progress (IAMControllerImpl.initialize is synchronized),
            // so no build() returns with IAM uninitialized; a re-init only logs "already
            // initialized" at DEBUG. What is NOT guaranteed: a PushEngage call made from
            // another thread between the lock release and this report sees IAM not started.
            final PushEngage iamInst = instance;
            reports.add(0, () -> initInAppMessaging(iamInst));
            String storedKey = instance.prefs != null ? instance.prefs.getSiteKey() : null;
            reports.add(() -> PELog.d(PESubsystem.INIT, TextUtils.isEmpty(storedKey)
                    ? "PushEngage " + PEConstants.SDK_VERSION + " initialized (no App ID)"
                    : "PushEngage " + PEConstants.SDK_VERSION + " initialized for App ID " + storedKey));
            if (appCtx != null) {
                // PE-3001 / PE-3002 / PE-3004. They report through PELog, so they run with
                // the other reports, after INIT_LOCK is released.
                reports.add(() -> PEDeviceStateChecks.runAtInit(appCtx));
            }
        }

    }

    /**
     * Records the wrapper SDK's own version so it can be reported alongside the
     * native SDK version in the User-Agent. Intended for wrapper plugins (Flutter,
     * React Native, etc.) to call from their Android-side init code — not for host
     * app developers. Empty/null clears the stored value.
     *
     * @param wrapperVersion the wrapper plugin's version string (e.g. "2.3.0")
     */
    public static void setWrapperVersion(String wrapperVersion) {
        PushEngage inst = requireInstance("setWrapperVersion");
        if (inst == null || inst.prefs == null) {
            return;
        }
        inst.prefs.setWrapperVersion(wrapperVersion);
    }

    /**
     * Registers a network receiver to monitor network connectivity changes. This
     * enables
     * the library to provide offline support and handle network-related events.
     * When network connectivity changes, the registered
     * {@link NetworkChangeReceiver}
     * will be notified.
     */
    private void registerNetworkReceiver() {
        if (networkChangeReceiver != null) {
            // Already registered by a prior build(); don't pile up duplicates.
            return;
        }
        networkChangeReceiver = new NetworkChangeReceiver();
        IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
        context.registerReceiver(networkChangeReceiver, filter);
    }

    /**
     * Retrieves the current version of the PushEngage SDK.
     *
     * @return A String representing the current version of the PushEngage SDK.
     *         This version string is defined in the {@link PEConstants} class.
     */
    public static String getSdkVersion() {
        return PEConstants.SDK_VERSION;
    }

    /**
     * Registers a listener for the configuration errors the SDK reports, with one of
     * the {@link PEErrorCodes} constants and the same three-line text printed to
     * logcat ({@code [PE-nnnn] …}, {@code Fix: …}, {@code Docs: …}):
     * <ul>
     *   <li>1xxx — App ID / configuration (missing, placeholder, unexpected format,
     *       API called before {@code build()});</li>
     *   <li>2xxx — the server rejected the site or the subscriber (App ID not found,
     *       site inactive, registration or sync rejected);</li>
     *   <li>3xxx — device state (Play services unavailable, a conflicting messaging
     *       service);</li>
     *   <li>5xxx — Firebase configuration (5001–5004, values unchanged): Sender ID /
     *       project mismatch with the dashboard, or Firebase Installations BAD_CONFIG.</li>
     * </ul>
     * The name is historical; it is not limited to FCM. Device and network states
     * ({@code SERVER_UNREACHABLE}, {@code PERMISSION_NOT_GRANTED},
     * {@code NOTIFICATIONS_DISABLED}) are logged but never delivered;
     * {@code PLAY_SERVICES_UNAVAILABLE} is delivered only when the host app is
     * debuggable. Each error is delivered once per
     * app launch. A listener set late first receives the most recent errors (up to 32).
     * Mismatches detected at sync time also cause the SDK to skip the subscriber-add call.
     * Can be called before {@code build()}. Pass {@code null} to clear.
     * <p>
     * The listener runs synchronously on the thread that produced the error (replayed
     * errors: the thread calling this method). Keep it fast and do not block.
     */
    public static void setFcmConfigErrorListener(FcmConfigErrorListener listener) {
        PELog.setErrorListener(listener);
    }

    /**
     * Registers a handler for taps on PushEngage notifications: the notification itself or one
     * of its action buttons. Set it in {@code Application.onCreate}, before or after
     * {@code build()}.
     * <p>
     * The handler is called on the main thread with a {@link PENotificationOpenResult}: the
     * notification's tag, title, body, link, additional data and buttons, plus what was tapped
     * (body or button, the button's id, the link it points at). Taps that arrive while no
     * handler is set, such as the tap that started the app, are kept in memory and delivered
     * in order once a handler is set. Sponsored notifications are not delivered.
     * <p>
     * By default the SDK still opens the notification's link itself, as without a handler, and
     * the result says so ({@code urlOpenedBySdk} is true). To open links yourself instead, add
     * this to your app's {@code AndroidManifest.xml}, inside {@code <application>}:
     * <pre>{@code
     * <meta-data android:name="com.pushengage.auto_handle_deeplink_url" android:value="false" />
     * }</pre>
     * The SDK then only launches your app (with the {@code url} and {@code data} extras, as
     * today) and leaves navigation to the handler.
     * <p>
     * Pass {@code null} to remove the handler.
     *
     * @param handler the handler to call for each tap, or {@code null}
     */
    public static void setNotificationOpenHandler(@Nullable PushEngageNotificationOpenHandler handler) {
        PENotificationOpenDispatcher.INSTANCE.setHandler(handler);
    }

    /**
     * Returns the live SDK instance, or {@code null} after reporting PE-1003 for
     * {@code methodName} (once per method) and notifying the caller via
     * {@code callback.onFailure(null, "SDK not initialized")}. Call sites
     * must early-return when this returns {@code null}. Production callers that
     * additionally need {@code context} can rely on it being non-null whenever
     * {@code instance} is set via the public Builder; only test-seam construction
     * can produce a stub with null context.
     */
    private static PushEngage requireInstance(String methodName, PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (inst == null) {
            reportCalledBeforeBuild(methodName);
            if (callback != null) {
                callback.onFailure(null, "SDK not initialized");
            }
            return null;
        }
        return inst;
    }

    /**
     * Returns the live SDK instance, or {@code null} after reporting PE-1003 for
     * {@code methodName} (once per method). Use from
     * fire-and-forget statics, getters, and internal callbacks that have no
     * caller-supplied error sink.
     */
    private static PushEngage requireInstance(String methodName) {
        PushEngage inst = instance;
        if (inst == null) {
            reportCalledBeforeBuild(methodName);
            return null;
        }
        return inst;
    }

    /**
     * PE-1003, once per method per process (keyed on the method name, a bounded set).
     * Never called under INIT_LOCK: {@code instance} is null only before the first
     * build() installs it, and nothing inside initLocked() goes through requireInstance.
     */
    private static void reportCalledBeforeBuild(String methodName) {
        PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, methodName, methodName);
    }

    /**
     * Sets the resource name of the small icon used for notifications generated by
     * the
     * client app. The small icon appears in the status bar when a notification is
     * displayed.
     * Note: It is recommended to set a valid resource name to ensure proper display
     * of
     * notifications. If an invalid resource name is provided, the default bell icon
     * specified by the PushEngage library will be used.
     *
     * @param resourceName A String representing the resource name of the small icon
     *                     drawable resource in the client app.
     */
    public static void setSmallIconResource(String resourceName) {
        PushEngage inst = requireInstance("setSmallIconResource");
        if (inst == null) return;
        inst.prefs.setSmallIconResource(resourceName);
    }

    /**
     * Sets the badge count associated with the application.
     * <p>
     * Android does not expose a system API for a numeric launcher-icon badge — only
     * a dot indicator on supported launchers, plus a count surfaced in the long-press
     * shortcut menu. The behavior of this method on Android is:
     * <ul>
     *     <li>{@code count == 0}: clears all active notifications via
     *         {@link NotificationManagerCompat#cancelAll()}, which removes the
     *         launcher dot.</li>
     *     <li>{@code count > 0}: stored in preferences and applied via
     *         {@code NotificationCompat.Builder.setNumber(count)} to notifications
     *         the SDK builds afterwards; the value is shown in the long-press menu
     *         and does not appear on the launcher icon itself.</li>
     * </ul>
     * Negative values are coerced to 0.
     *
     * @param count The badge count to set. Use 0 to clear.
     */
    public static void setBadgeCount(int count) {
        PushEngage inst = instance;
        if (inst == null) {
            reportCalledBeforeBuild("setBadgeCount");
            return;
        }
        int safeCount = Math.max(count, 0);
        inst.prefs.setBadgeCount(safeCount);
        if (safeCount == 0) {
            NotificationManagerCompat.from(inst.context).cancelAll();
        }
    }

    /**
     * Retrieves the device token associated with the client app.
     *
     * @return A {@code String} representing the device token obtained from the
     *         preferences manager.
     */
    private static String getDeviceToken() {
        PushEngage inst = requireInstance("getDeviceToken");
        if (inst == null) return "";
        return inst.prefs.getDeviceToken();
    }

    /**
     * Retrieves the device hash generated based on the device token associated with
     * the client app.
     *
     * @return A String representing the device token associated with the client
     *         app.
     */
    public static String getDeviceTokenHash() {
        PushEngage inst = requireInstance("getDeviceTokenHash");
        if (inst == null) return "";
        return inst.prefs.getHash();
    }

    /**
     * Initializes Firebase Cloud Messaging for push notifications.
     * For Android 13 and above, the client should call this method once after
     * granting
     * notification permission. This method enables auto-initialization of Firebase
     * Cloud Messaging,
     * generates a registration token on app startup (if there is no valid one), and
     * periodically
     * sends data to the Firebase backend to validate the token.
     */
    public static void subscribe() {
        PushEngage inst = instance;
        if (inst == null || inst.context == null) {
            // SDK not initialized — callers like PEPermissionHelperActivity may invoke
            // subscribe() after a permission grant even if Builder.build() hasn't run yet.
            return;
        }
        FirebaseApp.initializeApp(inst.context);
        // Init-time advisory check: re-validate cached server values against the
        // current google-services.json. Never blocks subscribe; sync-time check is
        // authoritative. Catches the swap-google-services.json-between-sessions case.
        if (inst.prefs != null) {
            runConfigValidation(inst.prefs.getProjectId(), inst.prefs.getFirebaseProjectId());
        }
        if (!inst.isFirebaseApiCallInProgress.compareAndSet(false, true)) {
            return;
        }
        // The token's answer (or its failure) prints the setup checklist; until then the
        // build() fallback waits for it.
        inst.setupOutcomeInFlight.set(true);
        // FirebaseMessaging.getInstance() throws IllegalStateException when the host
        // hasn't configured google-services.json. Swallow it here so a missing-Firebase
        // config doesn't crash Builder.build()'s auto-subscribe path — the config
        // validator above has already logged the underlying cause for the host to fix.
        try {
            FirebaseMessaging.getInstance().setAutoInitEnabled(true);
            FirebaseMessaging.getInstance().getToken()
                .addOnCompleteListener(new OnCompleteListener<String>() {
                    @Override
                    public void onComplete(@NonNull Task<String> task) {
                        inst.isFirebaseApiCallInProgress.set(false);
                        if (!task.isSuccessful()) {
                            handleFirebaseTokenFailure(task.getException());
                            return;
                        } else {
                            // Get new FCM registration token
                            String token = task.getResult();
                            // The token itself is never logged: logcat ends up in crash reports
                            // and shared bug reports.
                            PELog.d(PESubsystem.FCM, "FCM token received");
                            if (!inst.prefs.getDeviceToken().equals(token) || inst.prefs.getSiteId() == 0
                                    || inst.prefs.getHash().isEmpty()) {
                                inst.prefs.setDeviceToken(token);
                                callAndroidSync();
                            } else {
                                // Already registered with this token: no sync this launch, so
                                // this is where the setup checklist can print.
                                reportSetupOnce(inst, PESyncOutcome.notNeeded());
                            }
                        }
                    }
                })
                .addOnFailureListener(new OnFailureListener() {
                    @Override
                    public void onFailure(@NonNull Exception e) {
                        inst.isFirebaseApiCallInProgress.set(false);
                        handleFirebaseTokenFailure(e);
                    }
                });
        } catch (IllegalStateException e) {
            inst.isFirebaseApiCallInProgress.set(false);
            PELog.w(PESubsystem.FCM,
                    "FirebaseMessaging unavailable — google-services.json missing or invalid. Subscribe aborted.",
                    e);
            reportSetupOnce(inst, PESyncOutcome.notAttempted("Firebase is not configured (google-services.json missing?)"));
        }
    }

    /**
     * Requests notification permission from the user. For Android 13 (API 33) and
     * above,
     * this will show the system permission dialog. For older versions, the
     * permission is
     * automatically granted and the callback will be invoked with granted=true.
     * <p>
     * This method works with both ComponentActivity (Compose) and FragmentActivity.
     * <p>
     * When permission is granted, the SDK automatically calls
     * PushEngage.subscribe()
     * for you, so you don't need to call it manually in the callback.
     * 
     * @param activity The {@code ComponentActivity} (works with both Compose and
     *                 traditional Activities)
     * @param callback The {@code PushEngagePermissionCallback} callback to be
     *                 invoked with the permission result
     * 
     * @see PushEngagePermissionCallback#onPermissionResult(boolean, Error)
     * 
     *      Example usage:
     *
     *      // Works with ComponentActivity (Compose)
     *      PushEngage.requestNotificationPermission(this, new PushEngagePermissionCallback() {
     *          {@literal @}Override
     *          public void onPermissionResult(boolean granted, Error error) {
     *              if (granted) {
     *                  Log.d("Permission", "User is now subscribed!");
     *              } else {
     *                  // Handle permission denied
     *                  Log.d("Permission", "Permission denied: " + error.getMessage());
     *              }
     *          }
     *      });
     *
     */
    public static void requestNotificationPermission(ComponentActivity activity,
            PushEngagePermissionCallback callback) {
        PEPermissionFragment.requestPermission(activity, callback);
    }

    /**
     * Get the current notification permission status
     *
     * Use this method to retrieve the current notification permission status for
     * the application.
     * This method returns the permission status synchronously as a string by
     * querying {@link NotificationManagerCompat#areNotificationsEnabled()} at call
     * time (no cached value).
     *
     * <p>
     * <b>Two-state model on Android:</b> Unlike iOS, Android does not expose a
     * system-level "not yet requested" authorization state — only "notifications
     * enabled" or not. This method therefore returns only {@code "granted"} or
     * {@code "denied"}. Cross-platform wrappers that need a three-state model
     * (e.g. iOS parity with {@code notDetermined}) should track first-request state
     * in their own layer.
     *
     * @return A {@code String} indicating the current notification permission
     *         state:
     *         - {@code "granted"}: The application is authorized to post user
     *         notifications
     *         - {@code "denied"}: The application is not authorized to post user
     *         notifications
     *
     *         Example usage:
     *
     *         String permissionStatus =
     *         PushEngage.getNotificationPermissionStatus();
     *         switch (permissionStatus) {
     *         case "granted":
     *         Log.d("Permission", "Notifications are allowed");
     *         break;
     *         case "denied":
     *         Log.d("Permission", "Notifications are denied");
     *         break;
     *         default:
     *         Log.d("Permission", "Unknown permission status");
     *         break;
     *         }
     */
    public static String getNotificationPermissionStatus() {
        PushEngage inst = instance;
        if (inst == null || inst.context == null) {
            return "denied";
        }

        // Check if notifications are enabled at the system level
        NotificationManagerCompat notificationManagerCompat = NotificationManagerCompat.from(inst.context);
        return notificationManagerCompat.areNotificationsEnabled() ? "granted" : "denied";
    }

    /**
     * Get the current subscription status for push notifications
     *
     * This method checks if the user is subscribed to the push notification
     * service.
     *
     * @param callback The callback to be invoked with the subscription status
     *                 result
     *                 - {@code true}: User is subscribed to push notifications
     *                 - {@code false}: User is not subscribed (unsubscribed or
     *                 never subscribed)
     *
     *                 Example usage:
     *
     *                 PushEngage.getSubscriptionStatus(new
     *                 PushEngageResponseCallback() {
     *                 {@literal @}Override
     *                 public void onSuccess(Object result) {
     *                 Boolean isSubscribed = (Boolean) result;
     *                 if (isSubscribed) {
     *                 Log.d("Subscription", "User is subscribed");
     *                 } else {
     *                 Log.d("Subscription", "User is not subscribed");
     *                 }
     *                 }
     *
     *                 {@literal @}Override
     *                 public void onFailure(Integer errorCode, String errorMessage)
     *                 {
     *                 Log.e("Subscription", "Error checking subscription: " +
     *                 errorMessage);
     *                 }
     *                 });
     */
    public static void getSubscriptionStatus(PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (callback == null) {
            PELog.w(PESubsystem.SUBSCRIBE, "Callback cannot be null for getSubscriptionStatus; the call was ignored.");
            return;
        }

        if (inst == null || inst.context == null) {
            if (inst == null) reportCalledBeforeBuild("getSubscriptionStatus");
            callback.onFailure(null, "SDK not initialized");
            return;
        }

        if (inst.prefs == null) {
            callback.onFailure(null, "SDK preferences not initialized");
            return;
        }

        try {
            String siteStatus = inst.prefs.getSiteStatus();
            String notificationPermissionStatus = getNotificationPermissionStatus();
            boolean isManuallyUnsubscribed = inst.prefs.isManuallyUnsubscribed();
            boolean isSubscriberDeleted = inst.prefs.isSubscriberDeleted();
            String subscriberHash = inst.prefs.getHash();

            // Check if site is active
            if (!PEConstants.ACTIVE.equalsIgnoreCase(siteStatus)) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - site not active");
                callback.onFailure(null, PEConstants.SITE_NOT_ACTIVE);
                return;
            }

            // Check if manually unsubscribed
            if (isManuallyUnsubscribed) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - manually unsubscribed");
                callback.onSuccess(false);
                return;
            }

            // Check if subscriber hash exists
            if (TextUtils.isEmpty(subscriberHash)) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - no subscriber hash, not subscribed yet");
                callback.onSuccess(false);
                return;
            }

            // Check notification permission status
            if ("denied".equals(notificationPermissionStatus)) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - notification permission denied");
                callback.onFailure(null, "Notification permission not granted");
                return;
            }

            // If local data indicates subscribed (has hash, permission granted, not
            // manually unsubscribed, not deleted)
            if (!isSubscriberDeleted && "granted".equals(notificationPermissionStatus)) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - local data indicates subscribed, returning true");
                callback.onSuccess(true);
                return;
            }

            List<String> fields = new ArrayList<>();
            fields.add("has_unsubscribed");
            fields.add("notification_disabled");

            getSubscriberDetails(fields, new PushEngageResponseCallback() {
                @Override
                public void onSuccess(Object responseObject) {
                    try {
                        if (responseObject instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> subscriberData = (Map<String, Object>) responseObject;

                            // User is subscribed only when both hasUnsubscribed = 0 AND
                            // notification_disabled = 0
                            Object hasUnsubscribedObj = subscriberData.get("has_unsubscribed");
                            Object notificationDisabledObj = subscriberData.get("notification_disabled");

                            int hasUnsubscribed = hasUnsubscribedObj != null ? ((Number) hasUnsubscribedObj).intValue()
                                    : 0;
                            int notificationDisabled = notificationDisabledObj != null
                                    ? ((Number) notificationDisabledObj).intValue()
                                    : 0;

                            boolean isSubscribed = (hasUnsubscribed == 0) && (notificationDisabled == 0);

                            PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - hasUnsubscribed: " + hasUnsubscribed +
                                    ", notificationDisabled: " + notificationDisabled +
                                    ", result: isSubscribed: " + isSubscribed);

                            callback.onSuccess(isSubscribed);
                        } else {
                            PELog.w(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - unexpected response format");
                            callback.onFailure(null, "Unexpected response format");
                        }
                    } catch (Exception e) {
                        PELog.w(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - could not handle the API response (in the SDK or in your callback)", e);
                        callback.onFailure(null, "Error parsing subscription data");
                    }
                }

                @Override
                public void onFailure(Integer errorCode, String errorMessage) {
                    PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - API call failed: " + errorMessage);
                    callback.onFailure(errorCode, errorMessage);
                }
            });

        } catch (Exception e) {
            PELog.w(PESubsystem.SUBSCRIBE, "getSubscriptionStatus - unexpected error (in the SDK or in your callback)", e);
            callback.onFailure(null, "Failed to check subscription status: " + e.getMessage());
        }
    }

    /**
     * Get the current subscription notification status
     *
     * This method checks if the user is both subscribed to push notifications AND
     * has system notification permission granted. This represents the complete
     * ability to receive push notifications. The implementation matches iOS logic
     * by first checking subscription status and then notification permissions.
     *
     * @param callback The callback to be invoked with the subscription notification
     *                 status
     *                 - {@code true}: User can receive notifications (subscribed
     *                 AND permission granted)
     *                 - {@code false}: User cannot receive notifications (not
     *                 subscribed or permission denied)
     *
     *                 Example usage:
     *
     *                 PushEngage.getSubscriptionNotificationStatus(new
     *                 PushEngageResponseCallback() {
     *                 {@literal @}Override
     *                 public void onSuccess(Object result) {
     *                 Boolean canReceiveNotifications = (Boolean) result;
     *                 if (canReceiveNotifications) {
     *                 Log.d("Subscription", "User can receive notifications");
     *                 } else {
     *                 Log.d("Subscription", "User cannot receive notifications");
     *                 }
     *                 }
     *
     *                 {@literal @}Override
     *                 public void onFailure(Integer errorCode, String errorMessage)
     *                 {
     *                 Log.e("Subscription", "Error checking notification status: "
     *                 + errorMessage);
     *                 }
     *                 });
     */
    public static void getSubscriptionNotificationStatus(PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (callback == null) {
            PELog.w(PESubsystem.SUBSCRIBE, "Callback cannot be null for getSubscriptionNotificationStatus; the call was ignored.");
            return;
        }

        if (inst == null || inst.context == null) {
            if (inst == null) reportCalledBeforeBuild("getSubscriptionNotificationStatus");
            callback.onFailure(null, "SDK not initialized");
            return;
        }

        // First check subscription status (matches iOS implementation)
        getSubscriptionStatus(new PushEngageResponseCallback() {
            @Override
            public void onSuccess(Object responseObject) {
                try {
                    boolean isSubscribed = (Boolean) responseObject;

                    // Check notification permission status
                    String permissionStatus = getNotificationPermissionStatus();
                    boolean hasNotificationPermission = "granted".equals(permissionStatus);

                    // User can receive notifications only if subscribed AND has permission
                    boolean canReceiveNotifications = isSubscribed && hasNotificationPermission;

                    PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionNotificationStatus - isSubscribed: " + isSubscribed +
                            ", permissionStatus: " + permissionStatus +
                            ", canReceiveNotifications: " + canReceiveNotifications);

                    callback.onSuccess(canReceiveNotifications);
                } catch (Exception e) {
                    PELog.w(PESubsystem.SUBSCRIBE, "getSubscriptionNotificationStatus - error processing the subscription status (in the SDK or in your callback)", e);
                    callback.onFailure(null, "Error processing subscription status: " + e.getMessage());
                }
            }

            @Override
            public void onFailure(Integer errorCode, String errorMessage) {
                PELog.d(PESubsystem.SUBSCRIBE, "getSubscriptionNotificationStatus - subscription check failed: " + errorMessage);
                callback.onFailure(errorCode, errorMessage);
            }
        });
    }

    /**
     * Get Subscriber ID
     *
     * Use this method to retrieve the unique subscriber ID for a user. PushEngage
     * generates this ID for every user
     * based on their subscription data. Sometimes, this ID is referred to as the
     * 'subscriber_hash'. The subscriber ID
     * remains consistent unless there's a change in the user's subscription. If the
     * user is not subscribed, it will return null.
     *
     * @param callback The callback to be invoked with the subscriber ID result
     *                 - {@code String}: The subscriber ID if the user is subscribed
     *                 and has a valid hash
     *                 - {@code null}: If the user is not subscribed or doesn't have
     *                 a valid hash
     *
     *                 Example usage:
     *
     *                 PushEngage.getSubscriberId(new PushEngageResponseCallback() {
     *                 {@literal @}Override
     *                 public void onSuccess(Object result) {
     *                 String subscriberId = (String) result;
     *                 if (subscriberId != null) {
     *                 Log.d("Subscriber", "Subscriber ID: " + subscriberId);
     *                 } else {
     *                 Log.d("Subscriber", "User is not subscribed");
     *                 }
     *                 }
     *
     *                 {@literal @}Override
     *                 public void onFailure(Integer errorCode, String errorMessage)
     *                 {
     *                 Log.e("Subscriber", "Error getting subscriber ID: " +
     *                 errorMessage);
     *                 }
     *                 });
     */
    public static void getSubscriberId(PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (callback == null) {
            PELog.w(PESubsystem.SUBSCRIBE, "Callback cannot be null for getSubscriberId; the call was ignored.");
            return;
        }

        if (inst == null || inst.context == null) {
            if (inst == null) reportCalledBeforeBuild("getSubscriberId");
            callback.onFailure(null, "SDK not initialized");
            return;
        }

        if (inst.prefs == null) {
            callback.onFailure(null, "SDK preferences not initialized");
            return;
        }

        try {
            // Check subscription status first (matches iOS implementation)
            getSubscriptionStatus(new PushEngageResponseCallback() {
                @Override
                public void onSuccess(Object responseObject) {
                    try {
                        boolean isSubscribed = (Boolean) responseObject;
                        String subscriberHash = inst.prefs.getHash();

                        // Return subscriber hash only if user is subscribed and has a valid hash
                        if (isSubscribed && !TextUtils.isEmpty(subscriberHash)) {
                            callback.onSuccess(subscriberHash);
                        } else {
                            callback.onSuccess(null);
                        }
                    } catch (Exception e) {
                        callback.onFailure(null, "Error processing subscription status: " + e.getMessage());
                    }
                }

                @Override
                public void onFailure(Integer errorCode, String errorMessage) {
                    callback.onSuccess(null);
                }
            });

        } catch (Exception e) {
            callback.onFailure(null, "Failed to get subscriber ID: " + e.getMessage());
        }
    }

    /**
     * Manually unsubscribe the user from push notifications
     *
     * This method unsubscribes the user from receiving push notifications while
     * preserving their subscription record. The user can be re-subscribed later
     * using the subscribe() method.
     *
     * @param callback The callback to be invoked with the unsubscribe result
     *                 - onSuccess: Unsubscribe operation completed successfully
     *                 - onFailure: Unsubscribe operation failed
     *
     *                 Example usage:
     *
     *                 PushEngage.unsubscribe(new PushEngageResponseCallback() {
     *                 {@literal @}Override
     *                 public void onSuccess(Object result) {
     *                 Log.d("Subscription", "User unsubscribed successfully");
     *                 }
     *
     *                 {@literal @}Override
     *                 public void onFailure(Integer errorCode, String errorMessage)
     *                 {
     *                 Log.e("Subscription", "Failed to unsubscribe: " +
     *                 errorMessage);
     *                 }
     *                 });
     */
    public static void unsubscribe(PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (inst == null || inst.context == null) {
            if (inst == null) reportCalledBeforeBuild("unsubscribe");
            if (callback != null) {
                callback.onFailure(null, "SDK not initialized");
            }
            return;
        }

        if (inst.prefs == null) {
            if (callback != null) {
                callback.onFailure(null, "Preferences not available");
            }
            return;
        }

        // Check if user has a valid subscription to unsubscribe from
        String hash = inst.prefs.getHash();
        if (TextUtils.isEmpty(hash)) {
            // Nothing to tell the server yet, but the choice must stick: without the flag,
            // maybeAutoSubscribe, NetworkChangeReceiver and pending retries registered this
            // device later (QA #58). A registration already in flight sees the flag when it
            // is answered (callAddSubscriberAPI).
            inst.prefs.setIsManuallyUnsubscribed(true);
            if (callback != null) {
                callback.onSuccess(true);
            }
            return;
        }

        try {
            // Set manually unsubscribed flag locally
            inst.prefs.setIsManuallyUnsubscribed(true);

            // Update server with unsubscribed status
            UpdateSubscriberStatusRequest request = new UpdateSubscriberStatusRequest(
                    inst.prefs.getSiteId(),
                    hash,
                    1L, // 1 = unsubscribed
                    inst.prefs.getDeleteOnNotificationDisable());

            Call<NetworkResponse> call = RestClient.getBackendClient(inst.context).updateSubscriberStatus(request);
            call.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(Call<NetworkResponse> call, Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        PELog.d(PESubsystem.SUBSCRIBE, "User unsubscribed successfully");
                        // Subscriber identity is no longer authoritative on this device.
                        inst.prefs.clearSubscriberFields();
                        if (callback != null) {
                            callback.onSuccess(true);
                        }
                    } else if (response.code() == 404 && !PEHttpError.isNonApiResponse(response)) {
                        // The server already deleted this subscriber, which is what unsubscribing
                        // wants. Reverting the flag here left the user locally subscribed with a
                        // dead hash, and the next BASE 404 re-registered them as active. A later
                        // subscribe() gets the same 404 and registers a fresh subscriber. Only the
                        // API's own 404 means that: an error page from a proxy, CDN or captive
                        // portal never reached the server, so it fails below like any other error.
                        PELog.d(PESubsystem.SUBSCRIBE, "Subscriber already removed on the server; unsubscribed");
                        inst.prefs.clearSubscriberFields();
                        if (callback != null) {
                            callback.onSuccess(true);
                        }
                    } else {
                        PELog.d(PESubsystem.SUBSCRIBE, "Unsubscribe API failed with response code: " + response.code());
                        // Revert local changes on API failure
                        inst.prefs.setIsManuallyUnsubscribed(false);
                        if (callback != null) {
                            callback.onFailure(response.code(), "Server error: " + response.code());
                        }
                    }
                }

                @Override
                public void onFailure(Call<NetworkResponse> call, Throwable t) {
                    PELog.d(PESubsystem.SUBSCRIBE, "Unsubscribe API call failed", t);
                    // Revert local changes on API failure
                    inst.prefs.setIsManuallyUnsubscribed(false);
                    if (callback != null) {
                        callback.onFailure(null, "Network error: " + t.getMessage());
                    }
                }
            });

        } catch (Exception e) {
            PELog.w(PESubsystem.SUBSCRIBE, "Error during unsubscribe", e);
            // Revert local changes on error
            inst.prefs.setIsManuallyUnsubscribed(false);
            if (callback != null) {
                callback.onFailure(null, "Failed to unsubscribe: " + e.getMessage());
            }
        }
    }

    /**
     * Manually subscribe the user to push notifications
     *
     * This method subscribes the user to push notifications. The implementation
     * matches iOS logic for cross-platform consistency. It checks permission status
     * and subscriber hash to determine the appropriate action.
     *
     * @param callback The callback to be invoked with the subscribe result
     *                 - onSuccess: Subscribe operation completed successfully
     *                 - onFailure: Subscribe operation failed
     *
     *                 Example usage:
     *
     *                 PushEngage.subscribe(new PushEngageResponseCallback() {
     *                 {@literal @}Override
     *                 public void onSuccess(Object result) {
     *                 Log.d("Subscription", "User subscribed successfully");
     *                 }
     *
     *                 {@literal @}Override
     *                 public void onFailure(Integer errorCode, String errorMessage)
     *                 {
     *                 Log.e("Subscription", "Failed to subscribe: " +
     *                 errorMessage);
     *                 }
     *                 });
     */
    public static void subscribe(ComponentActivity activity, PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (inst == null || inst.context == null) {
            if (inst == null) reportCalledBeforeBuild("subscribe");
            if (callback != null) {
                callback.onFailure(null, "SDK not initialized");
            }
            return;
        }

        if (inst.prefs == null) {
            if (callback != null) {
                callback.onFailure(null, "Preferences not available");
            }
            return;
        }

        try {
            String permissionStatus = getNotificationPermissionStatus();
            String subscriberHash = inst.prefs.getHash();

            // If notification permission is granted AND we have subscriber data, call
            // update
            if ("granted".equals(permissionStatus) && !TextUtils.isEmpty(subscriberHash)) {
                PELog.d(PESubsystem.SUBSCRIBE,
                        "Permission granted and subscriber data exists - calling updateSubscriberStatus(status: 0)");

                UpdateSubscriberStatusRequest request = new UpdateSubscriberStatusRequest(
                        inst.prefs.getSiteId(),
                        subscriberHash,
                        0L, // 0 = subscribed
                        inst.prefs.getDeleteOnNotificationDisable());

                Call<NetworkResponse> call = RestClient.getBackendClient(inst.context).updateSubscriberStatus(request);
                call.enqueue(new Callback<NetworkResponse>() {
                    @Override
                    public void onResponse(Call<NetworkResponse> call, Response<NetworkResponse> response) {
                        if (response.isSuccessful()) {
                            // Clear flags after successful subscription
                            inst.prefs.setIsManuallyUnsubscribed(false);
                            inst.prefs.setIsSubscriberDeleted(false);
                            PELog.d(PESubsystem.SUBSCRIBE, "Manual subscription successful via update");
                            if (callback != null) {
                                callback.onSuccess(true);
                            }
                        } else if (response.code() == 404) {
                            // Handle 404 by retrying add subscriber process
                            PELog.d(PESubsystem.SUBSCRIBE, "Received 404, retrying add subscriber process");
                            inst.prefs.setIsManuallyUnsubscribed(false);

                            try {
                                addSubscriberForCallback(callback);
                            } catch (Exception e) {
                                PELog.w(PESubsystem.SUBSCRIBE, "subscribe - re-registering after a 404 failed (in the SDK or in your callback)", e);
                                if (callback != null) {
                                    callback.onFailure(null, "Failed to retry add subscriber: " + e.getMessage());
                                }
                            }
                        } else {
                            PELog.d(PESubsystem.SUBSCRIBE, "Subscribe API failed with response code: " + response.code());
                            if (callback != null) {
                                callback.onFailure(response.code(), "Server error: " + response.code());
                            }
                        }
                    }

                    @Override
                    public void onFailure(Call<NetworkResponse> call, Throwable t) {
                        PELog.d(PESubsystem.SUBSCRIBE, "Subscribe API call failed", t);
                        if (callback != null) {
                            callback.onFailure(null, "Network error: " + t.getMessage());
                        }
                    }
                });
            } else {

                // If permission is not granted, we should guide user to request permission
                if (!"granted".equals(permissionStatus)) {
                    requestNotificationPermission(activity, new PushEngagePermissionCallback() {
                        @Override
                        public void onPermissionResult(boolean granted, Error error) {
                            if (granted) {
                                PELog.d(PESubsystem.SUBSCRIBE, "Notification permission granted, calling add subscriber.");
                                try {
                                    addSubscriberForCallback(callback);
                                } catch (Exception e) {
                                    PELog.w(PESubsystem.SUBSCRIBE, "subscribe - add subscriber failed after the permission grant (in the SDK or in your callback)", e);
                                    if (callback != null) {
                                        callback.onFailure(null, "Failed to add subscriber: " + e.getMessage());
                                    }
                                }
                            } else {
                                PELog.d(PESubsystem.SUBSCRIBE, "Notification permission denied.");
                                if (callback != null) {
                                    callback.onFailure(null, "Notification permission denied.");
                                }
                            }
                        }
                    });
                    return;
                }

                try {
                    addSubscriberForCallback(callback);
                } catch (Exception e) {
                    PELog.w(PESubsystem.SUBSCRIBE, "subscribe - add subscriber failed (in the SDK or in your callback)", e);
                    if (callback != null) {
                        callback.onFailure(null, "Failed to add subscriber: " + e.getMessage());
                    }
                }
            }

        } catch (Exception e) {
            PELog.w(PESubsystem.SUBSCRIBE, "subscribe - unexpected error (in the SDK or in your callback)", e);
            if (callback != null) {
                callback.onFailure(null, "Failed to subscribe: " + e.getMessage());
            }
        }
    }

    /**
     * Starts a subscriber registration for {@code subscribe(activity, callback)} and reports
     * success once the request is on its way (the server's answer is not awaited).
     * <p>
     * Without an FCM token or a site id (nothing has synced yet, e.g. the user denied the
     * prompt at launch) subscriber/add would go out with an empty token and site_id 0: the API
     * answers 400 and the SDK printed a false PE-2003 (QA #59). PEFirebaseMessagingService
     * skips the same state. Then the token and sync path owns the registration:
     * {@link #subscribe()} asks for the token and its sync registers the device. After a
     * permission grant PEPermissionFragment has already started it, and subscribe() does not
     * start a second token request (isFirebaseApiCallInProgress) or a second sync for the
     * same App ID (syncInFlightFor).
     */
    private static void addSubscriberForCallback(@Nullable PushEngageResponseCallback callback) {
        PushEngage inst = instance;
        if (inst != null && inst.prefs != null
                && (TextUtils.isEmpty(inst.prefs.getDeviceToken()) || inst.prefs.getSiteId() == 0)) {
            // An explicit subscribe after unsubscribe(): the sync does not register an
            // unsubscribed device (QA #58), so the app's request lifts the flag first.
            inst.prefs.setIsManuallyUnsubscribed(false);
            PELog.d(PESubsystem.SUBSCRIBE, "No FCM token or site id yet; the sync that follows the token registers this device.");
            subscribe();
        } else {
            callAddSubscriberAPI();
        }
        if (callback != null) callback.onSuccess(true);
    }

    /**
     * Sets how much the SDK prints to logcat. Default: {@link PELogLevel#DEBUG} in
     * debuggable builds, {@link PELogLevel#WARN} otherwise. Integration errors
     * (wrong App ID, Firebase mismatch, …) print at WARN/ERROR, so they are visible
     * without calling this. {@link PELogLevel#NONE} silences everything.
     * On any build, {@code adb shell setprop log.tag.PushEngage VERBOSE} raises the
     * level without a code change.
     * <p>
     * HTTP traffic: {@link PELogLevel#DEBUG} prints one line per request and per response
     * (method, URL, status, time, size). {@link PELogLevel#VERBOSE} also prints request
     * and response headers and bodies, which include the values you set (attributes,
     * segments, trigger and goal data). FCM tokens, subscriber hashes and IDs, profile IDs,
     * emails, phone numbers written with {@code +} and credential headers are masked in every
     * line, and the standard personal fields ({@code phone}, {@code dob}, {@code first_name},
     * {@code last_name}, {@code gender} and common spellings) are masked by name. Other
     * attribute values print as sent, so use VERBOSE only while debugging.
     */
    public static void setLogLevel(@NonNull PELogLevel level) {
        PELog.setLevel(level);
    }

    /**
     * Routes SDK log lines to the host's own logger (Timber, Crashlytics, …), after
     * level filtering and redaction. While a handler is set the SDK does not also
     * print to logcat, so lines are not duplicated; {@code null} removes the handler
     * and restores logcat. Can be called before {@code build()}.
     * <p>
     * The handler runs synchronously on the thread that produced the line, often the
     * main thread. Keep it fast and do not block.
     */
    public static void setLogHandler(@Nullable PushEngageLogHandler handler) {
        PELog.setHandler(handler);
    }

    /**
     * @deprecated Use {@link #setLogLevel(PELogLevel)}. {@code true} is DEBUG;
     * {@code false} (or {@code null}) restores the build default.
     */
    @Deprecated
    public static void enableLogging(Boolean shouldEnable) {
        PELog.setLevel(Boolean.TRUE.equals(shouldEnable) ? PELogLevel.DEBUG : null);
    }

    /**
     * Allows to enable or disable trigger campaigns for a subscriber
     * with the specified callback and trigger status.
     *
     * @param status   The trigger status type indicating the status of the trigger
     *                 campaign.
     *                 See {@link TriggerStatusType} for possible values.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     *
     * 
     *                 Example usage:
     *                 PushEngage.automatedNotification(PushEngage.TriggerStatusType.enabled,
     *                 object : PushEngageResponseCallback {
     *                 override fun onSuccess(responseObject: Any?) {
     *                 Toast.makeText(this@TriggerCampaignActivity, "Trigger Enabled
     *                 successfully", Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 override fun onFailure(errorCode: Int?, errorMessage:
     *                 String?) {
     *                 Toast.makeText(this@TriggerCampaignActivity, "Trigger Enabled
     *                 failed", Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 })
     */
    public static void automatedNotification(TriggerStatusType status, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("automatedNotification", callback);
        if (inst == null) return;
        inst.peManager.automatedNotification(status, callback);
    }

    /**
     * Allows to enable or disable trigger campaigns for a subscriber
     * with a trigger status.
     *
     * @param status The trigger status type indicating the status of the trigger
     *               campaign.
     *               See {@link TriggerStatusType} for possible values.
     *
     *               Example usage:
     *               PushEngage.automatedNotification(PushEngage.TriggerStatusType.enabled)
     */
    public static void automatedNotification(TriggerStatusType status) {
        automatedNotification(status, null);
    }

    /**
     * Sends a trigger event for a specific campaign with the provided callback for
     * handling the response.
     *
     * @param trigger  The {@link TriggerCampaign} object representing the campaign
     *                 event to be triggered.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     *
     *                 Example usage:
     *                 val triggerCampaign = TriggerCampaign(
     *                 "name_of_campaign",
     *                 "event_name_of_trigger")
     *
     *                 PushEngage.sendTriggerEvent(triggerCampaign, object :
     *                 PushEngageResponseCallback {
     *                 override fun onSuccess(responseObject: Any?) {
     *                 Toast.makeText(this@TriggerEntryActivity,"Send Trigger Alert
     *                 Successfully", Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 override fun onFailure(errorCode: Int?, errorMessage:
     *                 String?) {
     *                 Toast.makeText(this@TriggerEntryActivity,errorMessage.toString(),
     *                 Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 })
     */
    public static void sendTriggerEvent(TriggerCampaign trigger, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("sendTriggerEvent", callback);
        if (inst == null) return;
        inst.peManager.sendTriggerEvent(trigger, callback);
    }

    /**
     * Sends a trigger event for a specific campaign.
     *
     * @param trigger The {@link TriggerCampaign} object representing the campaign
     *                event to be triggered.
     *
     *                Example usage:
     *                val triggerCampaign = TriggerCampaign(
     *                "name_of_campaign",
     *                "event_name_of_trigger")
     *
     *                PushEngage.sendTriggerEvent(triggerCampaign)
     */
    public static void sendTriggerEvent(TriggerCampaign trigger) {
        sendTriggerEvent(trigger, null);
    }

    /**
     * Sends a goal event with the provided callback for handling the response.
     *
     * @param goal     The {@link Goal} object representing the goal to be tracked.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     *
     *                 Example usage:
     *                 val goal = Goal("revenue", 1, 10)
     *                 PushEngage.sendGoal(goal, object: PushEngageResponseCallback
     *                 {
     *                 override fun onSuccess(responseObject: Any?) {
     *                 Toast.makeText(this@GoalActivity, "Success",
     *                 Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 override fun onFailure(errorCode: Int?, errorMessage:
     *                 String?) {
     *                 Toast.makeText(this@GoalActivity, "Failure",
     *                 Toast.LENGTH_LONG).show()
     *                 }
     *                 })
     */
    public static void sendGoal(Goal goal, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("sendGoal", callback);
        if (inst == null) return;
        inst.peManager.sendGoal(goal, callback);
    }

    /**
     * Sends a goal event.
     *
     * @param goal The {@link Goal} object representing the completed goal to be
     *             tracked.
     *
     *             Example usage:
     *             val goal = Goal("revenue", 1, 10)
     *             PushEngage.sendGoal(goal)
     */
    public static void sendGoal(Goal goal) {
        sendGoal(goal, null);
    }

    /**
     * Track Event
     *
     * This method allows you to send event data for a subscriber. These events can
     * be used to start or exit workflows.
     * You can create and manage workflows from the PushEngage Dashboard.
     *
     * @param event    The {@link TrackEvent} object containing the event payload.
     *                 - eventName: String (required) - The name of the event.
     *                 - provider: String (optional) - The provider name (defaults
     *                   to "PushEngage").
     *                 - eventType: String (optional) - The event type (defaults to
     *                   "PushEngage.CustomEvent").
     *                 - profileId: String (optional) - The profile ID of the
     *                   subscriber.
     *                 - data: Map&lt;String, Object&gt; (optional) - Custom data.
     *                   Values should be strings, numbers, or booleans.
     * @param callback A {@link PushEngageResponseCallback} for async result. May be
     *                 null if the caller does not care about the outcome.
     *
     *                 Example usage:
     *                 {@code
     *                 Map<String, Object> eventData = new HashMap<>();
     *                 eventData.put("product_id", "123");
     *                 eventData.put("product_name", "Product Name");
     *                 TrackEvent event = new TrackEvent("MySite.AddToCart", eventData);
     *
     *                 PushEngage.trackEvent(event, new PushEngageResponseCallback() {
     *                     @Override
     *                     public void onSuccess(Object responseObject) {
     *                         // Event tracked successfully
     *                     }
     *                     @Override
     *                     public void onFailure(Integer errorCode, String errorMessage) {
     *                         // Handle error
     *                     }
     *                 });
     *                 }
     */
    public static void trackEvent(TrackEvent event, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("trackEvent", callback);
        if (inst == null) return;
        if (event == null) {
            if (callback != null) callback.onFailure(400, "TrackEvent cannot be null");
            return;
        }
        inst.peManager.trackEvent(event, callback);
    }

    /**
     * Track Event (no callback).
     *
     * Fire-and-forget overload for {@link #trackEvent(TrackEvent, PushEngageResponseCallback)}.
     *
     * @param event The {@link TrackEvent} to send.
     */
    public static void trackEvent(TrackEvent event) {
        trackEvent(event, null);
    }

    /**
     * Adds an alert to be triggered with the provided callback for handling the
     * response.
     *
     * @param alert    The {@link TriggerAlert} object representing the alert to be
     *                 added.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     *
     *                 Example usage:
     *                 val triggerAlert = TriggerAlert(
     *                 TriggerAlertType.inventory,
     *                 "product_id",
     *                 "link",
     *                 20.0)
     *
     *                 PushEngage.addAlert(triggerAlert, object :
     *                 PushEngageResponseCallback {
     *                 override fun onSuccess(responseObject: Any?) {
     *                 Toast.makeText(this@AddAlertActivity, "Add Alert
     *                 Successfully", Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 override fun onFailure(errorCode: Int?, errorMessage:
     *                 String?) {
     *                 Toast.makeText(this@AddAlertActivity, errorMessage,
     *                 Toast.LENGTH_LONG).show()
     *                 }
     *
     *                 })
     */
    public static void addAlert(TriggerAlert alert, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("addAlert", callback);
        if (inst == null) return;
        inst.peManager.addAlert(alert, callback);
    }

    /**
     * Adds an alert to be triggered.
     *
     * @param alert The {@link TriggerAlert} object representing the alert to be
     *              added.
     *
     *              Example usage:
     *              val triggerAlert = TriggerAlert(
     *              TriggerAlertType.inventory,
     *              "product_id",
     *              "link",
     *              20.0)
     *
     *              PushEngage.addAlert(triggerAlert)
     */
    public static void addAlert(TriggerAlert alert) {
        addAlert(alert, null);
    }

    private static FirebaseOptions firebaseOptionsOrNull() {
        try {
            FirebaseApp app = FirebaseApp.getInstance();
            return app != null ? app.getOptions() : null;
        } catch (Throwable t) {
            // FirebaseApp.getInstance() is documented to throw IllegalStateException
            // when Firebase isn't initialized; broaden the catch defensively so a
            // future Firebase SDK change can never crash the SDK sync callback.
            return null;
        }
    }

    /**
     * Runs the FCM-config validator with the provided server values and the local
     * Firebase configuration. Reports any mismatch as a catalogued integration error
     * (logged once per process, delivered to the error listener).
     *
     * <p>Visible to internal callers in sibling packages (e.g. {@code DataWorker})
     * so the weekly sync can detect dashboard drift between subscribes. Not part
     * of the public consumer API — see {@code @RestrictTo}.</p>
     *
     * @return {@code true} when a mismatch was detected (caller may short-circuit),
     *         {@code false} for Match / Skipped / FirebaseUnavailable.
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public static boolean runConfigValidation(String serverSenderId, String serverProjectId) {
        FcmConfigValidator.Result result = FcmConfigValidator.validate(
                serverSenderId, serverProjectId, firebaseOptionsOrNull());

        if (result instanceof FcmConfigValidator.Result.SenderMismatch) {
            FcmConfigValidator.Result.SenderMismatch r = (FcmConfigValidator.Result.SenderMismatch) result;
            PELog.integrationError(PEError.FCM_SENDER_ID_MISMATCH, r.getLocal(), r.getServer());
            return true;
        }
        if (result instanceof FcmConfigValidator.Result.ProjectMismatch) {
            FcmConfigValidator.Result.ProjectMismatch r = (FcmConfigValidator.Result.ProjectMismatch) result;
            PELog.integrationError(PEError.FCM_PROJECT_ID_MISMATCH, r.getLocal(), r.getServer());
            return true;
        }
        if (result instanceof FcmConfigValidator.Result.BothMismatch) {
            FcmConfigValidator.Result.BothMismatch r = (FcmConfigValidator.Result.BothMismatch) result;
            PELog.integrationError(PEError.FCM_CONFIG_BOTH_MISMATCH,
                    r.getLocalSender(), r.getLocalProject(), r.getServerSender(), r.getServerProject());
            return true;
        }
        if (result instanceof FcmConfigValidator.Result.FirebaseUnavailable) {
            PELog.d(PESubsystem.FCM, "FCM config validation skipped: FirebaseApp not initialized");
            return false;
        }
        // Match or Skipped: nothing to do
        return false;
    }

    private static boolean isAppIdValid(String appId) {
        return appId != null && !appId.trim().isEmpty();
    }

    /**
     * Adds the App ID verdict to {@code reports} without reporting it: PE-1001 when it is
     * missing or blank, PE-1002 when it is a placeholder, PE-1004 when it is usable but
     * has characters no PushEngage App ID has (see {@link PEAppId#hasAppIdShape}). Returns true when the App ID is usable and should be stored.
     */
    private static boolean checkAppId(String appId, List<Runnable> reports) {
        // Remembered for this process: a rejected placeholder is not stored, and sync, the
        // weekly worker and the checklist must not then call the App ID "missing".
        PEAppId.recordBuildVerdict(appId);
        if (!isAppIdValid(appId)) {
            reports.add(() -> PELog.integrationError(PEError.APP_ID_MISSING));
            return false;
        }
        if (PEAppId.isPlaceholder(appId)) {
            // Never persist a placeholder: every later sync would 404 against it.
            reports.add(() -> PELog.integrationError(PEError.APP_ID_PLACEHOLDER, appId.trim()));
            return false;
        }
        if (!PEAppId.hasAppIdShape(appId)) {
            reports.add(() -> PELog.integrationError(PEError.APP_ID_UNEXPECTED_FORMAT, appId.trim()));
        }
        return true;
    }

    /**
     * Interprets a Firebase token-fetch failure. Fires {@code FCM_LOCAL_CONFIG_INVALID}
     * when Firebase Installations rejects the install with BAD_CONFIG (the
     * google-services.json is invalid for this app per Firebase's records). Any
     * other failure first checks Google Play services (PE-3003 when it is missing,
     * disabled or too old), then logs the failure at DEBUG, so transient failures
     * aren't misclassified.
     */
    private static void handleFirebaseTokenFailure(Throwable ex) {
        PushEngage inst = instance;
        if (ex instanceof FirebaseInstallationsException) {
            FirebaseInstallationsException fisEx = (FirebaseInstallationsException) ex;
            if (fisEx.getStatus() == FirebaseInstallationsException.Status.BAD_CONFIG) {
                PELog.integrationError(PEError.FCM_LOCAL_CONFIG_INVALID);
                reportSetupOnce(inst, PESyncOutcome.notAttempted("no FCM token (Firebase rejected the configuration)"));
                return;
            }
        }
        if (inst != null && inst.context != null) {
            // Without Google Play services FCM can never issue a token: say so once (PE-3003).
            PEDeviceStateChecks.checkPlayServices(inst.context);
        }
        // Usually transient (offline, Play services busy); the next launch asks again. The
        // actionable causes are reported above as PE-5003 / PE-3003.
        PELog.d(PESubsystem.FCM, "Firebase token retrieval failed", ex);
        // No token means no sync this launch: the checklist prints here.
        reportSetupOnce(inst, PESyncOutcome.notAttempted("no FCM token"));
    }

    /**
     * Initiates an API call to synchronize the client device with data from the
     * server.
     * If successful, it triggers the subscription process or updating of subscriber
     * data based
     * on the site status and notification preferences.
     */
    private static void callAndroidSync() {
        PushEngage inst = requireInstance("callAndroidSync");
        if (inst == null) return;
        String siteKey = inst.prefs.getSiteKey();
        if (!isAppIdValid(siteKey)) {
            // Fail loud, fail local: never let the SDK fire /sites/{site_key}/sync/android
            // with an empty path segment. Do not increment retry counters — retrying a
            // misconfiguration helps no one and amplifies the request flood we're fixing.
            String placeholder = PEAppId.placeholderRejectedByBuild(siteKey);
            if (placeholder != null) {
                // build() was given a placeholder, said so (PE-1002) and stored nothing:
                // PE-1001 "missing" would contradict what the app passed.
                PELog.d(PESubsystem.SYNC, "Sync skipped: build() rejected the placeholder App ID \""
                        + placeholder + "\" (PE-1002); no App ID is stored.");
                reportSync(inst, PESyncOutcome.skipped("placeholder App ID"));
                return;
            }
            PELog.integrationError(PEError.APP_ID_MISSING);
            reportSync(inst, PESyncOutcome.skipped("no App ID"));
            return;
        }
        if (PEAppId.isPlaceholder(siteKey)) {
            // Builder.build() never stores a placeholder, but an older SDK version did.
            PELog.integrationError(PEError.APP_ID_PLACEHOLDER, siteKey.trim());
            reportSync(inst, PESyncOutcome.skipped("placeholder App ID"));
            return;
        }
        if (PEAppId.isRejectedBySync(siteKey)) {
            // Already reported for this App ID; the same request gets the same answer.
            PELog.d(PESubsystem.SYNC, "Sync skipped: the server rejected App ID \"" + siteKey.trim()
                    + "\" earlier in this launch.");
            reportSync(inst, PESyncOutcome.skipped("App ID rejected by the server"));
            return;
        }
        PELog.d(PESubsystem.SYNC, "Sync for SiteKey = " + siteKey + " called");
        if (PEUtilities.checkNetworkConnection(inst.context)) {
            // A different App ID (a new build()) takes over; the same one waits for its answer.
            if (siteKey.equals(inst.syncInFlightFor.getAndSet(siteKey))) {
                PELog.d(PESubsystem.SYNC, "Sync skipped: a sync for this App ID is already on its way.");
                return;
            }
            Call<AndroidSyncResponse> addRecordsResponseCall = RestClient.getBackendCdnClient(inst.context)
                    .androidSync(siteKey);
            // Its outcome (or the registration it starts) prints the setup checklist.
            inst.setupOutcomeInFlight.set(true);
            addRecordsResponseCall.enqueue(new Callback<AndroidSyncResponse>() {
                @Override
                public void onResponse(@NonNull Call<AndroidSyncResponse> call,
                        @NonNull Response<AndroidSyncResponse> response) {
                    inst.syncInFlightFor.compareAndSet(siteKey, null);
                    if (response.isSuccessful()) {
                        // This callback runs on the host's main thread: an empty (204) or
                        // incomplete body must not be dereferenced, or the host app crashes.
                        AndroidSyncResponse.Data syncData = PESyncResponse.usableData(response.body());
                        if (syncData == null) {
                            PELog.w(PESubsystem.SYNC, "Sync response was empty or incomplete; treating it as a failed sync.");
                            boolean retrying = retrySync(call);
                            reportSync(inst, PESyncOutcome.unusableResponse(retrying));
                            return;
                        }
                        if (syncData.getSiteStatus().equalsIgnoreCase(PEConstants.ACTIVE)) {
                            /*
                             * Updates preferences with the received server data.
                             */
                            PESyncResponse.applyActiveSite(syncData, inst.prefs);
                            inst.siteSyncRetryCount.set(0);

                            // Sync-time authoritative FCM-config check. On mismatch:
                            // logs, fires the listener, and skips the subscriber/add
                            // call below (the only thing that would create a
                            // permanently-undeliverable subscriber row on the server).
                            // Other local inst.prefs writes (isNotificationDisabled,
                            // isSubscriberDeleted) still run so the SDK's state
                            // reporting stays consistent.
                            boolean configMismatch = runConfigValidation(
                                    syncData.getFirebaseSenderId(),
                                    syncData.getFirebaseProjectId());

                            /*
                             * Checks if notifications are enabled and processes subscriber data
                             * accordingly.
                             */
                            NotificationManagerCompat notificationManagerCompat = NotificationManagerCompat
                                    .from(inst.context);
                            boolean areNotificationsEnabled = notificationManagerCompat.areNotificationsEnabled();
                            long longVal = areNotificationsEnabled ? 0 : 1;
                            inst.prefs.setIsNotificationDisabled(longVal);
                            // The app unsubscribed this device (unsubscribe()), possibly after
                            // this sync or its retry was scheduled: registering would undo that
                            // (QA #58). Only subscribe(activity, callback) registers it again.
                            boolean unsubscribed = inst.prefs.isManuallyUnsubscribed();
                            if (unsubscribed) {
                                PELog.d(PESubsystem.SYNC, "Registration skipped: the app unsubscribed this device.");
                            }
                            boolean registering = false;
                            if (!areNotificationsEnabled) {
                                if (!inst.prefs.getDeleteOnNotificationDisable()) {
                                    if (!configMismatch && !unsubscribed) {
                                        callAddSubscriberAPI();
                                        registering = true;
                                    }
                                } else {
                                    inst.prefs.setIsSubscriberDeleted(true);
                                }
                            } else {
                                if (!configMismatch && !unsubscribed) {
                                    callAddSubscriberAPI();
                                    registering = true;
                                }
                            }
                            // A registration reports the checklist when its result is in,
                            // so "Subscribed" is not shown as missing while it is in flight;
                            // the sync's own outcome is recorded for it.
                            if (registering) {
                                inst.recordFirstSyncOutcome(PESyncOutcome.ok());
                            } else {
                                reportSync(inst, PESyncOutcome.ok());
                            }
                        } else {
                            /*
                             * Handles server response indicating non-active site status.
                             */
                            inst.prefs.setIsSubscriberDeleted(true);
                            PELog.integrationErrorKeyed(PEError.SITE_INACTIVE, siteKey, siteKey,
                                    syncData.getSiteStatus());
                            // The request worked; the "Site status" row shows the problem.
                            reportSync(inst, PESyncOutcome.ok());
                        }
                    } else if (PEHttpError.isConfigurationError(response)) {
                        // A 4xx from the API means the request itself is wrong (unknown App
                        // ID, bad site): the same request seconds later gets the same answer,
                        // so it is reported once per App ID per process and not sent again in
                        // this launch (PEAppId.isRejectedBySync, above). The next launch tries
                        // again, and the developer sees the error on every launch until it is
                        // fixed. RestClient's 404 re-registration interceptor does not see this
                        // response: it only acts on the BASE host, and sync uses BASE_CDN.
                        PEHttpError.reportSyncRejection(siteKey, response);
                        reportSync(inst, PESyncOutcome.rejected(response.code()));
                    } else {
                        // A 5xx, a transient 4xx (408, 429, ...) or a non-API response (an
                        // error page from a CDN, WAF, captive portal or proxy): operational,
                        // nothing to do with the App ID.
                        PELog.d(PESubsystem.SYNC, "Sync failed with " + PEHttpError.describe(response) + "; will retry.");
                        boolean retrying = retrySync(call);
                        reportSync(inst, PESyncOutcome.httpFailed(PEHttpError.describe(response), retrying));
                    }
                }

                @Override
                public void onFailure(@NonNull Call<AndroidSyncResponse> call, @NonNull Throwable t) {
                    inst.syncInFlightFor.compareAndSet(siteKey, null);
                    PELog.d(PESubsystem.SYNC, "Sync network failure; will retry.", t);
                    boolean retrying = retrySync(call);
                    reportSync(inst, PESyncOutcome.networkError(retrying));
                }

                /**
                 * Bounded retry shared by HTTP errors, network failures and unusable bodies.
                 * Returns whether a retry was scheduled (false once retries are used up).
                 */
                private boolean retrySync(Call<AndroidSyncResponse> call) {
                    if (inst.siteSyncRetryCount.incrementAndGet() <= RETRY_COUNT) {
                        final Callback<AndroidSyncResponse> callback = this;
                        retryScheduler.schedule(() -> {
                            if (retryStillWanted(inst, siteKey, PESubsystem.SYNC, "Sync")) {
                                inst.syncInFlightFor.set(siteKey);
                                call.clone().enqueue(callback);
                            }
                        }, DELAY);
                        return true;
                    }
                    PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "sync/android",
                            RETRY_COUNT + 1, "sync/android");
                    return false;
                }
            });
        } else {
            boolean retrying = inst.siteSyncRetryCount.incrementAndGet() <= RETRY_COUNT;
            if (retrying) {
                retryScheduler.schedule(() -> {
                    if (retryStillWanted(inst, siteKey, PESubsystem.SYNC, "Sync")) {
                        callAndroidSync();
                    }
                }, DELAY);
            } else {
                // Same key as the online branches: one PE-2004 per endpoint per process.
                PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "sync/android",
                        RETRY_COUNT + 1, "sync/android: no network connection");
            }
            reportSync(inst, PESyncOutcome.noNetwork(retrying));
        }
    }

    /**
     * Prints the setup checklist ({@link PESetupReport}) at DEBUG, once per process, from
     * whichever launch path first knows how this launch went, with {@code syncOutcome} as
     * its "Sync" row:
     * <ul>
     * <li>the first sync attempt's result: a response or network failure (even one that
     *     will be retried), no network, or an unusable App ID ({@link #reportSync});
     * <li>a registration that sync started: its result, so "Subscribed" reflects it, with
     *     the sync's recorded outcome;
     * <li>a launch that starts no sync: maybeAutoSubscribe() (already registered, permission
     *     not granted, unsubscribed by the app), subscribe() (no google-services.json, or
     *     already registered with the same token), or an FCM token failure;
     * <li>otherwise build()'s one-shot fallback after {@link #SETUP_REPORT_FALLBACK_MS}.
     * </ul>
     * {@code null} prints "no result yet". Never called under INIT_LOCK.
     */
    private static void reportSetupOnce(PushEngage inst, @Nullable PESyncOutcome syncOutcome) {
        if (inst != null) {
            // Every outcome of a token request, sync or registration comes through here.
            inst.setupOutcomeInFlight.set(false);
        }
        if (inst != null && inst.context != null && inst.prefs != null) {
            PESetupReport.logOnce(inst.context, inst.prefs,
                    syncOutcome != null ? syncOutcome : inst.firstSyncOutcome);
        }
    }

    /** A sync attempt's outcome: recorded if it is the first, then the checklist (once). */
    private static void reportSync(PushEngage inst, PESyncOutcome outcome) {
        inst.recordFirstSyncOutcome(outcome);
        reportSetupOnce(inst, inst.firstSyncOutcome);
    }

    /** Keeps the first sync attempt's outcome for a checklist printed later (by a registration). */
    private void recordFirstSyncOutcome(PESyncOutcome outcome) {
        synchronized (this) {
            if (firstSyncOutcome == null) firstSyncOutcome = outcome;
        }
    }

    /**
     * Whether a retry scheduled for {@code siteKey} should still run when its delay is up.
     * Not if the App ID changed since (a re-init with another key: the retry would send the
     * old one). A stale retry is dropped, never re-aimed at the current key.
     */
    private static boolean retryStillWanted(PushEngage inst, String siteKey, PESubsystem sub, String what) {
        PEPrefs prefs = inst.prefs;
        if (prefs == null) return false;
        if (!TextUtils.equals(siteKey, prefs.getSiteKey())) {
            PELog.d(sub, what + " retry dropped: the App ID changed after it was scheduled.");
            return false;
        }
        return true;
    }

    /**
     * {@link #retryStillWanted} for a subscriber/add retry, which is also pointless once the
     * user has unsubscribed since this registration started ({@code unsubscribe()}:
     * re-registering would undo it) or another registration has stored a new subscriber hash
     * meanwhile. Only an unsubscribe during the wait counts: the flag may already be set when
     * the registration starts (subscribe(activity, callback) after unsubscribe(), via the
     * permission prompt), and that registration's retry must still run.
     */
    private static boolean addSubscriberRetryStillWanted(PushEngage inst, String siteKey, String hashAtStart,
            boolean unsubscribedAtStart) {
        if (!retryStillWanted(inst, siteKey, PESubsystem.SUBSCRIBE, "subscriber/add")) return false;
        if (!unsubscribedAtStart && inst.prefs.isManuallyUnsubscribed()) {
            PELog.d(PESubsystem.SUBSCRIBE, "subscriber/add retry dropped: the user unsubscribed.");
            return false;
        }
        String hash = inst.prefs.getHash();
        if (!TextUtils.isEmpty(hash) && !TextUtils.equals(hash, hashAtStart)) {
            PELog.d(PESubsystem.SUBSCRIBE, "subscriber/add retry dropped: the device was registered meanwhile.");
            return false;
        }
        return true;
    }

    /**
     * Sends the "unsubscribed" status update {@link #unsubscribe} sends, for a subscriber the
     * server created after the user had unsubscribed (a registration that was already in
     * flight). Best effort: a failure is logged and the local flag stays set either way, so
     * nothing on this device registers the user again until the app calls subscribe().
     */
    private static void sendUnsubscribedStatus(PushEngage inst, String hash) {
        UpdateSubscriberStatusRequest request = new UpdateSubscriberStatusRequest(
                inst.prefs.getSiteId(),
                hash,
                1L, // 1 = unsubscribed
                inst.prefs.getDeleteOnNotificationDisable());
        RestClient.getBackendClient(inst.context).updateSubscriberStatus(request).enqueue(new Callback<NetworkResponse>() {
            @Override
            public void onResponse(@NonNull Call<NetworkResponse> call, @NonNull Response<NetworkResponse> response) {
                if (!response.isSuccessful()) {
                    PELog.d(PESubsystem.SUBSCRIBE, "Unsubscribed status update failed with " + PEHttpError.describe(response));
                }
            }

            @Override
            public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                PELog.d(PESubsystem.SUBSCRIBE, "Unsubscribed status update failed", t);
            }
        });
    }

    private static Boolean isTablet() {
        PushEngage inst = requireInstance("isTablet");
        if (inst == null) return false;
        return inst.context.getResources().getBoolean(R.bool.is_tablet);
    }

    /**
     * Initiates an API call to add the client as a subscriber, sending necessary
     * device and
     * app information to the server for registration.
     */
    public static void callAddSubscriberAPI() {
        PushEngage inst = requireInstance("callAddSubscriberAPI");
        if (inst == null) return;
        // The App ID this registration is for: a retry is dropped if the stored key has
        // changed by the time it runs.
        final String siteKey = inst.prefs.getSiteKey();
        // The hash when this registration started: a retry is dropped if another registration
        // stored a new one meanwhile. A hash that was already stored is not enough: the
        // daily worker and subscribe(activity, callback) re-register a subscriber the server
        // deleted while its old hash is still in prefs, and those retries must still run.
        final String hashAtStart = inst.prefs.getHash();
        // Whether the user had unsubscribed when this registration started: a retry is
        // dropped only if they unsubscribe while it waits.
        final boolean unsubscribedAtStart = inst.prefs.isManuallyUnsubscribed();
        String timeZone = PEUtilities.getTimeZone();
        String language = Locale.getDefault().getLanguage();
        String device = "";
        if (isTablet()) {
            device = PEConstants.TABLET;
        } else {
            device = PEConstants.MOBILE;
        }
        String deviceName = Build.MANUFACTURER + " " + Build.MODEL;
        String deviceModel = Build.MODEL;
        String deviceManufacturer = Build.MANUFACTURER;
        String deviceVersion = Build.VERSION.RELEASE;
        String packageName = inst.context.getPackageName();

        int width = Resources.getSystem().getDisplayMetrics().widthPixels;
        int height = Resources.getSystem().getDisplayMetrics().heightPixels;
        String screenSize = width + "*" + height;

        AddSubscriberRequest addSubscriberRequest = new AddSubscriberRequest();
        AddSubscriberRequest.Subscription subscription = addSubscriberRequest.new Subscription(inst.prefs.getDeviceToken(),
                String.valueOf(inst.prefs.getProjectId()));
        addSubscriberRequest = new AddSubscriberRequest(inst.prefs.getSiteId(), subscription, PEConstants.ANDROID, device,
                deviceVersion, deviceModel, deviceManufacturer, timeZone, language, deviceName, screenSize, packageName,
                inst.prefs.isNotificationDisabled());
        if (PEUtilities.checkNetworkConnection(inst.context)) {
            Call<AddSubscriberResponse> addSubscriberResponseCall = RestClient.getBackendClient(inst.context).addSubscriber(
                    addSubscriberRequest, getSdkVersion(), String.valueOf(inst.prefs.getEu()),
                    String.valueOf(inst.prefs.isGeoFetch()));
            addSubscriberResponseCall.enqueue(new Callback<AddSubscriberResponse>() {
                @Override
                public void onResponse(@NonNull Call<AddSubscriberResponse> call,
                        @NonNull Response<AddSubscriberResponse> response) {
                    // Main-thread callback: a 2xx with an empty body or no hash is a failed
                    // registration, not something to dereference.
                    String subscriberHash = response.isSuccessful() ? PESyncResponse.usableHash(response.body()) : null;
                    if (subscriberHash != null) {
                        inst.prefs.setHash(subscriberHash);
                        inst.prefs.setIsSubscriberDeleted(false);
                        if (!unsubscribedAtStart && inst.prefs.isManuallyUnsubscribed()) {
                            // The user unsubscribed while this registration was in flight, so
                            // the server now has an active subscriber they opted out of (QA
                            // #58). Clearing the flag here undid the unsubscribe. Instead the
                            // flag stays, the hash is kept (so a later subscribe() reactivates
                            // this subscriber rather than creating another), and the server is
                            // sent the same status update unsubscribe() sends.
                            PELog.d(PESubsystem.SUBSCRIBE,
                                    "Registration answered after the app unsubscribed; marking it unsubscribed.");
                            sendUnsubscribedStatus(inst, subscriberHash);
                        } else {
                            // A registration started while the flag was already set is an
                            // explicit subscribe(activity, callback): it clears the flag.
                            inst.prefs.setIsManuallyUnsubscribed(false);
                        }
                        inst.addSubscribeRetryCount.set(0);
                        enableWeeklyDataSync();
                        enableDailyDataSync();
                    } else if (PEHttpError.isConfigurationError(response)) {
                        // A 4xx from the API means the request itself is wrong; retrying sends
                        // the same rejected body. Report the server's reason once per App ID per
                        // process and stop for this launch; the next launch tries again.
                        // RestClient's 404 re-registration interceptor skips subscriber/add
                        // (isSubscriberAddRequest), so a 404 arrives here unchanged and is
                        // reported like any other 4xx. No remote ErrorLogRequest either (it is
                        // for exhausted retries only).
                        PELog.integrationErrorKeyed(PEError.SUBSCRIBER_REJECTED, siteKey, response.code(),
                                PEHttpError.serverMessage(response));
                    } else {
                        // A 5xx, a transient 4xx (408, 429, ...), a non-API response from a CDN,
                        // WAF, captive portal or proxy, or a 2xx without a usable hash: retry.
                        int attempt = inst.addSubscribeRetryCount.incrementAndGet();
                        if (attempt <= RETRY_COUNT) {
                            PELog.d(PESubsystem.SUBSCRIBE, "subscriber/add failed (" + PEHttpError.describe(response)
                                    + (response.isSuccessful() ? ", no subscriber hash" : "")
                                    + "); retry " + attempt + " of " + RETRY_COUNT);
                            final Callback<AddSubscriberResponse> callback = this;
                            retryScheduler.schedule(() -> {
                                if (addSubscriberRetryStillWanted(inst, siteKey, hashAtStart, unsubscribedAtStart)) {
                                    call.clone().enqueue(callback);
                                }
                            }, DELAY);
                        } else {
                            PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "subscriber/add",
                                    RETRY_COUNT + 1, "subscriber/add HTTP " + response.code());
                            String jsonStr = gson.toJson(response.body());
                            ErrorLogRequest errorLogRequest = new ErrorLogRequest();
                            ErrorLogRequest.Data data = errorLogRequest.new Data("callAddSubscriberAPI",
                                    inst.prefs.getHash(), PEConstants.MOBILE, PEUtilities.getTimeZone(), jsonStr);
                            errorLogRequest.setApp(PEConstants.ANDROID_SDK);
                            errorLogRequest.setName(PEConstants.RECORD_SUBSCRIPTION_FAILED);
                            errorLogRequest.setData(data);
                            PEUtilities.addLogs(inst.context, TAG, errorLogRequest);
                        }
                    }
                    reportSetupOnce(inst, null);
                }

                @Override
                public void onFailure(@NonNull Call<AddSubscriberResponse> call, @NonNull Throwable t) {
                    int attempt = inst.addSubscribeRetryCount.incrementAndGet();
                    if (attempt <= RETRY_COUNT) {
                        PELog.d(PESubsystem.SUBSCRIBE, "subscriber/add network failure; retry " + attempt
                                + " of " + RETRY_COUNT, t);
                        final Callback<AddSubscriberResponse> callback = this;
                        retryScheduler.schedule(() -> {
                            if (addSubscriberRetryStillWanted(inst, siteKey, hashAtStart, unsubscribedAtStart)) {
                                call.clone().enqueue(callback);
                            }
                        }, DELAY);
                    } else {
                        // Same key as the HTTP branch: one PE-2004 per endpoint per process.
                        PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "subscriber/add",
                                RETRY_COUNT + 1, String.valueOf(t));
                        ErrorLogRequest errorLogRequest = new ErrorLogRequest();
                        ErrorLogRequest.Data data = errorLogRequest.new Data("callAddSubscriberAPI", inst.prefs.getHash(),
                                PEConstants.MOBILE, PEUtilities.getTimeZone(), t.getMessage());
                        errorLogRequest.setApp(PEConstants.ANDROID_SDK);
                        errorLogRequest.setName(PEConstants.RECORD_SUBSCRIPTION_FAILED);
                        errorLogRequest.setData(data);
                        PEUtilities.addLogs(inst.context, TAG, errorLogRequest);
                    }
                    reportSetupOnce(inst, null);
                }
            });
        } else {
            if (inst.addSubscribeRetryCount.incrementAndGet() <= RETRY_COUNT) {
                retryScheduler.schedule(() -> {
                    if (addSubscriberRetryStillWanted(inst, siteKey, hashAtStart, unsubscribedAtStart)) {
                        callAddSubscriberAPI();
                    }
                }, DELAY);
            } else {
                // Same key as the online branches: one PE-2004 per endpoint per process.
                PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "subscriber/add",
                        RETRY_COUNT + 1, "subscriber/add: no network connection");
            }
            reportSetupOnce(inst, null);
        }
    }

    /**
     * Retrieves the last notification payload data received by the client app.
     *
     * @return A {@code String} representing the last notification payload data
     *         stored in preferences.
     */
    private static String getLastNotificationPayload() {
        PushEngage inst = requireInstance("getLastNotificationPayload");
        if (inst == null) return "";
        return inst.prefs.getPayload();
    }

    /**
     * Enables a weekly synchronization task for subscriber data. This method
     * schedules a periodic
     * work request to run the {@link WeeklySyncDataWorker} at regular intervals.
     * The worker performs data synchronization tasks related to subscribers on a
     * weekly basis.
     */
    private static void enableWeeklyDataSync() {
        PushEngage inst = requireInstance("enableWeeklyDataSync");
        if (inst == null) return;
        /*
         * Network constraint to ensure the device is connected to the network for
         * synchronization.
         */
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        /*
         * Configures a periodic work request to run the WeeklySyncDataWorker every 7
         * days with a 1-hour
         * flex interval. The worker performs synchronization tasks related to
         * subscriber data.
         */
        PeriodicWorkRequest periodicSyncDataWork = new PeriodicWorkRequest.Builder(WeeklySyncDataWorker.class, 7,
                TimeUnit.DAYS, 1, // flex interval - worker will run somewhen within this period of time, but at
                                  // the end of repeating interval
                TimeUnit.HOURS)
                .addTag(PEConstants.WEEKLY_SYNC_DATA)
                .setConstraints(constraints)
                // setting a backoff in case the work needs to retry
                .setBackoffCriteria(BackoffPolicy.LINEAR, PeriodicWorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .build();

        enqueuePeriodicWork(inst.context, PEConstants.WEEKLY_SYNC_DATA, periodicSyncDataWork,
                "weekly-sync-schedule",
                "Weekly site sync is not scheduled because WorkManager is not initialized; "
                        + "PushEngage site settings are not refreshed in the background.");
    }

    /**
     * Enables a daily synchronization task for checking notification permissions.
     * This method schedules a periodic work request to run the
     * {@link DailySyncDataWorker}
     * at regular intervals. The worker checks notification permissions and performs
     * related tasks daily.
     */
    private static void enableDailyDataSync() {
        PushEngage inst = requireInstance("enableDailyDataSync");
        if (inst == null) return;
        /*
         * Network constraint to ensure the device is connected to the network for
         * synchronization.
         */
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        /*
         * Configures a periodic work request to run the DailySyncDataWorker every 30
         * minutes with a
         * 5-minute flex interval. The worker checks notification permissions and
         * performs related tasks daily.
         */
        PeriodicWorkRequest periodicSyncDataWork = new PeriodicWorkRequest.Builder(DailySyncDataWorker.class, 30,
                TimeUnit.MINUTES, 5,
                TimeUnit.MINUTES)
                .addTag(PEConstants.DAILY_SYNC_DATA)
                .setConstraints(constraints)
                // setting a backoff in case the work needs to retry
                .setBackoffCriteria(BackoffPolicy.LINEAR, PeriodicWorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .build();

        /*
         * Enqueues the unique periodic work request with a specific tag and existing
         * periodic work policy.
         */
        enqueuePeriodicWork(inst.context, PEConstants.DAILY_SYNC_DATA, periodicSyncDataWork,
                "daily-sync-schedule",
                "Notification permission check is not scheduled because WorkManager is not initialized; "
                        + "PushEngage is not told when the user turns notifications off or on in system settings.");
    }

    /**
     * Enqueues {@code request} as unique periodic work, keeping an existing one. Called from
     * subscriber/add's main-thread callback, so it must not throw: WorkManager.getInstance
     * throws IllegalStateException when the host removed WorkManager's default initializer
     * and does not initialize it itself. That is a host integration problem the host can fix,
     * so it is a WARN, once per worker per process; registration itself still succeeds.
     */
    private static void enqueuePeriodicWork(Context context, String uniqueName, PeriodicWorkRequest request,
            String warnKey, String warning) {
        try {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    uniqueName, ExistingPeriodicWorkPolicy.KEEP, request);
        } catch (IllegalStateException e) {
            PELog.wOnce(PESubsystem.SYNC, warnKey, warning + "\n"
                    + "Fix: if you removed WorkManager's default initializer from your manifest, "
                    + "implement Configuration.Provider in your Application", e);
        } catch (Exception e) {
            PELog.d(PESubsystem.SYNC, "Could not schedule " + uniqueName + " (WorkManager)", e);
        }
    }

    /**
     * Initiates an API call to retrieve subscriber details based on the provided
     * list of values.
     *
     * @param values   A {@code List<String>} containing subscriber-related values
     *                 for the API request.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks along with the subscriber data
     *                 if successful.
     */
    public static void getSubscriberDetails(List<String> values, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("getSubscriberDetails", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            // Convert List<String> to comma-separated string
            String fieldsString = String.join(",", values);
            Call<NetworkResponse> subscriberDetailsResponseCall = RestClient.getBackendClient(inst.context)
                    .subscriberDetails(inst.prefs.getHash(), fieldsString);
            subscriberDetailsResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        NetworkResponse genericResponse = response.body();
                        if (callback != null && genericResponse != null)
                            callback.onSuccess(genericResponse.getData());
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Initiates an API call to retrieve subscriber attributes associated with the
     * subscriber hash.
     *
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks along with the subscriber
     *                 attributes if successful.
     */
    public static void getSubscriberAttributes(PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("getSubscriberAttributes", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            Call<NetworkResponse> getSubscriberAttributesResponseCall = RestClient.getBackendClient(inst.context)
                    .getSubscriberAttributes(inst.prefs.getHash());
            getSubscriberAttributesResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        NetworkResponse genericResponse = response.body();
                        if (callback != null && genericResponse != null)
                            callback.onSuccess(genericResponse.getData());
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, validationResult);
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Initiates an API call to delete specified subscriber attributes associated
     * with the subscriber.
     * This method allows deletion of multiple attributes at once.
     *
     * @param values A {@code List<String>} containing attribute names to be
     *               deleted.
     */
    public static void deleteSubscriberAttributes(List<String> values) {
        deleteSubscriberAttributes(values, null);
    }

    /**
     * Initiates an API call to delete specified subscriber attributes associated
     * with the subscriber.
     * This method allows deletion of multiple attributes at once and provides a
     * callback for handling
     * the API response asynchronously.
     *
     * @param values   A {@code List<String>} containing attribute names to be
     *                 deleted.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     */
    public static void deleteSubscriberAttributes(List<String> values, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("deleteSubscriberAttributes", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            Call<NetworkResponse> deleteSubscriberAttributesResponseCall = RestClient.getBackendClient(inst.context)
                    .deleteSubscriberAttributes(inst.prefs.getHash(), values);
            deleteSubscriberAttributesResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Updates attributes of a subscriber. If an attribute with the specified key
     * already exists, the existing value will be replaced.
     * Does not provide a callback for API response handling.
     *
     * @param obj A {@link JSONObject} containing the subscriber attributes to be
     *            added.
     */
    public static void addSubscriberAttributes(JSONObject obj) {
        addSubscriberAttributes(obj, null);
    }

    /**
     * Updates attributes of a subscriber. If an attribute with the specified key
     * already exists, the existing value will be replaced.
     * Provides a callback for handling the API response asynchronously.
     *
     * @param obj      A {@link JSONObject} containing the subscriber attributes to
     *                 be added.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     */
    public static void addSubscriberAttributes(JSONObject obj, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("addSubscriberAttributes", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            JsonParser jsonParser = new JsonParser();
            JsonObject jsonObject = (JsonObject) jsonParser.parse(obj.toString());
            Call<NetworkResponse> addSubscriberAttributesResponseCall = RestClient.getBackendClient(inst.context)
                    .addAttributes(inst.prefs.getHash(), jsonObject);
            addSubscriberAttributesResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Sets attributes of a subscriber replacing any previously associated
     * attributes.
     * This method allows updating multiple attributes at once and does not provide
     * a callback for API response handling.
     *
     * @param obj A {@link JSONObject} containing the updated subscriber attributes.
     */
    public static void setSubscriberAttributes(JSONObject obj) {
        setSubscriberAttributes(obj, null);
    }

    /**
     * Sets attributes of a subscriber replacing any previously associated
     * attributes.
     * This method allows updating multiple attributes at once and provides a
     * callback for handling
     * the API response asynchronously.
     *
     * @param obj      A {@link JSONObject} containing the updated subscriber
     *                 attributes.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     */
    public static void setSubscriberAttributes(JSONObject obj, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("setSubscriberAttributes", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            JsonParser jsonParser = new JsonParser();
            JsonObject jsonObject = (JsonObject) jsonParser.parse(obj.toString());
            Call<NetworkResponse> addSubscriberAttributesResponseCall = RestClient.getBackendClient(inst.context)
                    .setAttributes(inst.prefs.getHash(), jsonObject);
            addSubscriberAttributesResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Initiates an API call to associate a profile ID with the subscriber.
     * This method allows adding a profile ID and does not provide a callback for
     * API response handling.
     *
     * @param profileId A {@link String} representing the profile ID to be
     *                  associated with the subscriber.
     */
    public static void addProfileId(String profileId) {
        addProfileId(profileId, null);
    }

    /**
     * Initiates an API call to associate a profile ID with the subscriber.
     * This method allows adding a profile ID and provides a callback for handling
     * the API response asynchronously.
     *
     * @param profileId A {@link String} representing the profile ID to be
     *                  associated with the subscriber.
     * @param callback  A callback interface to handle API response asynchronously.
     *                  Implement the {@link PushEngageResponseCallback} interface
     *                  to receive
     *                  success or failure callbacks.
     */
    public static void addProfileId(String profileId, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("addProfileId", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            AddProfileIdRequest addProfileIdRequest = new AddProfileIdRequest(
                    inst.prefs.getHash(), profileId, inst.prefs.getSiteId(), PEConstants.ANDROID);
            Call<NetworkResponse> addProfileIdResponseCall = RestClient.getBackendClient(inst.context)
                    .addProfileId(addProfileIdRequest);
            addProfileIdResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        // Keep the subscriber-fields cache in sync so a later
                        // identify({profile_id: x}) can short-circuit.
                        inst.prefs.mergeSubscriberFields(
                                java.util.Collections.<String, Object>singletonMap("profile_id", profileId));
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Upserts the predefined personal fields for the current subscriber.
     *
     * Mirrors the Web SDK {@code identify(subscriberFields)} method. Valid keys
     * are restricted to the 12 predefined subscriber fields: first_name,
     * last_name, email, phone, gender, dob, language, profile_id, country,
     * city, state, zip. Values must be String, Number, or Boolean. A numeric
     * profile_id is automatically coerced to its String form before the call.
     *
     * This method does not provide a callback for API response handling.
     *
     * @param fields A {@link JSONObject} of subscriber fields to upsert.
     */
    public static void identify(JSONObject fields) {
        identify(fields, null);
    }

    /**
     * Upserts the predefined personal fields for the current subscriber and
     * delivers the result asynchronously.
     *
     * If every requested field already matches the locally cached value, the
     * call short-circuits with {@code callback.onSuccess(null)} and no
     * network request is sent.
     *
     * @param fields   A {@link JSONObject} of subscriber fields to upsert.
     * @param callback A {@link PushEngageResponseCallback} for result delivery.
     *                 May be null.
     */
    public static void identify(JSONObject fields, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("identify", callback);
        if (inst == null) return;
        PESubscriberFieldsHandler.INSTANCE.identify(inst.context, inst.prefs, fields, callback);
    }

    /**
     * Removes a set of predefined personal fields from the current subscriber.
     *
     * Mirrors the Web SDK {@code logout(subscriberFieldNames)} method. Passing
     * {@code null} or an empty list defaults to the PII field set:
     * {@code [first_name, last_name, email, phone, gender, dob, profile_id]}.
     *
     * This method does not provide a callback for API response handling.
     *
     * @param fieldNames A list of field names to remove. {@code null} or empty
     *                   triggers the PII default set.
     */
    public static void logout(List<String> fieldNames) {
        logout(fieldNames, null);
    }

    /**
     * Removes a set of predefined personal fields from the current subscriber
     * and delivers the result asynchronously.
     *
     * If none of the requested field names exist in the locally cached
     * subscriber data, the call short-circuits with
     * {@code callback.onSuccess(null)} and no network request is sent.
     *
     * @param fieldNames A list of field names to remove. {@code null} or empty
     *                   triggers the PII default set.
     * @param callback   A {@link PushEngageResponseCallback} for result
     *                   delivery. May be null.
     */
    public static void logout(List<String> fieldNames, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("logout", callback);
        if (inst == null) return;
        PESubscriberFieldsHandler.INSTANCE.logout(inst.context, inst.prefs, fieldNames, callback);
    }

    /**
     * Initiates an API call to add segments.
     * This method allows the addition of subscriber to a segment.
     *
     * @param segmentId A list of segment IDs to be added.
     */
    public static void addSegment(List<String> segmentId) {
        addSegment(segmentId, null);
    }

    /**
     * Initiates an API call to add segments with a callback for handling the
     * response.
     * This method allows the addition of subscriber to a segment and provides a
     * callback
     * mechanism to handle the success or failure response from the server.
     *
     * @param segmentId A list of segment IDs to be added.
     * @param callback  A callback interface to handle API response asynchronously.
     *                  Implement the {@link PushEngageResponseCallback} interface
     *                  to receive
     *                  success or failure callbacks.
     */
    public static void addSegment(List<String> segmentId, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("addSegment", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            AddSegmentRequest addSegmentRequest = new AddSegmentRequest(inst.prefs.getHash(), segmentId, inst.prefs.getSiteId(),
                    PEConstants.ANDROID);
            Call<NetworkResponse> addSegmentResponseCall = RestClient.getBackendClient(inst.context)
                    .addSegments(addSegmentRequest);
            addSegmentResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Initiates an API call to remove segments.
     * This method allows the removal of specified segments for a subscriber. It
     * does not provide a
     * callback for handling the success or failure response from the server.
     *
     * @param segmentId A list of segment IDs to be removed. Must not be null.
     */
    public static void removeSegment(List<String> segmentId) {
        removeSegment(segmentId, null);
    }

    /**
     * Initiates an API call to remove segments with a provided callback for
     * handling the response.
     * This method allows the removal of specified segments for a subscriber. It
     * provides a callback
     * mechanism to handle the success or failure response from the server.
     *
     * @param segmentId A list of segment IDs to be removed.
     * @param callback  A callback interface to handle API response asynchronously.
     *                  Implement the {@link PushEngageResponseCallback} interface
     *                  to receive
     *                  success or failure callbacks.
     */
    public static void removeSegment(List<String> segmentId, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("removeSegment", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            RemoveSegmentRequest removeSegmentRequest = new RemoveSegmentRequest(
                    inst.prefs.getHash(), segmentId, inst.prefs.getSiteId(), PEConstants.ANDROID);
            Call<NetworkResponse> removeSegmentResponseCall = RestClient.getBackendClient(inst.context)
                    .removeSegments(removeSegmentRequest);
            removeSegmentResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Initiates an API call to add dynamic segments with a provided list of
     * segments and a callback for handling the response.
     * This method allows the addition of dynamic segments to a subscriber's
     * profile. Dynamic segments are defined by a list
     * of segment objects containing specific criteria.
     *
     * @param segments A list of segment objects representing dynamic segments to be
     *                 added. Must not be null.
     */
    public static void addDynamicSegment(List<AddDynamicSegmentRequest.Segment> segments) {
        addDynamicSegment(segments, null);
    }

    /**
     * Initiates an API call to add dynamic segments with a provided list of
     * segments and a callback for handling the response.
     * This method allows the addition of dynamic segments to a subscriber's
     * profile. Dynamic segments are defined by a list
     * of segment objects containing specific criteria. It provides a callback
     * mechanism to handle the success or failure
     * response from the server.
     *
     * @param segments A list of segment objects representing dynamic segments to be
     *                 added. Must not be null.
     * @param callback A callback interface to handle API response asynchronously.
     *                 Implement the {@link PushEngageResponseCallback} interface to
     *                 receive
     *                 success or failure callbacks.
     */
    public static void addDynamicSegment(List<AddDynamicSegmentRequest.Segment> segments,
            PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("addDynamicSegment", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            AddDynamicSegmentRequest addDynamicSegmentRequest = new AddDynamicSegmentRequest(inst.prefs.getHash(),
                    inst.prefs.getSiteId(), PEConstants.ANDROID, segments);
            Call<NetworkResponse> addDynamicSegmentResponseCall = RestClient.getBackendClient(inst.context)
                    .addDynamicSegments(addDynamicSegmentRequest);
            addDynamicSegmentResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * API call to get Segment Hash Array
     *
     * @param segmentId
     * @param callback
     */
    private static void getSegmentHashArray(String segmentId, PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("getSegmentHashArray", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            SegmentHashArrayRequest segmentHashArrayRequest = new SegmentHashArrayRequest(inst.prefs.getHash(),
                    inst.prefs.getSiteId(), segmentId);
            Call<NetworkResponse> segmentHashArrayResponseCall = RestClient.getBackendClient(inst.context)
                    .getSegmentHashArray(segmentHashArrayRequest);
            segmentHashArrayResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * API call to check Subscriber Hash
     *
     * @param callback
     */
    private static void checkSubscriberHash(PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("checkSubscriberHash", callback);
        if (inst == null) return;
        String validationResult = PEUtilities.apiPreValidate(inst.context);
        if (validationResult.equalsIgnoreCase(PEConstants.VALID)) {
            Call<NetworkResponse> checkSubscriberHashResponseCall = RestClient.getBackendClient(inst.context)
                    .checkSubscriberHash(inst.prefs.getHash());
            checkSubscriberHashResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call,
                        @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        if (callback != null)
                            callback.onSuccess(null);
                    } else {
                        dispatchHttpFailure(response, callback, inst.context);
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (callback != null)
                        callback.onFailure(400, t.getMessage());
                }
            });
        } else {
            if (callback != null)
                callback.onFailure(400, validationResult);
        }
    }

    /**
     * Triggers an in-app message event with the specified name and parameters.
     *
     * This method allows you to trigger in-app messages that are configured to
     * display when a specific event occurs. The event name and any additional
     * parameters are used to determine which in-app messages should be displayed
     * to the user.
     *
     * @param eventName  The name of the event to trigger.
     * @param parameters Optional parameters to include with the event. These can
     *                   be used for additional targeting of in-app messages. Can
     *                   be null if no parameters are needed.
     * @param callback   A callback to be invoked when the operation completes.
     *                   Can be null.
     */
    public static void triggerIAMEvent(String eventName, Map<String, Object> parameters,
            PushEngageResponseCallback callback) {
        PushEngage inst = requireInstance("triggerIAMEvent", callback);
        if (inst == null)
            return;
        // An empty event name can only be a caller bug: it matches no campaign, so
        // without this the call reported success and the typo stayed silent. Same
        // message and code as trackEvent's guard (PEManager.trackEvent); the iOS SDK
        // reports the same message but has no numeric error code.
        if (eventName == null || eventName.isEmpty()) {
            if (callback != null)
                callback.onFailure(400, "Event name is required");
            return;
        }
        // NOTE: no apiPreValidate() here. That checks the notification site status
        // (set only by the push subscribe flow), which would fail in-app triggers
        // with "Site not active" on devices that never subscribed / granted
        // notification permission. In-app messaging is its own channel: triggering
        // works purely on locally-synced campaigns, and IAM's own active/inactive
        // gating happens at sync time (inactive → campaigns are purged, so nothing
        // is eligible to show anyway).
        try {
            // Conditions compare text, so a number's spelling decides whether it
            // matches. IAMScalarString renders an integral value without a decimal
            // point, so a React Native `120` — which reaches us as Double 120.0 —
            // matches a condition authored as "120", exactly as it does on iOS. A
            // plain toString() here spelled it "120.0" and it never matched.
            Map<String, String> stringParams = IAMScalarString.stringifyValues(parameters);

            // Use the IAM controller to process the trigger
            IAMController iamController = IAMControllerFactory.getInstance();
            iamController.processTrigger(eventName, stringParams);

            if (callback != null) {
                callback.onSuccess(null);
            }
        } catch (Exception e) {
            PELog.w(PESubsystem.IAM, "Error triggering in-app message", e);
            if (callback != null) {
                callback.onFailure(400, e.getMessage());
            }
        }
    }

    /**
     * Triggers an in-app message event with the specified name and parameters.
     *
     * @param eventName  The name of the event to trigger.
     * @param parameters Optional parameters to include with the event. These can
     *                   be used for additional targeting of in-app messages. Can
     *                   be null if no parameters are needed.
     */
    public static void triggerIAMEvent(String eventName, Map<String, Object> parameters) {
        triggerIAMEvent(eventName, parameters, null);
    }

    /**
     * Triggers an in-app message event with the specified name.
     *
     * @param eventName The name of the event to trigger.
     */
    public static void triggerIAMEvent(String eventName) {
        triggerIAMEvent(eventName, null, null);
    }

    /**
     * Sets a custom action handler for in-app messages.
     *
     * This method allows you to handle custom actions defined in in-app messages.
     * When a user interacts with a custom action in an in-app message, this
     * handler will be called. Route on {@code parameters.get("action")} (the
     * dashboard "Action name"); {@code actionId} is the button's internal key.
     *
     * @param handler The handler to receive custom actions. Pass null to remove
     *                the current handler.
     */
    public static void setIAMCustomActionHandler(IAMCustomActionHandler handler) {
        // Remember the handler even when the SDK is not initialized yet:
        // wrappers (React Native, Flutter) and apps commonly register handlers
        // before Builder.build() runs. It is applied when the display manager
        // is created; dropping it silently left custom-action buttons dead.
        IAMControllerImpl.setPendingCustomActionHandler(handler);
        IAMController controller = IAMControllerFactory.getInstance();
        if (controller instanceof IAMControllerImpl) {
            IAMDisplayManager displayManager = ((IAMControllerImpl) controller).getDisplayManager();
            if (displayManager instanceof IAMDisplayManagerImpl) {
                ((IAMDisplayManagerImpl) displayManager).setCustomActionHandler(handler);
            }
        }
    }

    /**
     * Keeps top and bottom banner in-app messages clear of your app's own bars, such as a
     * bottom navigation bar, a toolbar or a mini player, by letting your app supply the extra
     * space each time a banner is laid out.
     * <p>
     * The provider is called on the main thread right before each top or bottom banner
     * appears, and again after a configuration change such as rotation, with the campaign's
     * ID, the banner's position and the activity it is shown on. Return the extra space in dp,
     * on top of the system bars and the SDK's standard 16dp margin: only {@code top} is used
     * for top banners and only {@code bottom} for bottom banners. Return
     * {@link PEIAMInsets#ZERO} for the standard layout. Center and full-screen
     * messages are unaffected and never call the provider. A negative value counts as 0, the
     * space is capped at half the screen height, and a provider that throws is treated as 0.
     * <p>
     * Fixed space everywhere:
     * <pre>{@code
     * PushEngage.setIAMInsetsProvider(message -> new PEIAMInsets(0, 64));
     * }</pre>
     * Measuring a bottom navigation bar, where the screen has one:
     * <pre>{@code
     * PushEngage.setIAMInsetsProvider(message -> {
     *     View nav = message.getActivity().findViewById(R.id.bottom_nav);
     *     if (nav == null || !nav.isShown()) return PEIAMInsets.ZERO;
     *     float density = message.getActivity().getResources().getDisplayMetrics().density;
     *     // Leave out the bar's bottom padding: in an edge-to-edge app it is the system
     *     // navigation bar, which the SDK already keeps clear of.
     *     return new PEIAMInsets(0, Math.round((nav.getHeight() - nav.getPaddingBottom()) / density));
     * });
     * }</pre>
     * Pass {@code null} to remove the provider; without one, banners use the standard layout.
     *
     * @param provider the provider to ask for each banner, or {@code null}
     */
    public static void setIAMInsetsProvider(@Nullable PEIAMInsetsProvider provider) {
        IAMBannerInsets.INSTANCE.setProvider(provider);
    }

}
