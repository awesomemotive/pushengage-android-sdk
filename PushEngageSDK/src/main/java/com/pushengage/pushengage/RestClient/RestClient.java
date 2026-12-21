package com.pushengage.pushengage.RestClient;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.text.TextUtils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.pushengage.pushengage.PushEngage;
import com.pushengage.pushengage.R;
import com.pushengage.pushengage.helper.PEBaseUrl;
import com.pushengage.pushengage.helper.PEConstants;
import com.pushengage.pushengage.helper.PEPlatform;
import com.pushengage.pushengage.helper.PEPrefs;
import com.pushengage.pushengage.helper.PESyncResponse;
import com.pushengage.pushengage.helper.PEUtilities;
import com.pushengage.pushengage.logging.PEHttpLogger;
import com.pushengage.pushengage.logging.PELog;
import com.pushengage.pushengage.logging.PESubsystem;
import com.pushengage.pushengage.model.request.AddDynamicSegmentRequest;
import com.pushengage.pushengage.model.request.AddProfileIdRequest;
import com.pushengage.pushengage.model.request.AddSegmentRequest;
import com.pushengage.pushengage.model.request.AddSubscriberRequest;
import com.pushengage.pushengage.model.request.ErrorLogRequest;
import com.pushengage.pushengage.model.request.FetchRequest;
import com.pushengage.pushengage.model.request.GoalRequest;
import com.pushengage.pushengage.model.request.RecordsRequest;
import com.pushengage.pushengage.model.request.TrackEventRequest;
import com.pushengage.pushengage.model.request.RemoveSegmentRequest;
import com.pushengage.pushengage.model.request.SegmentHashArrayRequest;
import com.pushengage.pushengage.model.request.TriggerCampaignRequest;
import com.pushengage.pushengage.model.request.TriggerCampaignRequestModel;
import com.pushengage.pushengage.model.request.TriggerCampaignResponse;
import com.pushengage.pushengage.model.request.UpdateSubscriberRequest;
import com.pushengage.pushengage.model.request.UpdateSubscriberStatusRequest;
import com.pushengage.pushengage.model.request.UpdateTriggerStatusRequest;
import com.pushengage.pushengage.model.request.UpgradeSubscriberRequest;
import com.pushengage.pushengage.model.response.AddSubscriberResponse;
import com.pushengage.pushengage.model.response.AndroidSyncResponse;
import com.pushengage.pushengage.model.response.ChannelResponseModel;
import com.pushengage.pushengage.model.response.FetchResponse;
import com.pushengage.pushengage.model.response.NetworkResponse;
import com.pushengage.pushengage.model.response.RecordsResponse;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okhttp3.logging.HttpLoggingInterceptor;
import okio.Buffer;
import retrofit2.Call;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;
import retrofit2.http.Body;
import retrofit2.http.GET;
import retrofit2.http.HTTP;
import retrofit2.http.POST;
import retrofit2.http.PUT;
import retrofit2.http.Path;
import retrofit2.http.Query;

public class RestClient {

    private static final String TAG = "RestClient";

    public RestClient() {
    }

    public static RTApiInterface getBackendClient(Context context) {
        return getRetrofitClient(context, null, PEConstants.BASE).create(RTApiInterface.class);
    }

    /**
     * The BASE-host client without the 404 re-registration: for requests whose 404 means the
     * subscriber is already gone and must not register this device again (marking the
     * previous App ID's subscriber unsubscribed after an App ID change).
     */
    public static RTApiInterface getBackendClientWithoutReRegistration(Context context) {
        return getRetrofitClient(context, null, PEConstants.BASE, false).create(RTApiInterface.class);
    }

    public static RTApiInterface getBackendCdnClient(Context context) {
        return getRetrofitClient(context, null, PEConstants.BASE_CDN).create(RTApiInterface.class);
    }

    public static RTApiInterface getTriggerClient(Context context) {
        return getRetrofitClient(context, null, PEConstants.TRIGGER).create(RTApiInterface.class);
    }

    public static RTApiInterface getLogClient(Context context) {
        return getRetrofitClient(context, null, PEConstants.LOG).create(RTApiInterface.class);
    }

    public static RTApiInterface getAnalyticsClient(Context context, Map<String, String> headers) {
        return getRetrofitClient(context, headers, PEConstants.ANALYTICS).create(RTApiInterface.class);
    }

    static Retrofit getRetrofitClient(Context context, Map<String, String> headers, String urlType) {
        return getRetrofitClient(context, headers, urlType, true);
    }

    /**
     * @param reRegisterOn404 whether a BASE-host 404 may trigger the one-shot subscriber
     *     re-registration below. The re-registration request itself is sent through a client
     *     built with {@code false}: otherwise a 404 on subscriber/add re-entered this
     *     interceptor, which re-registered again, recursing until the OkHttp thread's stack
     *     overflowed and the host process died.
     */
    static Retrofit getRetrofitClient(Context context, Map<String, String> headers, String urlType,
            final boolean reRegisterOn404) {
        // Capture context + prefs as finals so the interceptor closes over its own
        // values rather than reading mutable class state on a background dispatcher
        // thread. Each call factory now gets a stable view of the prefs/context it
        // was constructed with, eliminating the cross-call write-write race that
        // existed when these lived as static fields.
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final PEPrefs prefs = new PEPrefs(appContext);
        String baseUrl = getBaseUrl(prefs, urlType);

        // HTTP lines go through PELog, so they are redacted (FCM token, subscriber hash)
        // and reach the host's log handler. The interceptor level follows the SDK level:
        // one line per request and response at DEBUG, headers and bodies only at VERBOSE,
        // nothing above. It is read once, here;
        // that is enough because every request builds its own client through this method.
        HttpLoggingInterceptor interceptor = PEHttpLogger.newInterceptor();

        OkHttpClient.Builder okClientBuilder = new OkHttpClient().newBuilder();
        // Logging runs as a network interceptor so it captures the final outbound
        // request — including SDK-added headers (User-Agent, X-Pe-*) and OkHttp's
        // own auto-added headers (Host, Accept-Encoding). An application-level
        // logging interceptor would see the request before our header interceptor
        // decorates it, hiding everything we care about debugging.
        okClientBuilder.addNetworkInterceptor(interceptor);

        okClientBuilder.addInterceptor(new Interceptor() {
            @Override
            public okhttp3.Response intercept(Chain chain) throws IOException {
                Request.Builder requestBuilder = chain.request().newBuilder();
                String sdkVersion = PushEngage.getSdkVersion();
                requestBuilder.addHeader("content-type", "application/json");

                requestBuilder.addHeader("X-Pe-Client", "Android");
                addHeaderIfValuePresent(requestBuilder, "X-Pe-Client-Version", Build.VERSION.RELEASE);
                addHeaderIfValuePresent(requestBuilder, "X-Pe-Sdk-Version", sdkVersion);
                requestBuilder.addHeader("X-Pe-App-Id", getSafeHeaderValue(prefs.getSiteKey()));

                String userAgent = buildUserAgent(appContext, prefs, sdkVersion);
                requestBuilder.removeHeader("User-Agent");
                requestBuilder.addHeader("User-Agent", userAgent);

                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        addHeaderIfValuePresent(requestBuilder, entry.getKey(), entry.getValue());
                    }
                }
                Request request = requestBuilder.build();
                okhttp3.Response response = chain.proceed(request);
                if (!urlType.equals(PEConstants.ANALYTICS)) {
                    try {
                        if (response.code() == 404 && urlType.equalsIgnoreCase(PEConstants.BASE)
                                && reRegisterOn404
                                && !isSubscriberAddRequest(request)
                                && !prefs.isManuallyUnsubscribed()) {
//                            Log.d(TAG, " 404 response Called");

                            try {
                                request = callAddSubscriberAPI(appContext, prefs, request, prefs.getHash());
                            } catch (Exception e) {
//                                e.printStackTrace();
                            }
                            if (request != null) {
                                response.close();
                                return chain.proceed(request);
                            }
                        }
                    } catch (Exception e) {
//                        e.printStackTrace();
                    }

                }
                return response;
            }
        }).build();

        okClientBuilder.readTimeout(30, TimeUnit.SECONDS)
                .connectTimeout(30, TimeUnit.SECONDS)
                .build();
        Gson gson = new GsonBuilder().setLenient().create();
        Retrofit retrofitClient = new Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(okClientBuilder.build())
                .addConverterFactory(GsonConverterFactory.create(gson))
                .build();
        return retrofitClient;
    }

    private static String getBaseUrl(PEPrefs prefs, String urlType) {
        boolean stg = PEConstants.STG.equals(prefs.getEnvironment());
        switch (urlType) {
            case PEConstants.BASE_CDN:
                return safeBaseUrl(prefs.getBackendCdnUrl(),
                        stg ? PEConstants.STG_BASE_CDN_URL : PEConstants.PROD_BASE_CDN_URL);
            case PEConstants.BASE:
                return safeBaseUrl(prefs.getBackendUrl(),
                        stg ? PEConstants.STG_BASE_URL : PEConstants.PROD_BASE_URL);
            case PEConstants.TRIGGER:
                return safeBaseUrl(prefs.getTriggerUrl(),
                        stg ? PEConstants.STG_TRIGGER_URL : PEConstants.PROD_TRIGGER_URL);
            case PEConstants.LOG:
                return safeBaseUrl(prefs.getLoggerUrl(),
                        stg ? PEConstants.STG_LOG_URL : PEConstants.PROD_LOG_URL);
            case PEConstants.ANALYTICS:
                return safeBaseUrl(prefs.getAnalyticsUrl(),
                        stg ? PEConstants.STG_ANALYTICS_URL : PEConstants.PROD_ANALYTICS_URL);
        }
        return "";
    }

    /**
     * Returns a usable base URL. A server-supplied value is always used when Retrofit can use
     * it, with a missing trailing slash added to its path (see PEBaseUrl); only a value
     * Retrofit cannot use at all falls back to the built-in environment default.
     *
     * The server sets these via the sync response (api.*). A malformed value — a scheme
     * Retrofit rejects such as ftp, or a path without its trailing slash — otherwise made
     * Retrofit.Builder.baseUrl throw when any later client was built, on background and
     * main-thread callbacks alike, crashing the host app. Worse, the value that drives the
     * repairing sync (BASE_CDN) is itself persisted, so a bad value could not heal. Reading
     * through this validator means even an already-poisoned install recovers on the next call.
     *
     * Both http and https are accepted here so loopback and staging hosts keep working;
     * rejecting cleartext is tracked separately as a hardening item.
     */
    private static String safeBaseUrl(String persisted, String fallback) {
        if (TextUtils.isEmpty(persisted)) {
            return fallback;
        }
        String usable = PEBaseUrl.usableOrNull(persisted);
        if (usable == null) {
            PELog.w(PESubsystem.NETWORK, "Ignoring invalid server-supplied base URL; using the default host.");
            return fallback;
        }
        return usable;
    }

    private static void addHeaderIfValuePresent(Request.Builder requestBuilder, String key, String value) {
        if (!TextUtils.isEmpty(key) && value != null) {
            requestBuilder.addHeader(key, value);
        }
    }

    private static String getSafeHeaderValue(String value) {
        return value == null ? "" : value;
    }

    /**
     * Composes the SDK User-Agent in the slash-delimited shape:
     *   Android/<osVer>/<apiLevel>/<manufacturer>/<pkg>/<appVer>/SDK/<sdkVer>/<flavor>[/<wrapperVer>]
     * Manufacturer is included for OEM-specific FCM/notification triage (Xiaomi,
     * Huawei, etc.). The trailing wrapperVer slot is omitted when no wrapper plugin
     * has registered its version, so segment count signals native vs wrapped.
     */
    private static String buildUserAgent(Context context, PEPrefs prefs, String sdkVersion) {
        String pkg = PEUtilities.sanitizeUaSegment(context.getPackageName());
        String appVer = "";
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info = pm.getPackageInfo(context.getPackageName(), 0);
            if (info != null && info.versionName != null) {
                appVer = PEUtilities.sanitizeUaSegment(info.versionName);
            }
        } catch (Exception ignored) {
            // Host app's own package missing from PackageManager is effectively
            // impossible; fall through with empty appVer rather than failing the request.
        }
        String flavor = PEUtilities.sanitizeUaSegment(prefs.getPlatform(), PEPlatform.ANDROID);
        String wrapperVer = PEUtilities.sanitizeUaSegment(prefs.getWrapperVersion());
        String osVer = PEUtilities.sanitizeUaSegment(Build.VERSION.RELEASE);
        String apiLevel = String.valueOf(Build.VERSION.SDK_INT);
        String manufacturer = PEUtilities.sanitizeUaSegment(Build.MANUFACTURER);
        String safeSdkVersion = PEUtilities.sanitizeUaSegment(sdkVersion);

        StringBuilder ua = new StringBuilder()
                .append("Android/").append(osVer)
                .append('/').append(apiLevel)
                .append('/').append(manufacturer)
                .append('/').append(pkg)
                .append('/').append(appVer)
                .append("/SDK/").append(safeSdkVersion)
                .append('/').append(flavor);
        if (!wrapperVer.isEmpty()) {
            ua.append('/').append(wrapperVer);
        }
        return ua.toString();
    }

    /** A 404 on subscriber/add itself must never start another re-registration. */
    private static boolean isSubscriberAddRequest(Request request) {
        List<String> segments = request.url().pathSegments();
        int n = segments.size();
        return n >= 2 && "subscriber".equals(segments.get(n - 2)) && "add".equals(segments.get(n - 1));
    }

    private static Request callAddSubscriberAPI(Context context, PEPrefs prefs, Request request, String oldHash) {
        String timeZone = PEUtilities.getTimeZone();
        String language = Locale.getDefault().getLanguage();
        String device = "";
        if (context.getResources().getBoolean(R.bool.is_tablet)) {
            device = PEConstants.TABLET;
        } else {
            device = PEConstants.MOBILE;
        }
        String deviceName = android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL;
        String deviceModel = android.os.Build.MODEL;
        String deviceManufacturer = android.os.Build.MANUFACTURER;
        String deviceVersion = Build.VERSION.RELEASE;
        String packageName = context.getPackageName();

        int width = Resources.getSystem().getDisplayMetrics().widthPixels;
        int height = Resources.getSystem().getDisplayMetrics().heightPixels;
        String screenSize = width + "*" + height;

        AddSubscriberRequest addSubscriberRequest = new AddSubscriberRequest();
        AddSubscriberRequest.Subscription subscription = addSubscriberRequest.new Subscription(prefs.getDeviceToken(), String.valueOf(prefs.getProjectId()));
        addSubscriberRequest = new AddSubscriberRequest(prefs.getSiteId(), subscription, PEConstants.ANDROID, device,
                deviceVersion, deviceModel, deviceManufacturer, timeZone, language, deviceName, screenSize, packageName, prefs.isNotificationDisabled());


        try {
            // Sent through a client that cannot re-register on its own 404 (see getRetrofitClient).
            Call<AddSubscriberResponse> addSubscriberResponseCall = getRetrofitClient(context, null, PEConstants.BASE, false)
                    .create(RTApiInterface.class)
                    .addSubscriber(addSubscriberRequest, PushEngage.getSdkVersion(), String.valueOf(prefs.getEu()), String.valueOf(prefs.isGeoFetch()));
            retrofit2.Response<AddSubscriberResponse> response = addSubscriberResponseCall.execute();
            String newHash = response.isSuccessful() ? PESyncResponse.usableHash(response.body()) : null;
            if (newHash == null) {
                // Re-registration failed: hand the caller the original 404 rather than
                // replaying the request against a subscriber row that doesn't exist.
                return null;
            }
            // The server issued a fresh subscriber row with empty predefined
            // fields. Wipe the local cache so identify(...) doesn't short-
            // circuit against the previous subscriber's stale values.
            prefs.clearSubscriberFields();
            prefs.setHash(newHash);

            RequestBody requestBody = request.body();
            HttpUrl.Builder urlBuilder = request.url().newBuilder();
            List<String> segments = request.url().pathSegments();

            for (int i = 0; i < segments.size(); i++) {
                if (oldHash.equalsIgnoreCase(segments.get(i))) {
                    urlBuilder.setPathSegment(i, newHash);
                }
            }
            requestBody = processApplicationJsonRequestBody(requestBody, newHash);

            if (requestBody != null) {
                Request.Builder requestBuilder = request.newBuilder();
                request = requestBuilder
                        .url(urlBuilder.build())
                        .post(requestBody)
                        .build();
            } else {
                Request.Builder requestBuilder = request.newBuilder();
                request = requestBuilder
                        .url(urlBuilder.build())
                        .build();
            }

            return request;
        } catch (Exception ex) {
            // PELog, not printStackTrace: a raw stack trace bypasses the level and the redactor.
            PELog.w(PESubsystem.NETWORK, "RestClient: could not rebuild request", ex);
        }
        return null;
    }

    private static RequestBody processApplicationJsonRequestBody(RequestBody requestBody, String hash) {
        String customReq = bodyToString(requestBody);
        try {
            JSONObject obj = new JSONObject(customReq);
            if (obj.has("device_token_hash")) {
                obj.put("device_token_hash", hash);
            }
            if (obj.has("device_hash")) {
                obj.put("device_hash", hash);
            }
            return RequestBody.create(requestBody.contentType(), obj.toString());
        } catch (JSONException e) {
//            e.printStackTrace();
        }
        return null;
    }

    private static String bodyToString(final RequestBody request) {
        try {
            final RequestBody copy = request;
            final Buffer buffer = new Buffer();
            if (copy != null)
                copy.writeTo(buffer);
            else
                return "";
            return buffer.readUtf8();
        } catch (final IOException e) {
            return "did not work";
        }
    }

    public interface RTApiInterface {
        @POST("subscriber/add")
        Call<AddSubscriberResponse> addSubscriber(@Body AddSubscriberRequest addSubscriberRequest,
                @Query("swv") String swv, @Query("is_eu") String is_eu, @Query("geo_fetch") String geo_fetch);

        @PUT()
        Call<RecordsResponse> records(@Body RecordsRequest recordsRequest);

        @POST("subscriber/updatetriggerstatus")
        Call<NetworkResponse> automatedNotification(@Body UpdateTriggerStatusRequest updateTriggerStatusRequest,
                @Query("swv") String swv, @Query("bv") String bv);

        @POST("goals")
        Call<NetworkResponse> sendGoal(@Body GoalRequest goalRequest, @Query("swv") String swv, @Query("bv") String bv);

        @POST("events/track")
        Call<NetworkResponse> trackEvent(@Body TrackEventRequest trackEventRequest, @Query("swv") String swv,
                @Query("bv") String bv);

        @PUT(".")
        Call<TriggerCampaignResponse> sendTriggerEvent(@Body TriggerCampaignRequestModel triggerCampaignRequestModel);

        @POST("alerts")
        Call<NetworkResponse> addAlert(@Body Map<String, Object> requestBody, @Query("swv") String swv,
                @Query("bv") String bv);

        @POST("notification/fetch")
        Call<FetchResponse> fetch(@Body FetchRequest fetchRequest);

        @GET("notification/click")
        Call<NetworkResponse> notificationClick(@Query("device_token_hash") String device_hash,
                @Query("tag") String tag, @Query("action") String action, @Query("device_type") String device_type,
                @Query("device") String device, @Query("swv") String swv, @Query("timezone") String timezone);

        @GET("notification/view")
        Call<NetworkResponse> notificationView(@Query("device_token_hash") String device_token_hash,
                @Query("tag") String tag, @Query("device_type") String device_type, @Query("device") String device,
                @Query("swv") String swv, @Query("timezone") String timezone);

        @PUT("subscriber/{id}")
        Call<NetworkResponse> updateSubscriberHash(@Path("id") String id,
                @Body UpdateSubscriberRequest updateSubscriberRequest, @Query("swv") String swv,
                @Query("is_eu") String is_eu, @Query("geo_fetch") String geo_fetch);

        @GET("subscriber/{id}")
        Call<NetworkResponse> subscriberDetails(@Path("id") String id, @Query("fields") String fields);

        @GET("subscriber/{id}/attributes")
        Call<NetworkResponse> getSubscriberAttributes(@Path("id") String id);

        @HTTP(method = "DELETE", path = "subscriber/{id}/attributes", hasBody = true)
        Call<NetworkResponse> deleteSubscriberAttributes(@Path("id") String id, @Body List<String> value);

        @PUT("subscriber/{id}/attributes")
        Call<NetworkResponse> addAttributes(@Path("id") String id, @Body JsonObject jsonObject);

        // identify(...) — upsert the predefined subscriber fields. Distinct from
        // updateSubscriberHash above (which targets the same path but carries a
        // full subscriber-add body). Retrofit dispatches by method, not by path.
        @PUT("subscriber/{id}")
        Call<NetworkResponse> identifySubscriber(@Path("id") String id, @Body JsonObject fields);

        // logout(...) — remove a subset of the predefined subscriber fields.
        // DELETE with a body requires @HTTP(hasBody=true).
        @HTTP(method = "DELETE", path = "subscriber/{id}/fields", hasBody = true)
        Call<NetworkResponse> logoutSubscriberFields(@Path("id") String id, @Body List<String> fieldNames);

        @POST("subscriber/{id}/attributes")
        Call<NetworkResponse> setAttributes(@Path("id") String id, @Body JsonObject jsonObject);

        @POST("subscriber/profile-id/add")
        Call<NetworkResponse> addProfileId(@Body AddProfileIdRequest addProfileIdRequest);

        @POST("subscriber/segments/add")
        Call<NetworkResponse> addSegments(@Body AddSegmentRequest addSegmentRequest);

        @POST("subscriber/segments/remove")
        Call<NetworkResponse> removeSegments(@Body RemoveSegmentRequest removeSegmentRequest);

        @POST("subscriber/dynamicSegments/add")
        Call<NetworkResponse> addDynamicSegments(@Body AddDynamicSegmentRequest addDynamicSegmentRequest);

        @POST("subscriber/segments/segmentHashArray")
        Call<NetworkResponse> getSegmentHashArray(@Body SegmentHashArrayRequest segmentHashArrayRequest);

        @GET("subscriber/check/{id}")
        Call<NetworkResponse> checkSubscriberHash(@Path("id") String id);

        @POST("subscriber/updatetriggerstatus")
        Call<NetworkResponse> updateTriggerStatus(@Body UpdateTriggerStatusRequest updateTriggerStatusRequest);

        @POST("subscriber/updatesubscriberstatus")
        Call<NetworkResponse> updateSubscriberStatus(@Body UpdateSubscriberStatusRequest updateSubscriberStatusRequest);

        @POST("logs")
        Call<ResponseBody> logs(@Body ErrorLogRequest errorLogRequest);

        @GET("sites/{site_key}/sync/android")
        Call<AndroidSyncResponse> androidSync(@Path("site_key") String site_key);

        @GET("sites/{site_key}/android/notification-channels/{channel_id}")
        Call<ChannelResponseModel> getChannelInfo(@Path("site_key") String site_key, @Path("channel_id") String channel_id);

        @PUT("subscriber/upgrade")
        Call<ResponseBody> upgradeSubscriber(@Body UpgradeSubscriberRequest upgradeSubscriberRequest);
    }
}