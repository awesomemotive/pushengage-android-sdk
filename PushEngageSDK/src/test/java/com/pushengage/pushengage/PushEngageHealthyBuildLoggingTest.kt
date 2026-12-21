package com.pushengage.pushengage

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * WARN and ERROR print by default in every build, so a correctly integrated app must print
 * none of them. A healthy relaunch (valid App ID, permission granted, device already
 * registered) is the most common launch; any WARN/ERROR line here is an accidental one.
 * The first launch of a fresh install (token, sync, registration) is covered too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PushEngageHealthyBuildLoggingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var originalFlags = 0

    @Before
    fun setUp() {
        PushEngageTestSupport.installRecordingRetryScheduler()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // no setprop override
        PELog.resetForTest()
        originalFlags = context.applicationInfo.flags
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PEPrefs(context).hash = "preexisting_hash"
        // As in an app, where androidx.startup initializes WorkManager (Robolectric does not):
        // an uninitialized WorkManager is a host integration problem and is a WARN
        // ("iam-sync-schedule"), so a healthy app must have it. resetSingleton() undoes it.
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun tearDown() {
        context.applicationInfo.flags = originalFlags
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngageTestSupport.resetSingleton()
        PELog.resetForTest()
    }

    @Test
    fun healthyBuild_debuggableApp_printsNoWarnOrError() {
        setDebuggable(true)
        buildAndSettle()

        assertEquals(PELogLevel.DEBUG, PELog.level())
        // The debug flow did print, so an empty WARN/ERROR list is not just silence.
        assertTrue(sdkLines().any { it.type == Log.DEBUG })
        assertNoWarnOrError()
    }

    @Test
    fun healthyBuild_releaseApp_printsNothingAtAll() {
        setDebuggable(false)
        buildAndSettle()

        assertEquals(PELogLevel.WARN, PELog.level())
        assertNoWarnOrError()
        // Release default is WARN: nothing below it may reach logcat either.
        assertTrue(sdkLines().map { it.msg }.toString(), sdkLines().isEmpty())
    }

    /**
     * First launch of a fresh install: permission granted, FCM issues a token (Firebase
     * statics mocked as in PushEngageCoreSafetyTest), sync/android answers an active site
     * whose sender and project match the local google-services values, and subscriber/add
     * returns a hash. WorkManager is mocked: it is not initialised under Robolectric and the
     * periodic workers are scheduled once the hash is saved. Every request goes to a local
     * MockWebServer; Retrofit delivers the callbacks on the main looper (this thread), where
     * the thread-local static mocks are active.
     */
    @Test
    fun freshInstall_tokenSyncAndRegistration_debuggableApp_printNoWarnOrError() {
        setDebuggable(true)
        val requests = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                requests += path
                val body = when {
                    path.contains("sync/android") -> syncBody(server.url("/").toString())
                    path.contains("subscriber/add") -> """{"data":{"subscriber_hash":"new_subscriber_hash"}}"""
                    else -> "{}"
                }
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        server.start()
        val firebaseAppStatic = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic = Mockito.mockStatic(FirebaseMessaging::class.java)
        val workManagerStatic = Mockito.mockStatic(WorkManager::class.java)
        try {
            val prefs = PEPrefs(context)
            prefs.hash = "" // fresh install: never registered
            val url = server.url("/").toString()
            prefs.backendUrl = url
            prefs.backendCdnUrl = url
            prefs.analyticsUrl = url
            prefs.loggerUrl = url
            prefs.triggerUrl = url

            val options = mock<FirebaseOptions>()
            whenever(options.gcmSenderId).thenReturn(SENDER_ID)
            whenever(options.projectId).thenReturn(PROJECT_ID)
            val app = mock<FirebaseApp>()
            whenever(app.options).thenReturn(options)
            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.initializeApp(any()) }.thenReturn(app)
            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.getInstance() }.thenReturn(app)

            val messaging = mock<FirebaseMessaging>()
            @Suppress("UNCHECKED_CAST")
            val tokenTask = mock<Task<*>>() as Task<String>
            whenever(tokenTask.isSuccessful).thenReturn(true)
            whenever(tokenTask.result).thenReturn("fcm-token-for-test")
            whenever(tokenTask.addOnCompleteListener(any<OnCompleteListener<String>>())).thenAnswer { invocation ->
                @Suppress("UNCHECKED_CAST")
                (invocation.arguments[0] as OnCompleteListener<String>).onComplete(tokenTask)
                tokenTask
            }
            whenever(tokenTask.addOnFailureListener(any())).thenReturn(tokenTask)
            whenever(messaging.token).thenReturn(tokenTask)
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }.thenReturn(messaging)
            workManagerStatic.`when`<WorkManager> { WorkManager.getInstance(ArgumentMatchers.any()) }.thenReturn(mock<WorkManager>())

            PushEngage.Builder().addContext(context).setAppId(UUID).build()

            val deadline = System.currentTimeMillis() + 10_000
            while (prefs.hash != "new_subscriber_hash") {
                if (System.currentTimeMillis() > deadline) fail("not registered; requests=$requests lines=${sdkLines().map { it.msg }}")
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            // The setup-report fallback and anything else posted to the main looper.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))

            assertTrue(requests.toString(), requests.any { it.contains("sync/android") })
            assertTrue(requests.toString(), requests.any { it.contains("subscriber/add") })
            assertTrue(sdkLines().any { it.type == Log.DEBUG && it.msg == "[FCM] FCM token received" })
            assertNoWarnOrError()
        } finally {
            workManagerStatic.close()
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
            PushEngageTestSupport.resetSingleton()
            server.shutdown()
        }
    }

    /**
     * In-app messaging on a healthy relaunch: build() initializes IAM, the app-open sync
     * fetches metadata and one auto campaign (and the subscriber's audience state), the
     * campaign displays in the resumed activity and its button closes it. Every request goes
     * to a local MockWebServer. The WebView renders nothing under Robolectric, so page-load
     * callbacks are not exercised; everything up to and including attaching the WebView is.
     */
    @Test
    fun healthyInAppMessage_initSyncDisplayAndClose_debuggableApp_printNoWarnOrError() {
        setDebuggable(true)
        com.pushengage.pushengage.iam.IAMTestDb.clearIamTables(context)
        val requests = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                requests += path
                val url = server.url("/").toString()
                val body = when {
                    path.contains("iam/campaigns/metadata") ->
                        """{"data":{"version":"v1","iam_status":"active","api":{"backend_cdn":"$url","iam_analytics":"$url"}}}"""
                    path.contains("iam/campaigns/analytics") -> "{}"
                    path.contains("iam/campaigns") -> """{"data":[$IAM_CAMPAIGN]}"""
                    path.contains("sync/android") -> syncBody(url)
                    path.startsWith("/subscriber/preexisting_hash") ->
                        """{"data":{"segments":[],"attributes":{},"country":"US","has_unsubscribed":0}}"""
                    else -> "{}"
                }
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        server.start()
        try {
            val prefs = PEPrefs(context)
            val url = server.url("/").toString()
            prefs.backendUrl = url
            prefs.backendCdnUrl = url
            prefs.analyticsUrl = url
            prefs.loggerUrl = url
            prefs.triggerUrl = url
            prefs.iamBaseUrl = url
            prefs.siteStatus = "active"

            PushEngage.Builder().addContext(context).setAppId(UUID).build()
            val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()

            val controller = com.pushengage.pushengage.iam.controller.IAMControllerFactory.getInstance()
                as com.pushengage.pushengage.iam.controller.IAMControllerImpl
            val display = controller.displayManager as com.pushengage.pushengage.iam.display.IAMDisplayManagerImpl
            val deadline = System.currentTimeMillis() + 10_000
            while (display.displayingMessageId != IAM_CAMPAIGN_ID) {
                if (System.currentTimeMillis() > deadline) {
                    fail("campaign not displayed; requests=$requests lines=${sdkLines().map { it.msg }}")
                }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            assertTrue(requests.toString(), requests.any { it.contains("iam/campaigns/metadata") })
            assertTrue(activity.findViewById<android.view.ViewGroup>(android.R.id.content).childCount > 0)

            display.handleAction("close") // the campaign's dismiss button
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))

            assertEquals(null, display.displayingMessageId)
            assertTrue(sdkLines().any { it.type == Log.DEBUG && it.msg == "[IAM] Message accepted for display: $IAM_CAMPAIGN_ID" })
            assertNoWarnOrError()
        } finally {
            PushEngageTestSupport.resetSingleton()
            server.shutdown()
            com.pushengage.pushengage.iam.IAMTestDb.clearIamTables(context)
        }
    }

    private fun syncBody(url: String) = """
        {
          "data": {
            "site_id": 1,
            "site_status": "active",
            "is_eu": 0,
            "firebase_sender_id": "$SENDER_ID",
            "firebase_project_id": "$PROJECT_ID",
            "geo_fetch": true,
            "delete_on_notification_disable": false,
            "api": {
              "backend": "$url", "backend_cdn": "$url", "analytics": "$url",
              "trigger": "$url", "optin": "$url", "log": "$url"
            }
          }
        }
    """.trimIndent()

    private fun buildAndSettle() {
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        // Runs the delayed setup-report fallback and anything else posted to the main looper.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
    }

    private fun setDebuggable(debuggable: Boolean) {
        val info = context.applicationInfo
        info.flags = if (debuggable) info.flags or ApplicationInfo.FLAG_DEBUGGABLE
        else info.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
    }

    private fun sdkLines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    private fun assertNoWarnOrError() {
        val loud = sdkLines().filter { it.type >= Log.WARN }
        assertTrue(loud.joinToString("\n") { "${it.type}: ${it.msg}" }, loud.isEmpty())
    }

    private companion object {
        const val UUID = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"
        const val SENDER_ID = "111111111111"
        const val PROJECT_ID = "healthy-project"
        const val IAM_CAMPAIGN_ID = "c9f1a2b3-4d5e-6f70-8123-abcdef012345"
        // Contract shape (IAMWireFormatTest), with an app-open (auto) trigger.
        const val IAM_CAMPAIGN = """
            {
              "id": "$IAM_CAMPAIGN_ID",
              "position": "center",
              "htmlContent": "<!DOCTYPE html><html><body>hi <button>Close</button></body></html>",
              "displayDuration": 0,
              "shouldDismissOnTap": true,
              "priority": 1,
              "startDate": "2025-07-01T00:00:00Z",
              "endDate": null,
              "trigger": { "type": "auto" },
              "audience": [ { "field": "platform", "op": "eq", "value": "Android" } ],
              "frequency": { "type": "capped", "count": 3, "interval": 86400 },
              "actions": { "close": { "type": "dismiss", "label": "Close" } }
            }
        """
    }
}
