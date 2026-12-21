package com.pushengage.pushengage.DataWorker;

import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.telephony.TelephonyManager;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationManagerCompat;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.pushengage.pushengage.PushEngage;
import com.pushengage.pushengage.RestClient.RestClient;
import com.pushengage.pushengage.helper.PEAppId;
import com.pushengage.pushengage.helper.PEConstants;
import com.pushengage.pushengage.helper.PEHttpError;
import com.pushengage.pushengage.helper.PEPrefs;
import com.pushengage.pushengage.helper.PESyncResponse;
import com.pushengage.pushengage.helper.PEUtilities;
import com.pushengage.pushengage.logging.PEError;
import com.pushengage.pushengage.logging.PELog;
import com.pushengage.pushengage.logging.PESubsystem;
import com.pushengage.pushengage.model.request.UpdateSubscriberRequest;
import com.pushengage.pushengage.model.response.AndroidSyncResponse;
import com.pushengage.pushengage.model.response.NetworkResponse;

import java.util.Locale;
import java.util.Objects;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

public class WeeklySyncDataWorker extends Worker {
    private static final String TAG = WeeklySyncDataWorker.class.getSimpleName();
    private static PEPrefs prefs;

    public WeeklySyncDataWorker(@NonNull Context appContext, @NonNull WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        // A worker can run in a process where Builder.build() has not run.
        PELog.init(getApplicationContext());
        try {
            callAndroidSync();
        } catch (Throwable e) {
            // A worker failure must not stay silent: once per process, then DEBUG.
            PELog.wOnce(PESubsystem.WORKER, "weekly-sync-worker",
                    "Weekly sync failed; the next launch or next week's run syncs again", e);
            return Result.failure();
        }
        return Result.success();

    }

    @Override
    public void onStopped() {
        super.onStopped();
    }

    /**
     * API Call to sync the device with Data from server
     */
    public void callAndroidSync() {
        if (PEUtilities.checkNetworkConnection(getApplicationContext())) {
            prefs = new PEPrefs(getApplicationContext());
            String siteKey = prefs.getSiteKey();
            if (siteKey == null || siteKey.trim().isEmpty()) {
                // WorkManager persists this worker across upgrades with KEEP policy, so a
                // misconfigured install keeps firing weekly. Short-circuit to stop the flood
                // and surface the cause in logcat instead of swallowing the 400 silently.
                String placeholder = PEAppId.placeholderRejectedByBuild(siteKey);
                if (placeholder != null) {
                    // build() in this process rejected a placeholder (PE-1002) and stored
                    // nothing; "missing" would contradict it.
                    PELog.d(PESubsystem.WORKER, "Weekly sync skipped: build() rejected the placeholder App ID \""
                            + placeholder + "\" (PE-1002); no App ID is stored.");
                    return;
                }
                PELog.integrationError(PEError.APP_ID_MISSING);
                return;
            }
            if (PEAppId.isPlaceholder(siteKey)) {
                // Builder.build() never stores a placeholder, but an older SDK version did.
                PELog.integrationError(PEError.APP_ID_PLACEHOLDER, siteKey.trim());
                return;
            }
            if (PEAppId.isRejectedBySync(siteKey)) {
                // Same rule as PushEngage.callAndroidSync: already reported for this App ID in
                // this launch, and the same request gets the same answer.
                PELog.d(PESubsystem.WORKER, "Weekly sync skipped: the server rejected App ID \""
                        + siteKey.trim() + "\" earlier in this launch.");
                return;
            }
            Call<AndroidSyncResponse> addRecordsResponseCall = RestClient.getBackendCdnClient(getApplicationContext())
                    .androidSync(siteKey);
            addRecordsResponseCall.enqueue(new Callback<AndroidSyncResponse>() {
                @Override
                public void onResponse(@NonNull Call<AndroidSyncResponse> call,
                        @NonNull Response<AndroidSyncResponse> response) {
                    if (response.isSuccessful()) {
                        // Runs on the host's main thread, after doWork()'s try/catch has
                        // returned: an empty or incomplete body must not be dereferenced.
                        AndroidSyncResponse.Data syncData = PESyncResponse.usableData(response.body());
                        if (syncData == null) {
                            PELog.w(PESubsystem.WORKER, "Weekly sync response was empty or incomplete; skipped.");
                            return;
                        }
                        if (syncData.getSiteStatus().equalsIgnoreCase(PEConstants.ACTIVE)) {
                            PESyncResponse.applyActiveSite(syncData, prefs);

                            // Catches dashboard drift between subscribes — a sender_id or
                            // project_id rotated incorrectly on the dashboard after initial
                            // subscribe would otherwise go unnoticed until the next subscribe()
                            // call. Listener fires within at most a week of the drift; the
                            // log line surfaces to logcat for QA. We do NOT short-circuit
                            // callUpdateSubscriberHash() below because the subscriber row
                            // already exists — only metadata refresh, no row creation.
                            PushEngage.runConfigValidation(
                                    syncData.getFirebaseSenderId(),
                                    syncData.getFirebaseProjectId());

                            NotificationManagerCompat notificationManagerCompat = NotificationManagerCompat
                                    .from(getApplicationContext());
                            boolean areNotificationsEnabled = notificationManagerCompat.areNotificationsEnabled();
                            long longVal = areNotificationsEnabled ? 0 : 1;
                            prefs.setIsNotificationDisabled(longVal);
                            if (!prefs.isManuallyUnsubscribed()) {
                                callUpdateSubscriberHash();
                            }
                        } else {
                            prefs.setIsSubscriberDeleted(true);
                            PELog.integrationErrorKeyed(PEError.SITE_INACTIVE, siteKey, siteKey,
                                    syncData.getSiteStatus());
                        }
                    } else if (PEHttpError.isConfigurationError(response)) {
                        // Same rule as PushEngage.callAndroidSync: a 4xx from the API cannot
                        // succeed on retry. Report it once per App ID per process, and keep
                        // this launch from sending the same sync again.
                        PEHttpError.reportSyncRejection(siteKey, response);
                    } else {
                        // A 5xx, a transient 4xx (408, 429, ...) or a non-API response (an error
                        // page from a CDN, WAF, captive portal or proxy): operational. The worker does not
                        // retry; the next launch or week syncs again.
                        PELog.d(PESubsystem.WORKER, "Weekly sync failed with " + PEHttpError.describe(response) + ".");
                    }
                }

                @Override
                public void onFailure(@NonNull Call<AndroidSyncResponse> call, @NonNull Throwable t) {
                    PELog.d(PESubsystem.WORKER, "Weekly sync network failure", t);
                }
            });
        }
    }

    /**
     * API call to update subscriber hash
     */
    private void callUpdateSubscriberHash() {
        prefs = new PEPrefs(getApplicationContext());
        String device = "";
        TelephonyManager manager = (TelephonyManager) getApplicationContext().getSystemService(Context.TELEPHONY_SERVICE);
        if (Objects.requireNonNull(manager).getPhoneType() == TelephonyManager.PHONE_TYPE_NONE) {
            device = PEConstants.TABLET;
        } else {
            device = PEConstants.MOBILE;
        }
        String deviceVersion = Build.VERSION.RELEASE;
        String timeZone = PEUtilities.getTimeZone();
        String language = Locale.getDefault().getLanguage();
        int width = Resources.getSystem().getDisplayMetrics().widthPixels;
        int height = Resources.getSystem().getDisplayMetrics().heightPixels;
        String screenSize = width + "*" + height;
        NotificationManagerCompat notificationManagerCompat = NotificationManagerCompat.from(getApplicationContext());
        boolean areNotificationsEnabled = notificationManagerCompat.areNotificationsEnabled();
        long longVal = areNotificationsEnabled ? 0 : 1;
        prefs.setIsNotificationDisabled(longVal);
        UpdateSubscriberRequest updateSubscriberRequest = new UpdateSubscriberRequest(prefs.getSiteId(), device, deviceVersion, timeZone, language, screenSize, longVal);
        Call<NetworkResponse> updateSubscriberDetailsResponseCall = RestClient.getBackendClient(getApplicationContext()).updateSubscriberHash(prefs.getHash(), updateSubscriberRequest, PushEngage.getSdkVersion(), String.valueOf(prefs.getEu()), String.valueOf(prefs.isGeoFetch()));
        updateSubscriberDetailsResponseCall.enqueue(new Callback<NetworkResponse>() {
            @Override
            public void onResponse(@NonNull Call<NetworkResponse> call, @NonNull Response<NetworkResponse> response) {
                if (response.isSuccessful()) {
                    NetworkResponse networkResponse = response.body();
                } else {
//                    Log.d(TAG, "API Failure");
                }
            }

            @Override
            public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
//                Log.d(TAG, "API Failure");
            }
        });
    }

}