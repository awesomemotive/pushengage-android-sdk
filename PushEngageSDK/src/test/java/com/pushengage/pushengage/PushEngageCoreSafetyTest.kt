package com.pushengage.pushengage

import android.content.Context
import android.util.Log
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.pushengage.pushengage.Callbacks.PushEngageResponseCallback
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngageCoreSafetyTest {

    private lateinit var context: Context
    private var originalContext: Any? = null
    private var originalPrefs: Any? = null
    private var originalInProgress: Any? = null

    @Before
    fun setUp() {
        // Retries go to a recorder, never to a real timer that could fire in a later test.
        PushEngageTestSupport.installRecordingRetryScheduler()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()

        originalContext = getStaticField("context")
        originalPrefs = getStaticField("prefs")
        originalInProgress = getStaticField("isFirebaseApiCallInProgress")
    }

    @After
    fun tearDown() {
        PushEngageTestSupport.restoreRetryScheduler()
        setStaticField("context", originalContext)
        setStaticField("prefs", originalPrefs)
        setStaticField("isFirebaseApiCallInProgress", originalInProgress)
    }

    @Test
    fun getNotificationPermissionStatus_whenContextNull_returnsDenied() {
        setStaticField("context", null)

        val status = PushEngage.getNotificationPermissionStatus()

        assertEquals("denied", status)
    }

    @Test
    fun getSubscriptionStatus_whenSdkNotInitialized_returnsFailure() {
        setStaticField("context", null)
        setStaticField("prefs", null)

        var failedMessage: String? = null
        PushEngage.getSubscriptionStatus(object : PushEngageResponseCallback {
            override fun onSuccess(responseObject: Any?) {}

            override fun onFailure(errorCode: Int?, errorMessage: String?) {
                failedMessage = errorMessage
            }
        })

        assertEquals("SDK not initialized", failedMessage)
    }

    @Test
    fun unsubscribe_whenSdkNotInitialized_returnsFailure() {
        setStaticField("context", null)

        var failedMessage: String? = null
        PushEngage.unsubscribe(object : PushEngageResponseCallback {
            override fun onSuccess(responseObject: Any?) {}

            override fun onFailure(errorCode: Int?, errorMessage: String?) {
                failedMessage = errorMessage
            }
        })

        assertEquals("SDK not initialized", failedMessage)
    }

    @Test
    fun subscribeWithActivity_whenSdkNotInitialized_returnsFailure() {
        setStaticField("context", null)
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()

        var failedMessage: String? = null
        PushEngage.subscribe(activity, object : PushEngageResponseCallback {
            override fun onSuccess(responseObject: Any?) {}

            override fun onFailure(errorCode: Int?, errorMessage: String?) {
                failedMessage = errorMessage
            }
        })

        assertEquals("SDK not initialized", failedMessage)
    }

    @Test
    fun subscribe_whenTokenFetchAlreadyInProgress_skipsSecondGetTokenCall() {
        setStaticField("context", context)
        setStaticField("prefs", PEPrefs(context))
        setStaticField("isFirebaseApiCallInProgress", false)

        val firebaseAppStatic: MockedStatic<FirebaseApp> = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic: MockedStatic<FirebaseMessaging> = Mockito.mockStatic(FirebaseMessaging::class.java)
        try {
            val firebaseApp = Mockito.mock(FirebaseApp::class.java)
            val firebaseMessaging = Mockito.mock(FirebaseMessaging::class.java)
            val tokenTask = Mockito.mock(Task::class.java) as Task<String>

            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.initializeApp(context) }.thenReturn(firebaseApp)
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }
                .thenReturn(firebaseMessaging)

            Mockito.doNothing().`when`(firebaseMessaging).setAutoInitEnabled(true)
            whenever(firebaseMessaging.getToken()).thenReturn(tokenTask)
            whenever(tokenTask.addOnCompleteListener(any())).thenReturn(tokenTask)
            whenever(tokenTask.addOnFailureListener(any())).thenReturn(tokenTask)

            PushEngage.subscribe()
            PushEngage.subscribe()

            Mockito.verify(firebaseMessaging, Mockito.times(1)).getToken()
            assertTrue(getStaticField("isFirebaseApiCallInProgress") as Boolean)
        } finally {
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
        }
    }

    @Test
    fun subscribe_whenTokenTaskCompletesWithFailure_resetsInProgressFlag() {
        setStaticField("context", context)
        setStaticField("prefs", PEPrefs(context))
        setStaticField("isFirebaseApiCallInProgress", false)

        val firebaseAppStatic: MockedStatic<FirebaseApp> = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic: MockedStatic<FirebaseMessaging> = Mockito.mockStatic(FirebaseMessaging::class.java)
        try {
            val firebaseApp = Mockito.mock(FirebaseApp::class.java)
            val firebaseMessaging = Mockito.mock(FirebaseMessaging::class.java)
            val tokenTask = Mockito.mock(Task::class.java) as Task<String>
            val completedTask = Mockito.mock(Task::class.java) as Task<String>

            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.initializeApp(context) }.thenReturn(firebaseApp)
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }
                .thenReturn(firebaseMessaging)

            Mockito.doNothing().`when`(firebaseMessaging).setAutoInitEnabled(true)
            whenever(firebaseMessaging.getToken()).thenReturn(tokenTask)
            whenever(completedTask.isSuccessful).thenReturn(false)
            whenever(completedTask.exception).thenReturn(RuntimeException("token failure"))

            whenever(tokenTask.addOnCompleteListener(any())).thenAnswer { invocation ->
                val listener = invocation.arguments[0] as OnCompleteListener<String>
                listener.onComplete(completedTask)
                tokenTask
            }
            whenever(tokenTask.addOnFailureListener(any())).thenReturn(tokenTask)

            PushEngage.subscribe()

            assertEquals(false, getStaticField("isFirebaseApiCallInProgress"))
        } finally {
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
        }
    }

    @Test
    fun subscribe_whenFirebaseTaskIsNull_throwsAndStateRemainsAccessible() {
        setStaticField("context", context)
        setStaticField("prefs", PEPrefs(context))
        setStaticField("isFirebaseApiCallInProgress", false)

        val firebaseAppStatic: MockedStatic<FirebaseApp> = Mockito.mockStatic(FirebaseApp::class.java)
        val firebaseMessagingStatic: MockedStatic<FirebaseMessaging> = Mockito.mockStatic(FirebaseMessaging::class.java)
        try {
            val firebaseApp = Mockito.mock(FirebaseApp::class.java)
            val firebaseMessaging = Mockito.mock(FirebaseMessaging::class.java)

            firebaseAppStatic.`when`<FirebaseApp> { FirebaseApp.initializeApp(context) }.thenReturn(firebaseApp)
            firebaseMessagingStatic.`when`<FirebaseMessaging> { FirebaseMessaging.getInstance() }
                .thenReturn(firebaseMessaging)
            Mockito.doNothing().`when`(firebaseMessaging).setAutoInitEnabled(true)
            whenever(firebaseMessaging.getToken()).thenReturn(null)

            var thrown: Throwable? = null
            try {
                PushEngage.subscribe()
            } catch (t: Throwable) {
                thrown = t
            }

            assertNotNull(thrown)
            val state = getStaticField("isFirebaseApiCallInProgress")
            assertNotNull(state)
        } finally {
            firebaseMessagingStatic.close()
            firebaseAppStatic.close()
        }
    }

    private fun pe1003Warnings() = ShadowLog.getLogs()
        .filter { it.tag == "PushEngage" && it.type == Log.WARN && it.msg.startsWith("[PE-1003]") }

    @Test
    fun apiBeforeBuild_warnsPE1003_oncePerMethod() {
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear(); PELog.resetForTest()
        PushEngage.setWrapperVersion("1.0.0")
        PushEngage.setWrapperVersion("1.0.0")
        // A catalogued error prints three lines ([PE-1003] headline, Fix:, Docs:); count headlines.
        val warns = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.type == Log.WARN && it.msg.startsWith("[PE-") }
        assertEquals(1, warns.size)
        assertTrue(warns[0].msg.startsWith("[PE-1003] PushEngage.setWrapperVersion() was called before the SDK was initialized"))
    }

    @Test
    fun apiBeforeBuild_differentMethods_eachWarnOnce() {
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear(); PELog.resetForTest()
        PushEngage.setWrapperVersion("1.0.0")
        PushEngage.setSmallIconResource("ic_bell")
        PushEngage.setBadgeCount(3)
        PushEngage.setBadgeCount(0)
        val warns = pe1003Warnings()
        assertEquals(3, warns.size)
        assertTrue(warns.any { it.msg.startsWith("[PE-1003] PushEngage.setWrapperVersion()") })
        assertTrue(warns.any { it.msg.startsWith("[PE-1003] PushEngage.setSmallIconResource()") })
        assertTrue(warns.any { it.msg.startsWith("[PE-1003] PushEngage.setBadgeCount()") })
    }

    @Test
    fun callbackApiBeforeBuild_failsCallback_andWarnsPE1003WithMethodName() {
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear(); PELog.resetForTest()
        val failures = mutableListOf<String?>()
        val cb = object : PushEngageResponseCallback {
            override fun onSuccess(responseObject: Any?) {}
            override fun onFailure(errorCode: Int?, errorMessage: String?) { failures += errorMessage }
        }
        PushEngage.getSubscriberAttributes(cb)
        PushEngage.getSubscriberAttributes(cb)
        PushEngage.getSubscriberAttributes(null)
        // The callback still fails every time; the warning prints once for the method.
        assertEquals(listOf<String?>("SDK not initialized", "SDK not initialized"), failures)
        val warns = pe1003Warnings()
        assertEquals(1, warns.size)
        assertTrue(warns[0].msg, warns[0].msg.startsWith("[PE-1003] PushEngage.getSubscriberAttributes() was called before the SDK was initialized"))
    }

    @Test
    fun hostCallbackApisBeforeBuild_failTheCallback_andWarnPE1003WithMethodName() {
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear(); PELog.resetForTest()
        val cb = PushEngageTestSupport.RecordingCallback()
        PushEngage.getSubscriptionStatus(cb)
        PushEngage.getSubscriptionNotificationStatus(cb)
        PushEngage.getSubscriberId(cb)
        PushEngage.unsubscribe(cb)
        PushEngage.subscribe(Robolectric.buildActivity(FragmentActivity::class.java).setup().get(), cb)
        assertEquals("SDK not initialized", cb.failureMessage)
        val warns = pe1003Warnings().map { it.msg }
        for (name in listOf("getSubscriptionStatus", "getSubscriptionNotificationStatus", "getSubscriberId",
                "unsubscribe", "subscribe")) {
            assertEquals(warns.toString(), 1, warns.count { it.startsWith("[PE-1003] PushEngage.$name() was called") })
        }
        assertEquals(warns.toString(), 5, warns.size)
    }

    @Test
    fun sdkInternalCallersBeforeBuild_doNotWarnPE1003() {
        // NetworkChangeReceiver and PEPermissionHelperActivity call these whether or not the
        // host has called build(); the developer did nothing wrong.
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear(); PELog.resetForTest()
        assertEquals("denied", PushEngage.getNotificationPermissionStatus())
        PushEngage.subscribe()
        PushEngage::class.java.getDeclaredMethod("maybeAutoSubscribe").apply { isAccessible = true }.invoke(null)
        assertEquals(emptyList<ShadowLog.LogItem>(), pe1003Warnings())
    }

    @Test
    fun resetSingleton_installsARecordingRetryScheduler_whenNoneIsInstalled() {
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngageTestSupport.resetSingleton()
        assertTrue(PushEngage.retryScheduler is PushEngageTestSupport.RecordingRetryScheduler)
        // An installed recorder is kept, so a test's own handle stays valid.
        val mine = PushEngageTestSupport.installRecordingRetryScheduler()
        PushEngageTestSupport.resetSingleton()
        assertTrue(PushEngage.retryScheduler === mine)
    }

    private fun getStaticField(fieldName: String): Any? =
        PushEngageTestSupport.getStaticField(fieldName)

    private fun setStaticField(fieldName: String, value: Any?) =
        PushEngageTestSupport.setStaticField(fieldName, value)
}
