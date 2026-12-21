package com.pushengage.pushengage.Service;

import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.telephony.TelephonyManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.pushengage.pushengage.Database.ClickRequestEntity;
import com.pushengage.pushengage.Database.DaoInterface;
import com.pushengage.pushengage.Database.PERoomDatabase;
import com.pushengage.pushengage.PushEngage;
import com.pushengage.pushengage.RestClient.RestClient;
import com.pushengage.pushengage.helper.PEConstants;
import com.pushengage.pushengage.helper.PEHttpError;
import com.pushengage.pushengage.helper.PEPrefs;
import com.pushengage.pushengage.helper.PEUtilities;
import com.pushengage.pushengage.logging.PELog;
import com.pushengage.pushengage.logging.PESubsystem;
import com.pushengage.pushengage.model.request.ErrorLogRequest;
import com.pushengage.pushengage.model.response.NetworkResponse;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

public class NotificationService extends Service {

    public static final String TAG = "NotificationService";
    private static PEPrefs prefs;
    private PERoomDatabase peRoomDatabase;
    private DaoInterface daoInterface;
    private Gson gson = new Gson();

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // The system may re-deliver a start with a null intent (e.g. a process restart);
        // dereferencing it here crashed the host. Nothing to do without the click extras.
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String tag = intent.getStringExtra(PEConstants.TAG_EXTRA);
        prefs = new PEPrefs(this);
        String action = intent.getStringExtra(PEConstants.ACTION_EXTRA);
        int id = intent.getIntExtra(PEConstants.ID_EXTRA, -1);

        NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (notificationManager != null) {
            notificationManager.cancel(id);
        }

        notificationCLick(this, prefs.getHash(), action, tag, false);

        return START_NOT_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Runs in its own process (":RegisterReceiverService"), often cold on a notification
        // click, where build() never ran: read the debuggable flag before the first log line.
        PELog.init(getApplicationContext());
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
    }

    /**
     * API call tacking Notification Clicks(analytics).
     * @param context
     * @param deviceHash
     * @param action
     * @param tag
     * @param isRetry
     */
    public void notificationCLick(Context context, String deviceHash, String action, String tag, boolean isRetry) {
        if (prefs == null && context != null) {
            prefs = new PEPrefs(context);
        }
        // A click cannot be attributed without its notification tag and the analytics API
        // rejects the request, so there is nothing useful to send or queue. Report it through
        // the SDK's error log so dropped clicks stay measurable.
        if (tag == null || tag.isEmpty()) {
            PELog.d(PESubsystem.NOTIFICATION, "Notification click not tracked: missing tag");
            reportClickTrackingFailure(context, "", "missing tag");
            stopSelf();
            return;
        }
        // Body taps carry no action; only action buttons set one. Track them as "" so the
        // value satisfies the NOT NULL ClickRequest.action column when queued offline. The
        // analytics API counts an empty action as a plain click, same as an absent one.
        final String safeAction = action == null ? "" : action;
        final String safeDeviceHash = deviceHash == null ? "" : deviceHash;
        if (PEUtilities.checkNetworkConnection(context)) {
            Map<String, String> headerMap = new HashMap<>();
            headerMap.put("referer", "https://pushengage.com/service-worker.js");
            String device = "";
            TelephonyManager manager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (Objects.requireNonNull(manager).getPhoneType() == TelephonyManager.PHONE_TYPE_NONE) {
                device = PEConstants.TABLET;
            } else {
                device = PEConstants.MOBILE;
            }

            Call<NetworkResponse> notificationClickResponseCall = RestClient.getAnalyticsClient(context, headerMap).notificationClick(safeDeviceHash, tag, safeAction, PEConstants.ANDROID, device, PushEngage.getSdkVersion(), PEUtilities.getTimeZone());
            notificationClickResponseCall.enqueue(new Callback<NetworkResponse>() {
                @Override
                public void onResponse(@NonNull Call<NetworkResponse> call, @NonNull Response<NetworkResponse> response) {
                    if (response.isSuccessful()) {
                        NetworkResponse networkResponse = response.body();
                        stopSelf();
                    } else {
                        if (!isRetry) {
                            new Timer().schedule(new TimerTask() {
                                @Override
                                public void run() {
                                    notificationCLick(context, safeDeviceHash, safeAction, tag, true);
                                }
                            }, PEConstants.RETRY_DELAY);

                        } else {
                            ErrorLogRequest errorLogRequest = new ErrorLogRequest();
                            String jsonStr = gson.toJson(response.body());
                            ErrorLogRequest.Data data = errorLogRequest.new Data(tag, getPrefsHashSafe(), PEConstants.MOBILE, PEUtilities.getTimeZone(), jsonStr);
                            errorLogRequest.setApp(PEConstants.ANDROID_SDK);
                            errorLogRequest.setName(PEConstants.CLICK_COUNT_TRACKING_FAILED);
                            errorLogRequest.setData(data);
                            PEUtilities.addLogs(context, TAG, errorLogRequest);
                            // QA #61: a 5xx, a transient 4xx (429, 408, ...) or an error page
                            // from a captive portal or WAF may succeed later, so queue the click
                            // for NetworkChangeReceiver to replay instead of dropping it. A 4xx
                            // from the API itself rejects this request for good: replaying it
                            // would only fail again, so that click is logged and dropped.
                            if (PEHttpError.isConfigurationError(response)) {
                                stopSelf();
                            } else {
                                queueClickForReplay(context, safeDeviceHash, tag, safeAction);
                            }
                        }
                    }
                }

                @Override
                public void onFailure(@NonNull Call<NetworkResponse> call, @NonNull Throwable t) {
                    if (!isRetry) {
                        new Timer().schedule(new TimerTask() {
                            @Override
                            public void run() {
                                notificationCLick(context, safeDeviceHash, safeAction, tag, true);
                            }
                        }, PEConstants.RETRY_DELAY);

                    } else {
                        ErrorLogRequest errorLogRequest = new ErrorLogRequest();
                        ErrorLogRequest.Data data = errorLogRequest.new Data(tag, getPrefsHashSafe(), PEConstants.MOBILE, PEUtilities.getTimeZone(), t.getMessage());
                        errorLogRequest.setApp(PEConstants.ANDROID_SDK);
                        errorLogRequest.setName(PEConstants.CLICK_COUNT_TRACKING_FAILED);
                        errorLogRequest.setData(data);
                        PEUtilities.addLogs(context, TAG, errorLogRequest);
                        // QA #61: the network looked connected but the request failed (DNS
                        // failure, captive portal, timeout). Queue the click so the replay sends
                        // it once connectivity changes, instead of losing it. Only the final
                        // attempt queues, so a click is never both delivered and queued.
                        queueClickForReplay(context, safeDeviceHash, tag, safeAction);
                    }
                }
            });
        } else {
            queueClickForReplay(context, safeDeviceHash, tag, safeAction);
        }
    }

    /**
     * Saves the click in Room for NetworkChangeReceiver to send when connectivity changes, and
     * stops the service once the row is written. Used when the device looks offline at the tap
     * and when the online attempt and its retry both failed in a way that may succeed later.
     */
    private void queueClickForReplay(Context context, String safeDeviceHash, String tag, String safeAction) {
        peRoomDatabase = PERoomDatabase.getDatabase(context);
        daoInterface = peRoomDatabase.daoInterface();
        String device = "";
        TelephonyManager manager = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
        if (Objects.requireNonNull(manager).getPhoneType() == TelephonyManager.PHONE_TYPE_NONE) {
            device = PEConstants.TABLET;
        } else {
            device = PEConstants.MOBILE;
        }
        ClickRequestEntity clickRequestEntity = new ClickRequestEntity(safeDeviceHash, tag, safeAction, PEConstants.ANDROID, device, PushEngage.getSdkVersion(), PEUtilities.getTimeZone());
        Runnable runnable = new Runnable() {
            public void run() {
                try {
                    daoInterface.insertClickRequest(clickRequestEntity);
                } catch (Exception e) {
                    // Click analytics must never take the host app's process down.
                    PELog.d(PESubsystem.NOTIFICATION, "Queue notification click failed; the click is not tracked", e);
                    reportClickTrackingFailure(context, tag, "queue failed: " + e.getMessage());
                } finally {
                    // Stop only once the row is written. This service is the sole component
                    // in its process, so stopping earlier leaves an empty process that can be
                    // reclaimed mid-write, losing the click.
                    stopSelf();
                }
            }
        };
        Thread thread = new Thread(runnable);
        thread.start();
    }

    /**
     * Sends a click-tracking failure to the SDK's error log. Best effort: when the device is
     * offline the request simply fails quietly, like the other error logs in this service.
     */
    private void reportClickTrackingFailure(Context context, String tag, String reason) {
        try {
            ErrorLogRequest errorLogRequest = new ErrorLogRequest();
            ErrorLogRequest.Data data = errorLogRequest.new Data(tag, getPrefsHashSafe(), PEConstants.MOBILE, PEUtilities.getTimeZone(), reason);
            errorLogRequest.setApp(PEConstants.ANDROID_SDK);
            errorLogRequest.setName(PEConstants.CLICK_COUNT_TRACKING_FAILED);
            errorLogRequest.setData(data);
            PEUtilities.addLogs(context, TAG, errorLogRequest);
        } catch (Exception e) {
            PELog.d(PESubsystem.NOTIFICATION, "Could not report the click-tracking failure to the SDK error log", e);
        }
    }

    private String getPrefsHashSafe() {
        if (prefs == null) {
            return "";
        }
        String hash = prefs.getHash();
        return hash == null ? "" : hash;
    }
}
