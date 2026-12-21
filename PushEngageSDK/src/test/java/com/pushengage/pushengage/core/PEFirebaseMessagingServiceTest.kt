package com.pushengage.pushengage.core

import org.junit.Assert.assertFalse
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import com.pushengage.pushengage.model.request.UpgradeSubscriberRequest
import org.junit.Assert.assertEquals
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.never
import org.robolectric.shadows.ShadowLog
import android.content.pm.ApplicationInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.messaging.RemoteMessage
import com.pushengage.pushengage.Database.DaoInterface
import com.pushengage.pushengage.Database.PERoomDatabase
import com.pushengage.pushengage.RestClient.RestClient
import com.pushengage.pushengage.helper.PEPrefs
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEFirebaseMessagingServiceTest {

    private lateinit var context: Context
    private lateinit var service: PEFirebaseMessagingService
    private lateinit var daoInterface: DaoInterface
    private lateinit var roomDatabase: PERoomDatabase
    private lateinit var roomDbStatic: MockedStatic<PERoomDatabase>
    private lateinit var restClientStatic: MockedStatic<RestClient>
    private lateinit var backendClient: RestClient.RTApiInterface

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()

        service = Robolectric.setupService(PEFirebaseMessagingService::class.java)
        daoInterface = mock(DaoInterface::class.java)
        roomDatabase = mock(PERoomDatabase::class.java)
        backendClient = mock(RestClient.RTApiInterface::class.java)

        roomDbStatic = Mockito.mockStatic(PERoomDatabase::class.java)
        roomDbStatic.`when`<PERoomDatabase> { PERoomDatabase.getDatabase(context) }.thenReturn(roomDatabase)
        Mockito.`when`(roomDatabase.daoInterface()).thenReturn(daoInterface)

        restClientStatic = Mockito.mockStatic(RestClient::class.java)
        restClientStatic.`when`<RestClient.RTApiInterface> { RestClient.getBackendClient(context) }
            .thenReturn(backendClient)
    }

    @After
    fun tearDown() {
        restClientStatic.close()
        roomDbStatic.close()
    }

    @Test
    fun onCreate_initialisesPELog_soADebuggableAppGetsItsDebugDefault() {
        // FCM can start the service in a process where Builder.build() never ran.
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.resetForTest()
        assertFalse(PELog.isDebuggableApp)
        try {
            Robolectric.setupService(PEFirebaseMessagingService::class.java)
            assertTrue(PELog.isDebuggableApp)
        } finally {
            PELog.resetForTest()
        }
    }

    @Test
    fun onMessageReceived_withMalformedAdditionalData_doesNotCrash() {
        val remoteMessage = RemoteMessage.Builder("sender-id")
            .setMessageId("m-1")
            .setData(
                mapOf(
                    "t" to "Test Title",
                    "b" to "Test Body",
                    "ci" to "test_channel",
                    "ad" to "{malformed-json"
                )
            )
            .build()

        service.onMessageReceived(remoteMessage)

        val payload = PEPrefs(context).payload
        assertTrue(payload.isNotEmpty())
    }

    @Test
    fun onNewToken_whenUpgradeSubscriberFails_doesNotCrash() {
        registered()
        Mockito.`when`(backendClient.upgradeSubscriber(Mockito.any()))
            .thenReturn(ImmediateCall(failure = IOException("network failure")))

        service.onNewToken("new_token_123")

        verify(backendClient, times(1)).upgradeSubscriber(Mockito.any())
    }

    // ---- Emulator finding F4 (2026-10-28): no upgrade before the device is registered ----

    private val appId = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"

    private fun registered(): PEPrefs = PEPrefs(context).apply {
        siteKey = appId
        siteId = 42L
        hash = "subscriber-hash"
        projectId = "123"
    }

    @Test
    fun onNewToken_onAFreshInstall_sendsNoUpgrade_andSaysTheTokenGoesWithTheRegistration() {
        // Observed: PUT subscriber/upgrade with {"device_token_hash":"","site_id":0} and an empty
        // X-Pe-App-Id, answered 400.
        PELog.setLevel(PELogLevel.DEBUG)
        ShadowLog.clear()

        service.onNewToken("new_token_123")

        verify(backendClient, never()).upgradeSubscriber(Mockito.any())
        assertTrue(ShadowLog.getLogs().any {
            it.tag == PELog.TAG && it.msg.contains("onNewToken: not registered yet; the token is sent with the next registration")
        })
        PELog.resetForTest()
    }

    @Test
    fun onNewToken_withAnUnknownAppIdThatNeverRegistered_sendsNoUpgrade() {
        // An App ID is stored but sync never succeeded (404): no site_id, no hash.
        PEPrefs(context).siteKey = appId
        service.onNewToken("new_token_123")
        verify(backendClient, never()).upgradeSubscriber(Mockito.any())
    }

    @Test
    fun onNewToken_withAHashButNoSiteId_orNoUsableAppId_sendsNoUpgrade() {
        registered().siteId = 0L
        service.onNewToken("t1")
        registered().siteKey = ""
        service.onNewToken("t2")
        registered().siteKey = "YOUR_APP_ID"
        service.onNewToken("t3")

        verify(backendClient, never()).upgradeSubscriber(Mockito.any())
    }

    @Test
    fun onNewToken_forARegisteredSubscriber_sendsTheUpgrade_andStoresTheTokenOnSuccess() {
        val prefs = registered()
        val captor = ArgumentCaptor.forClass(UpgradeSubscriberRequest::class.java)
        Mockito.`when`(backendClient.upgradeSubscriber(captor.capture()))
            .thenReturn(ImmediateCall(response = Response.success<ResponseBody?>(null)))

        service.onNewToken("new_token_123")

        verify(backendClient, times(1)).upgradeSubscriber(Mockito.any())
        assertEquals("subscriber-hash", captor.value.deviceTokenHash)
        assertEquals(42L, captor.value.siteId)
        assertEquals("new_token_123", captor.value.subscription.endpoint)
        assertEquals("new_token_123", prefs.deviceToken)
    }

    private class ImmediateCall<T>(
        private val response: Response<T>? = null,
        private val failure: Throwable? = null
    ) : Call<T> {
        private var canceled = false

        override fun clone(): Call<T> = ImmediateCall(response, failure)

        override fun execute(): Response<T> {
            if (failure != null) throw IOException(failure)
            return response ?: throw IllegalStateException("No response configured")
        }

        override fun enqueue(callback: Callback<T>) {
            if (failure != null) {
                callback.onFailure(this, failure)
            } else if (response != null) {
                callback.onResponse(this, response)
            } else {
                callback.onFailure(this, IllegalStateException("No response configured"))
            }
        }

        override fun isExecuted(): Boolean = false

        override fun cancel() {
            canceled = true
        }

        override fun isCanceled(): Boolean = canceled

        override fun request(): Request = Request.Builder().url("https://example.com").build()

        override fun timeout(): Timeout = Timeout.NONE
    }
}
