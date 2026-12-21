package com.pushengage.pushengage

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.installations.FirebaseInstallationsException
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Wiring tests for FCM-config validation. The pure comparison logic is covered in
 * FcmConfigValidatorTest; here we verify that:
 *   - The sync callback persists the new `firebase_project_id` field to PEPrefs.
 *   - runConfigValidation fires the registered listener with the correct error code
 *     for each mismatch flavor, and reports the right short-circuit decision.
 *   - handleFirebaseTokenFailure classifies FIS `BAD_CONFIG` as
 *     FCM_LOCAL_CONFIG_INVALID and leaves all other failures alone.
 *
 * The validator's runtime lookup of `FirebaseApp.getInstance()` is mocked via
 * Mockito's `mockStatic`. That mock is thread-scoped — so we drive
 * runConfigValidation synchronously on the test thread rather than going through
 * the async OkHttp callback for mismatch assertions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FcmConfigIntegrationTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var prefs: PEPrefs
    private lateinit var firebaseAppStatic: MockedStatic<FirebaseApp>
    private var previousSingleton: Any? = null

    @Before
    fun setUp() {
        // Retries go to a recorder, never to a real timer that could fire in a later test.
        PushEngageTestSupport.installRecordingRetryScheduler()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()

        server = MockWebServer()
        server.start()

        prefs = PEPrefs(context).apply {
            siteKey = "test_site_key"
            siteStatus = PEConstants.ACTIVE
            backendCdnUrl = server.url("/").toString()
        }

        // A singleton of its own: see PushEngageTestSupport.installFreshSingleton.
        previousSingleton = PushEngageTestSupport.installFreshSingleton()
        PushEngageTestSupport.setStaticField("context", context)
        PushEngageTestSupport.setStaticField("prefs", prefs)
        PushEngage.setFcmConfigErrorListener(null)
        // Fresh dedup per test, so one test's error is neither suppressed in the next nor
        // replayed to the next test's listener.
        PELog.resetForTest()

        firebaseAppStatic = Mockito.mockStatic(FirebaseApp::class.java)
    }

    @After
    fun tearDown() {
        // First, before the server goes: late callbacks keep this test's singleton, now on
        // throwaway prefs (see PushEngageTestSupport.installFreshSingleton).
        PushEngageTestSupport.retireSingleton(context, previousSingleton)
        firebaseAppStatic.close()
        server.shutdown()
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngage.setFcmConfigErrorListener(null)
        PELog.resetForTest()
    }

    private fun stubFirebaseOptions(senderId: String?, projectId: String?) {
        val mockApp = mock<FirebaseApp>()
        val mockOptions = mock<FirebaseOptions>()
        whenever(mockOptions.gcmSenderId).thenReturn(senderId)
        whenever(mockOptions.projectId).thenReturn(projectId)
        whenever(mockApp.options).thenReturn(mockOptions)
        firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.getInstance() }.thenReturn(mockApp)
    }

    private fun invokeRunConfigValidation(serverSenderId: String?, serverProjectId: String?): Boolean {
        val method = PushEngage::class.java.getDeclaredMethod(
            "runConfigValidation",
            String::class.java,
            String::class.java
        )
        method.isAccessible = true
        return method.invoke(null, serverSenderId, serverProjectId) as Boolean
    }

    private fun invokeHandleFirebaseTokenFailure(ex: Throwable?) {
        val method = PushEngage::class.java.getDeclaredMethod(
            "handleFirebaseTokenFailure",
            Throwable::class.java
        )
        method.isAccessible = true
        method.invoke(null, ex)
    }

    private fun syncResponseBody(senderId: String, projectId: String?): String {
        val projectField = if (projectId == null) "" else ""","firebase_project_id":"$projectId""""
        return """
            {
              "data": {
                "site_id": 1,
                "site_status": "active",
                "is_eu": 0,
                "firebase_sender_id": "$senderId"$projectField,
                "geo_fetch": true,
                "delete_on_notification_disable": false,
                "api": {
                  "backend": "${server.url("/")}",
                  "backend_cdn": "${server.url("/")}",
                  "analytics": "${server.url("/")}",
                  "trigger": "${server.url("/")}",
                  "optin": "${server.url("/")}",
                  "log": "${server.url("/")}"
                }
              }
            }
        """.trimIndent()
    }

    // ---- sync callback persists the new firebase_project_id field ----

    /**
     * Waits up to [timeoutMs] for [predicate] to become true, polling every 20ms.
     * Avoids the flaky-on-CI pattern of a fixed Thread.sleep waiting for an async write.
     */
    private fun awaitUntil(timeoutMs: Long = 5000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    @Test
    fun sync_response_persistsFirebaseProjectIdToPrefs_andDoesNotFireListenerOnFirebaseUnavailable() {
        // FirebaseApp.getInstance() returns null on the OkHttp dispatcher thread (the
        // mockStatic stub is thread-scoped), so the validator returns FirebaseUnavailable
        // and the sync proceeds without firing the listener — the path tested here.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                syncResponseBody(senderId = "111", projectId = "my-project")
            )
        )
        var listenerFired = false
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ -> listenerFired = true })

        val method = PushEngage::class.java.getDeclaredMethod("callAndroidSync")
        method.isAccessible = true
        method.invoke(null)

        val syncRequest = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("Sync request must reach the server", syncRequest)
        assertTrue(syncRequest!!.path!!.contains("/sync/android"))

        assertTrue("Sync callback must finish writing firebaseProjectId to prefs",
                awaitUntil { prefs.firebaseProjectId == "my-project" })

        assertEquals("Sender ID must be persisted to prefs", "111", prefs.projectId)
        assertEquals("New firebase_project_id must be persisted to prefs",
                "my-project", prefs.firebaseProjectId)
        assertEquals("FirebaseUnavailable path must not fire the listener",
                false, listenerFired)
    }

    @Test
    fun sync_response_withoutFirebaseProjectId_persistsEmptyStringForLegacyBackend() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                syncResponseBody(senderId = "111", projectId = null)
            )
        )

        val method = PushEngage::class.java.getDeclaredMethod("callAndroidSync")
        method.isAccessible = true
        method.invoke(null)

        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertTrue("Sync callback must finish writing sender_id to prefs",
                awaitUntil { prefs.projectId == "111" })

        assertEquals("111", prefs.projectId)
        // Backend hasn't rolled out the field: prefs setter receives null,
        // which SharedPreferences stores as "" when read back.
        assertEquals("Legacy backend produces empty firebase_project_id in prefs",
                "", prefs.firebaseProjectId)
    }

    // ---- runConfigValidation: result interpretation + listener wiring ----

    @Test
    fun runConfigValidation_match_returnsFalse_andDoesNotFireListener() {
        stubFirebaseOptions(senderId = "111", projectId = "my-project")
        var captured: Int? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, _ -> captured = code })

        val isMismatch = invokeRunConfigValidation("111", "my-project")

        assertEquals(false, isMismatch)
        assertNull("Listener must not fire on match", captured)
    }

    @Test
    fun runConfigValidation_senderMismatch_returnsTrue_andFiresListenerWithSenderCode() {
        stubFirebaseOptions(senderId = "111", projectId = "my-project")
        var capturedCode: Int? = null
        var capturedMessage: String? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, message ->
            capturedCode = code
            capturedMessage = message
        })

        val isMismatch = invokeRunConfigValidation("999", "my-project")

        assertEquals(true, isMismatch)
        assertEquals(PEErrorCodes.FCM_SENDER_ID_MISMATCH, capturedCode)
        assertTrue(capturedMessage, capturedMessage!!.startsWith(
                "[PE-5001] FCM Sender ID mismatch: google-services.json has \"111\" but the PushEngage dashboard has \"999\"."))
    }

    @Test
    fun runConfigValidation_projectMismatch_returnsTrue_andFiresListenerWithProjectCode() {
        stubFirebaseOptions(senderId = "111", projectId = "my-project")
        var capturedCode: Int? = null
        var capturedMessage: String? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, message ->
            capturedCode = code
            capturedMessage = message
        })

        val isMismatch = invokeRunConfigValidation("111", "wrong-project")

        assertEquals(true, isMismatch)
        assertEquals(PEErrorCodes.FCM_PROJECT_ID_MISMATCH, capturedCode)
        assertTrue(capturedMessage, capturedMessage!!.startsWith(
                "[PE-5002] FCM project mismatch: google-services.json is for project \"my-project\" but the service-account JSON uploaded to PushEngage is for project \"wrong-project\"."))
    }

    @Test
    fun runConfigValidation_bothMismatch_returnsTrue_andFiresListenerWithBothMismatchCode() {
        stubFirebaseOptions(senderId = "111", projectId = "my-project")
        var capturedCode: Int? = null
        var capturedMessage: String? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, message ->
            capturedCode = code
            capturedMessage = message
        })

        val isMismatch = invokeRunConfigValidation("999", "wrong-project")

        assertEquals(true, isMismatch)
        // Distinct code so host apps can react differently to "both differ" vs
        // a single-field mismatch (e.g., escalate severity in a debug banner).
        assertEquals(PEErrorCodes.FCM_CONFIG_BOTH_MISMATCH, capturedCode)
        assertTrue(capturedMessage, capturedMessage!!.startsWith(
                "[PE-5004] FCM configuration mismatch: google-services.json has sender \"111\" / project \"my-project\" but the PushEngage dashboard has sender \"999\" / project \"wrong-project\"."))
    }

    @Test
    fun runConfigValidation_firebaseUnavailable_returnsFalse_andDoesNotFireListener() {
        // No FirebaseApp.getInstance() stub → returns null → FirebaseUnavailable result
        firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.getInstance() }.thenReturn(null)
        var fired = false
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ -> fired = true })

        val isMismatch = invokeRunConfigValidation("111", "my-project")

        assertEquals("FirebaseUnavailable must not short-circuit", false, isMismatch)
        assertEquals("FirebaseUnavailable must not fire the listener", false, fired)
    }

    @Test
    fun runConfigValidation_mismatchWithoutListener_returnsTrue_andDoesNotCrash() {
        stubFirebaseOptions(senderId = "111", projectId = "my-project")
        // No listener registered — must still report the mismatch via the return value.
        val isMismatch = invokeRunConfigValidation("999", "my-project")
        assertEquals(true, isMismatch)
    }

    // ---- FIS BAD_CONFIG token-fetch interpretation ----

    @Test
    fun handleFirebaseTokenFailure_badConfig_firesLocalConfigInvalidCode() {
        var capturedCode: Int? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, _ ->
            capturedCode = code
        })

        invokeHandleFirebaseTokenFailure(
            FirebaseInstallationsException(
                "Firebase Installations rejected install",
                FirebaseInstallationsException.Status.BAD_CONFIG
            )
        )

        assertEquals(PEErrorCodes.FCM_LOCAL_CONFIG_INVALID, capturedCode)
    }

    @Test
    fun handleFirebaseTokenFailure_fisUnavailable_doesNotFireListener() {
        var fired = false
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ -> fired = true })

        invokeHandleFirebaseTokenFailure(
            FirebaseInstallationsException(
                "FIS unavailable",
                FirebaseInstallationsException.Status.UNAVAILABLE
            )
        )

        assertEquals("Transient FIS errors must not be classified as config invalid",
                false, fired)
    }

    @Test
    fun handleFirebaseTokenFailure_genericIoException_doesNotFireListener() {
        var fired = false
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ -> fired = true })

        invokeHandleFirebaseTokenFailure(IOException("network unreachable"))

        assertEquals("Network errors must not be classified as config invalid", false, fired)
    }

    private fun withPlayServicesStatus(status: Int, block: () -> Unit) {
        val availability = mock<GoogleApiAvailabilityLight>()
        whenever(availability.isGooglePlayServicesAvailable(Mockito.any(Context::class.java))).thenReturn(status)
        Mockito.mockStatic(GoogleApiAvailabilityLight::class.java).use { static ->
            static.`when`<GoogleApiAvailabilityLight> { GoogleApiAvailabilityLight.getInstance() }
                .thenReturn(availability)
            block()
        }
    }

    @Test
    fun handleFirebaseTokenFailure_withoutPlayServices_reportsPE3003_inADebuggableApp() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        ShadowLog.clear()
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, _ -> codes.add(code) })

        withPlayServicesStatus(ConnectionResult.SERVICE_MISSING) {
            invokeHandleFirebaseTokenFailure(IOException("SERVICE_NOT_AVAILABLE"))
        }

        assertEquals(listOf(PEErrorCodes.PLAY_SERVICES_UNAVAILABLE), codes)
        val logs = ShadowLog.getLogs().filter { it.tag == PELog.TAG }
        assertEquals(1, logs.count { it.msg.startsWith("[PE-3003]") })
        // The generic failure line still follows, with the exception.
        assertTrue(logs.any { it.msg.startsWith("[FCM] Firebase token retrieval failed") })
    }

    @Test
    fun handleFirebaseTokenFailure_withPlayServices_reportsNoPE3003() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        ShadowLog.clear()
        withPlayServicesStatus(ConnectionResult.SUCCESS) {
            invokeHandleFirebaseTokenFailure(IOException("network unreachable"))
        }
        assertTrue(ShadowLog.getLogs().none { it.tag == PELog.TAG && it.msg.startsWith("[PE-3003]") })
    }

    @Test
    fun handleFirebaseTokenFailure_badConfig_doesNotAlsoCheckPlayServices() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        ShadowLog.clear()
        withPlayServicesStatus(ConnectionResult.SERVICE_MISSING) {
            invokeHandleFirebaseTokenFailure(
                FirebaseInstallationsException("bad", FirebaseInstallationsException.Status.BAD_CONFIG))
        }
        val logs = ShadowLog.getLogs().filter { it.tag == PELog.TAG }
        assertEquals(1, logs.count { it.msg.startsWith("[PE-5003]") })
        assertTrue(logs.none { it.msg.startsWith("[PE-3003]") })
    }

    @Test
    fun handleFirebaseTokenFailure_nullException_doesNotCrash() {
        invokeHandleFirebaseTokenFailure(null)
    }

    // ---- The setup checklist prints when no FCM token arrives ----

    private fun setupReports() =
        ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.msg.startsWith("[INIT] Setup check") }

    private fun setupReport(): String {
        assertEquals(1, setupReports().size)
        return setupReportText(ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg })
    }

    /** The report as printed: logcat gets one entry per row, so rejoin the header with its rows. */
    private fun setupReportText(msgs: List<String>): String {
        val start = msgs.indexOfFirst { it.startsWith("[INIT] Setup check") }
        check(start >= 0) { "no setup report in $msgs" }
        return (listOf(msgs[start]) + msgs.drop(start + 1).takeWhile { it.startsWith("  ") }).joinToString("\n")
    }

    @Test
    fun handleFirebaseTokenFailure_badConfig_printsTheSetupReport_afterPE5003() {
        PELog.setLevel(PELogLevel.DEBUG)
        invokeHandleFirebaseTokenFailure(
            FirebaseInstallationsException("bad", FirebaseInstallationsException.Status.BAD_CONFIG))
        val report = setupReport()
        assertTrue(report, report.contains("✘ FCM token"))
        assertTrue(report, report.contains("• Sync — not attempted: no FCM token (Firebase rejected the configuration)"))
        val logs = ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg }
        assertTrue(logs.toString(), logs.indexOfFirst { it.startsWith("[PE-5003]") } <
            logs.indexOfFirst { it.startsWith("[INIT] Setup check") })
    }

    @Test
    fun handleFirebaseTokenFailure_otherFailure_printsTheSetupReport() {
        PELog.setLevel(PELogLevel.DEBUG)
        withPlayServicesStatus(ConnectionResult.SUCCESS) {
            invokeHandleFirebaseTokenFailure(IOException("SERVICE_NOT_AVAILABLE"))
        }
        val report = setupReport()
        assertTrue(report, report.contains("• Sync — not attempted: no FCM token"))
    }
}
