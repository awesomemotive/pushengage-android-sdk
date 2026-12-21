package com.pushengage.pushengage

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.pushengage.pushengage.DataWorker.WeeklySyncDataWorker
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.helper.PESyncResponse
import com.pushengage.pushengage.model.response.AndroidSyncResponse
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Regression for audit finding C1: an empty (204) or incomplete 2xx sync / add-subscriber
 * body used to throw a NullPointerException in the Retrofit success callback. On a device
 * that callback runs on the main thread (Retrofit's Platform.Android MainThreadExecutor),
 * so the host app crashed, on every launch for a fresh install.
 *
 * Callbacks here are delivered through a main-looper executor, as on a device, and each
 * test asserts nothing escapes the looper.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngageSyncResponseValidationTest {

    private lateinit var context: Context
    private lateinit var prefs: PEPrefs
    private lateinit var server: MockWebServer
    private var originalContext: Any? = null
    private var originalPrefs: Any? = null

    private val mainThreadExecutor = Executor { r -> Handler(Looper.getMainLooper()).post(r) }

    @Before
    fun setUp() {
        // Retries go to a recorder, never to a real timer that could fire in a later test.
        PushEngageTestSupport.installRecordingRetryScheduler()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        server = MockWebServer()
        server.start()
        prefs = PEPrefs(context)
        prefs.siteKey = "dummy_site_key"
        originalContext = PushEngageTestSupport.getStaticField("context")
        originalPrefs = PushEngageTestSupport.getStaticField("prefs")
        PushEngageTestSupport.setStaticField("context", context)
        PushEngageTestSupport.setStaticField("prefs", prefs)
    }

    @After
    fun tearDown() {
        PushEngageTestSupport.restoreRetryScheduler()
        server.shutdown()
        PushEngageTestSupport.setStaticField("context", originalContext)
        PushEngageTestSupport.setStaticField("prefs", originalPrefs)
    }

    private fun deviceLikeApi(): RestClient.RTApiInterface =
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().setLenient().create()))
            .callbackExecutor(mainThreadExecutor)
            .build()
            .create(RestClient.RTApiInterface::class.java)

    /** Runs [action] with RestClient pointed at the loopback server and returns whatever escapes the main looper. */
    private fun runAndDrain(response: MockResponse, action: () -> Unit): Throwable? {
        server.enqueue(response)
        val api = deviceLikeApi()
        val rc = Mockito.mockStatic(RestClient::class.java)
        try {
            rc.`when`<RestClient.RTApiInterface> { RestClient.getBackendCdnClient(ArgumentMatchers.any()) }.thenReturn(api)
            rc.`when`<RestClient.RTApiInterface> { RestClient.getBackendClient(ArgumentMatchers.any()) }.thenReturn(api)
            action()
            assertNotNull("request reached the loopback server", server.takeRequest(10, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline) {
                try {
                    shadowOf(Looper.getMainLooper()).idle()
                } catch (t: Throwable) {
                    return t
                }
                Thread.sleep(50)
            }
            return null
        } finally {
            rc.close()
        }
    }

    private fun invokeStatic(name: String) {
        val m = PushEngage::class.java.getDeclaredMethod(name)
        m.isAccessible = true
        m.invoke(null)
    }

    @Test
    fun sync_emptyObject_doesNotCrash_andRegistersNothing() {
        val t = runAndDrain(MockResponse().setResponseCode(200).setBody("{}")) { invokeStatic("callAndroidSync") }
        assertNull("nothing may escape the main looper: $t", t)
        assertEquals("", prefs.hash)
    }

    @Test
    fun sync_http204_doesNotCrash() {
        val t = runAndDrain(MockResponse().setResponseCode(204)) { invokeStatic("callAndroidSync") }
        assertNull("nothing may escape the main looper: $t", t)
    }

    @Test
    fun sync_activeWithoutOptionalFields_doesNotCrash_andAppliesDefaults() {
        val body = "{\"data\":{\"site_status\":\"active\"}}"
        val t = runAndDrain(MockResponse().setResponseCode(200).setBody(body)) { invokeStatic("callAndroidSync") }
        assertNull("nothing may escape the main looper: $t", t)
        assertEquals("active", prefs.siteStatus)
        assertFalse(prefs.isGeoFetch)
        assertEquals(0L, prefs.eu)
    }

    @Test
    fun addSubscriber_emptyObject_doesNotCrash_andSavesNoHash() {
        val t = runAndDrain(MockResponse().setResponseCode(200).setBody("{}")) { invokeStatic("callAddSubscriberAPI") }
        assertNull("nothing may escape the main looper: $t", t)
        assertEquals("", prefs.hash)
    }

    @Test
    fun addSubscriber_validHash_isSaved() {
        val body = "{\"data\":{\"subscriber_hash\":\"dummy_hash\"}}"
        // A saved hash schedules the periodic sync workers; WorkManager is not initialised under Robolectric.
        val wm = Mockito.mockStatic(androidx.work.WorkManager::class.java)
        try {
            wm.`when`<androidx.work.WorkManager> { androidx.work.WorkManager.getInstance(ArgumentMatchers.any()) }
                .thenReturn(Mockito.mock(androidx.work.WorkManager::class.java))
            val t = runAndDrain(MockResponse().setResponseCode(200).setBody(body)) { invokeStatic("callAddSubscriberAPI") }
            assertNull(t)
            assertEquals("dummy_hash", prefs.hash)
        } finally {
            wm.close()
        }
    }

    @Test
    fun weeklySync_emptyObject_doesNotCrash() {
        val worker = WeeklySyncDataWorker(context, Mockito.mock(WorkerParameters::class.java))
        val t = runAndDrain(MockResponse().setResponseCode(200).setBody("{}")) { worker.callAndroidSync() }
        assertNull("nothing may escape the main looper: $t", t)
    }

    @Test
    fun weeklySync_activeWithoutSiteId_doesNotCrash() {
        prefs.setIsManuallyUnsubscribed(true) // keep the test to the sync callback itself
        val worker = WeeklySyncDataWorker(context, Mockito.mock(WorkerParameters::class.java))
        val body = "{\"data\":{\"site_status\":\"active\",\"api\":{}}}"
        val t = runAndDrain(MockResponse().setResponseCode(200).setBody(body)) { worker.callAndroidSync() }
        assertNull("nothing may escape the main looper: $t", t)
    }

    @Test
    fun applyActiveSite_missingApiBlock_keepsExistingUrls() {
        prefs.backendCdnUrl = "https://existing.example/"
        val data = Gson().fromJson("{\"data\":{\"site_status\":\"active\"}}", AndroidSyncResponse::class.java).data
        PESyncResponse.applyActiveSite(data, prefs)
        assertEquals("https://existing.example/", prefs.backendCdnUrl)
    }

    @Test
    fun usableData_rejectsMissingPieces() {
        assertNull(PESyncResponse.usableData(null))
        assertNull(PESyncResponse.usableData(Gson().fromJson("{}", AndroidSyncResponse::class.java)))
        assertNull(PESyncResponse.usableData(Gson().fromJson("{\"data\":{}}", AndroidSyncResponse::class.java)))
        assertTrue(PESyncResponse.usableData(
            Gson().fromJson("{\"data\":{\"site_status\":\"inactive\"}}", AndroidSyncResponse::class.java)) != null)
    }
}
