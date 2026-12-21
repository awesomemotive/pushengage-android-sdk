package com.pushengage.pushengage

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.messaging.RemoteMessage
import com.pushengage.pushengage.Database.ChannelEntity
import com.pushengage.pushengage.Database.PERoomDatabase
import com.pushengage.pushengage.Service.NotificationService
import com.pushengage.pushengage.core.PEFirebaseMessagingService
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import com.pushengage.pushengage.notificationhandling.PENotificationHandlerActivity
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CopyOnWriteArrayList

/**
 * WARN and ERROR print by default in every build, so the everyday push path of a correctly
 * integrated app must print none: a valid push on a stored channel is posted, then the user
 * taps it (an http link, and a custom-scheme link the app does not handle, which falls back
 * to the launcher). Design decision 3: nothing here is something the developer can act on.
 *
 * Every SDK request (view and click tracking) goes to a local MockWebServer answering 200.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PushEngageHealthyPushLoggingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<String>()
    private var originalFlags = 0

    @Before
    fun setUp() {
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // no setprop override
        PELog.resetForTest()
        originalFlags = context.applicationInfo.flags
        (context as Application).setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        registerLauncherActivity()

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.path ?: ""
                return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("{}")
            }
        }
        server.start()
        PEPrefs(context).apply {
            siteKey = APP_ID
            siteStatus = PEConstants.ACTIVE
            hash = "preexisting_hash"
            // Matches the device state, so the push does not also send a subscriber-status update.
            setIsNotificationDisabled(0L)
            val url = server.url("/").toString()
            backendUrl = url
            backendCdnUrl = url
            analyticsUrl = url
            loggerUrl = url
            triggerUrl = url
        }
        PERoomDatabase.getDatabase(context).daoInterface().insert(
            ChannelEntity(
                CHANNEL_ID, "Promotions", "Sales and offers", "", "",
                "HIGH", "DEFAULT", "", "CUSTOM", "[100,200,100]", "CUSTOM", "FF0000",
                "", true, "PUBLIC"
            )
        )
    }

    @After
    fun tearDown() {
        context.applicationInfo.flags = originalFlags
        PERoomDatabase.getDatabase(context).openHelper.writableDatabase.execSQL("DELETE FROM Channel")
        server.shutdown()
        PushEngageTestSupport.resetSingleton()
        PELog.resetForTest()
    }

    @Test
    fun healthyPushAndClicks_debuggableApp_printNoWarnOrError() {
        setDebuggable(true)

        receivePush()
        clickWithUrl("https://example.com/sale")
        clickWithNoAppForTheLink("myapp://promo/42") // no app handles it: launcher fallback
        trackClick()

        assertEquals(PELogLevel.DEBUG, PELog.level())
        // The flow did print at DEBUG, so an empty WARN/ERROR list is not just silence.
        assertTrue(sdkLines().any { it.type == Log.DEBUG })
        assertTrue(
            sdkLines().map { it.msg }.toString(),
            sdkLines().any { it.type == Log.DEBUG && it.msg.contains("No app opens 'myapp:' links") }
        )
        assertNoWarnOrError()
    }

    @Test
    fun healthyPushAndClicks_releaseApp_printNothingAtAll() {
        setDebuggable(false)

        receivePush()
        clickWithUrl("https://example.com/sale")
        clickWithUrl("myapp://promo/42")
        trackClick()

        assertEquals(PELogLevel.WARN, PELog.level())
        assertTrue(sdkLines().map { "${it.type}: ${it.msg}" }.toString(), sdkLines().isEmpty())
    }

    @Test
    fun clickOnAUrlWithoutScheme_saysSo_atDebug() {
        setDebuggable(true)
        clickWithUrl("promo/42")
        val line = sdkLines().single { it.msg.contains("launching the app") }
        assertEquals(Log.DEBUG, line.type)
        assertEquals("[NOTIFICATION] Notification URL has no scheme; launching the app with it so the launch screen can handle it", line.msg)
        assertNoWarnOrError()
    }

    // ---- the click path in a cold process (build() never ran) ----

    @Test
    fun notificationHandlerActivity_inAColdProcess_appliesTheDebuggableDefault() {
        setDebuggable(true)
        PELog.resetForTest() // fresh process: WARN until something reads the app flags
        assertEquals(PELogLevel.WARN, PELog.level())

        clickWithNoAppForTheLink("myapp://promo/42")

        assertEquals(PELogLevel.DEBUG, PELog.level())
        assertTrue(sdkLines().any { it.type == Log.DEBUG && it.msg.contains("'myapp:' links") })
    }

    @Test
    fun notificationService_inAColdProcess_appliesTheDebuggableDefault() {
        setDebuggable(true)
        PELog.resetForTest()

        Robolectric.buildService(NotificationService::class.java).create()

        assertEquals(PELogLevel.DEBUG, PELog.level())
    }

    // ---- helpers ----

    private fun receivePush() {
        val service = Robolectric.setupService(PEFirebaseMessagingService::class.java)
        val message = RemoteMessage.Builder("sender-id")
            .setMessageId("m-healthy")
            .setData(
                mapOf(
                    "t" to "Summer sale",
                    "b" to "Everything 20% off",
                    "id" to "4242",
                    "tag" to "campaign-tag",
                    "ci" to CHANNEL_ID,
                    "u" to "https://example.com/sale",
                    "gk" to "promos",
                    "ab" to """[{"l":"Shop","u":"https://example.com/shop"},{"l":"Later","u":"myapp://later"}]""",
                    "ad" to """{"screen":"sale"}""",
                )
            )
            .build()
        service.onMessageReceived(message)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // The post happens on the image loader's IO coroutine, even with no images.
        awaitUntil("notification was not posted") { shadowOf(nm).allNotifications.isNotEmpty() }
        val posted = shadowOf(nm).allNotifications.single()
        assertEquals(CHANNEL_ID, posted.channelId)
        assertEquals(2, posted.actions.size)
        assertNotNull("channel was registered", nm.getNotificationChannel(CHANNEL_ID))
        // The view-tracking callback is delivered on the main looper.
        awaitUntil("view was not tracked") { drainMainLooper(); requests.any { it.contains("notification/view") } }
        drainMainLooper()
    }

    /** A click on a link no installed app opens: startActivity throws, as on a device. */
    private fun clickWithNoAppForTheLink(url: String) {
        val app = shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
        app.checkActivities(true)
        try {
            clickWithUrl(url)
        } finally {
            app.checkActivities(false)
        }
    }

    private fun clickWithUrl(url: String) {
        val intent = Intent(context, PENotificationHandlerActivity::class.java)
            .putExtra(PEConstants.URL_EXTRA, url)
            .putExtra(PEConstants.TAG_EXTRA, "campaign-tag")
            .putExtra(PEConstants.ID_EXTRA, 4242)
            .putExtra(PEConstants.DATA_EXTRA, hashMapOf("screen" to "sale"))
        Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent).create()
    }

    /** What the NotificationService started by the click does, in the same (test) process. */
    private fun trackClick() {
        val service = Robolectric.buildService(NotificationService::class.java).create().get()
        service.onStartCommand(
            Intent().putExtra(PEConstants.TAG_EXTRA, "campaign-tag").putExtra(PEConstants.ID_EXTRA, 4242),
            0, 1
        )
        awaitUntil("click was not tracked") { drainMainLooper(); requests.any { it.contains("notification/click") } }
        drainMainLooper()
    }

    /** A healthy app has a launcher activity; the custom-scheme fallback launches it. */
    private fun registerLauncherActivity() {
        val component = ComponentName(context.packageName, "com.example.MainActivity")
        val spm = shadowOf(context.packageManager)
        spm.addActivityIfNotPresent(component)
        spm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )
    }

    private fun drainMainLooper() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitUntil(message: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) fail("$message; lines: ${sdkLines().map { "${it.type}: ${it.msg}" }}")
            Thread.sleep(20)
        }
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
        const val APP_ID = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"
        const val CHANNEL_ID = "promotions"
    }
}
