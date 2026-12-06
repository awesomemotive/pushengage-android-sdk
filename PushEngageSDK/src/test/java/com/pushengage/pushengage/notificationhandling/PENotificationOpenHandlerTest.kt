package com.pushengage.pushengage.notificationhandling

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.PushEngage
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.model.PENotificationActionType
import com.pushengage.pushengage.model.PENotificationOpenResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The notification open handler: what PENotificationHandlerActivity hands the app for each tap,
 * who opens the link (SDK by default, the app when the manifest says
 * `com.pushengage.auto_handle_deeplink_url` = false), sponsored taps, and the queue that holds
 * taps until a handler is set.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PENotificationOpenHandlerTest {

    private lateinit var app: Application
    private val received = mutableListOf<PENotificationOpenResult>()
    private val launcher by lazy { ComponentName(app.packageName, "com.example.MainActivity") }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
        PENotificationOpenDispatcher.resetForTests()
        received.clear()
        // A launcher activity, so getLaunchIntentForPackage() resolves like in a real app.
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(launcher)
        pm.addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        })
    }

    @After
    fun tearDown() {
        PENotificationOpenDispatcher.resetForTests()
        setAutoHandleMetaData(null)
    }

    // --- Default: the SDK opens the link and tells the handler ---

    @Test
    fun bodyTap_default_sdkOpensLinkAndHandlerIsTold() {
        PushEngage.setNotificationOpenHandler { received.add(it) }

        val activity = tap(bodyIntent(url = "https://shop.example/p/1"))

        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://shop.example/p/1", opened.dataString)

        assertEquals(1, received.size)
        val result = received[0]
        assertEquals(PENotificationActionType.OPENED, result.notificationAction.actionType)
        assertNull(result.notificationAction.actionId)
        assertEquals("https://shop.example/p/1", result.notificationAction.url)
        assertTrue(result.notificationAction.urlOpenedBySdk)

        assertEquals("tag-1", result.notification.tag)
        assertEquals("Sale", result.notification.title)
        assertEquals("50% off", result.notification.body)
        assertEquals("https://shop.example/p/1", result.notification.launchUrl)
        assertEquals(mapOf("sku" to "123"), result.notification.additionalData)
        assertEquals(listOf("action1", "action2"), result.notification.actionButtons.map { it.id })
        assertEquals("Buy", result.notification.actionButtons[0].label)
        assertEquals("https://shop.example/buy", result.notification.actionButtons[0].url)
        assertNull(result.notification.actionButtons[1].url)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun bodyTap_additionalDataThatIsNotAllStrings_reachesTheHandlerAsStrings() {
        // The service reads the payload's `ad` JSON into a map without checking value types,
        // so a sender can put in numbers, booleans, lists or null.
        @Suppress("UNCHECKED_CAST")
        val data = com.google.gson.Gson().fromJson(
                """{"sku":"123","count":5,"price":9.5,"vip":true,"tags":["a","b"],"gone":null}""",
                HashMap::class.java) as HashMap<String, String>
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1").apply { putExtra(PEConstants.DATA_EXTRA, data) })

        val additionalData: Map<String, String> = received.single().notification.additionalData
        assertEquals("123", additionalData["sku"])
        assertEquals("5", additionalData["count"])
        assertEquals("9.5", additionalData["price"])
        assertEquals("true", additionalData["vip"])
        assertEquals("[\"a\",\"b\"]", additionalData["tags"])
        assertEquals("every value must be a String", true, additionalData.values.all { it is String })
    }

    @Test
    fun bodyTap_listsAndObjectsInAdditionalData_reachTheHandlerAsTheirJson() {
        // Gson reads every JSON number as a Double, so numbers inside a list or object would
        // otherwise come out as "1.0". A null inside an object is kept, and nothing is
        // HTML-escaped, so the text is the JSON the sender wrote.
        @Suppress("UNCHECKED_CAST")
        val data = com.google.gson.Gson().fromJson(
                """{"gone":null,"whole":2.0,"ids":[1,2,3.5],"size":{"w":5,"h":null},"q":["a=b","<x>&"]}""",
                HashMap::class.java) as HashMap<String, String>
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1").apply { putExtra(PEConstants.DATA_EXTRA, data) })

        val additionalData: Map<String, String> = received.single().notification.additionalData
        assertEquals("null", additionalData["gone"])
        assertEquals("2", additionalData["whole"])
        assertEquals("[1,2,3.5]", additionalData["ids"])
        assertEquals("{\"w\":5,\"h\":null}", additionalData["size"])
        assertEquals("[\"a=b\",\"<x>&\"]", additionalData["q"])
    }

    @Test
    fun bodyTap_largeNumbersInAdditionalData_reachTheHandlerInPlainDigits() {
        // Java prints a Double of 1e7 or more in exponent form ("1.23456785E7"), so an order
        // ID would no longer match what the sender typed.
        @Suppress("UNCHECKED_CAST")
        val data = com.google.gson.Gson().fromJson(
                """{"big":1234567890123456,"frac":12345678.5,"huge":1e20,"small":0.25,"neg":-42,""" +
                        """"ids":[1234567890123456,12345678.5],"o":{"id":9007199254740992}}""",
                HashMap::class.java) as HashMap<String, String>
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1").apply { putExtra(PEConstants.DATA_EXTRA, data) })

        val additionalData: Map<String, String> = received.single().notification.additionalData
        assertEquals("1234567890123456", additionalData["big"])
        assertEquals("12345678.5", additionalData["frac"])
        assertEquals("100000000000000000000", additionalData["huge"])
        assertEquals("0.25", additionalData["small"])
        assertEquals("-42", additionalData["neg"])
        assertEquals("[1234567890123456,12345678.5]", additionalData["ids"])
        assertEquals("{\"id\":9007199254740992}", additionalData["o"])
    }

    @Test
    fun bodyTap_metaDataTrue_sameAsDefault() {
        setAutoHandleMetaData(true)
        PushEngage.setNotificationOpenHandler { received.add(it) }

        val activity = tap(bodyIntent(url = "https://shop.example/p/1"))

        assertEquals(Intent.ACTION_VIEW, shadowOf(activity).nextStartedActivity.action)
        assertTrue(received.single().notificationAction.urlOpenedBySdk)
    }

    // --- Manifest switch false: the app opens the link ---

    @Test
    fun bodyTap_metaDataFalse_sdkLaunchesAppAndDoesNotOpenLink() {
        setAutoHandleMetaData(false)
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1"))

        // Robolectric keeps one list of started activities for the app and its activities.
        val launched = shadowOf(app).nextStartedActivity
        assertEquals(launcher, launched.component)
        assertNull("the SDK must not open the link", shadowOf(app).nextStartedActivity)
        assertEquals("https://shop.example/p/1", launched.getStringExtra(PEConstants.URL_EXTRA))
        assertEquals(hashMapOf("sku" to "123"), launched.getSerializableExtra(PEConstants.DATA_EXTRA))

        val action = received.single().notificationAction
        assertEquals("https://shop.example/p/1", action.url)
        assertFalse(action.urlOpenedBySdk)
    }

    @Test
    fun bodyTap_metaDataFalseAsString_isHonoured() {
        // A manifest placeholder or resource can hand the value over as a string.
        setAutoHandleMetaData("false")
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1"))

        assertEquals(launcher, shadowOf(app).nextStartedActivity.component)
        assertNull("the SDK must not open the link", shadowOf(app).nextStartedActivity)
        assertFalse(received.single().notificationAction.urlOpenedBySdk)
    }

    @Test
    fun bodyTap_metaDataFalseAsStringInAnyCase_isHonoured() {
        // A string resource such as <string name="x">False</string> keeps the case it was typed in.
        setAutoHandleMetaData(" False ")
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/p/1"))

        assertEquals(launcher, shadowOf(app).nextStartedActivity.component)
        assertNull("the SDK must not open the link", shadowOf(app).nextStartedActivity)
        assertFalse(received.single().notificationAction.urlOpenedBySdk)
    }

    @Test
    fun bodyTap_metaDataUnreadableValue_fallsBackToSdkOpening() {
        setAutoHandleMetaData("nope")
        PushEngage.setNotificationOpenHandler { received.add(it) }

        val activity = tap(bodyIntent(url = "https://shop.example/p/1"))

        assertEquals(Intent.ACTION_VIEW, shadowOf(activity).nextStartedActivity.action)
        assertTrue(received.single().notificationAction.urlOpenedBySdk)
    }

    // --- Buttons, no link, analytics ---

    @Test
    fun buttonTap_reportsTakenWithButtonIdAndUrl() {
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = "https://shop.example/buy").putExtra(PEConstants.ACTION_EXTRA, "action1"))

        val action = received.single().notificationAction
        assertEquals(PENotificationActionType.TAKEN, action.actionType)
        assertEquals("action1", action.actionId)
        assertEquals("https://shop.example/buy", action.url)
        assertTrue(action.urlOpenedBySdk)
    }

    @Test
    fun tapWithoutLink_launchesAppAndReportsNoUrl() {
        PushEngage.setNotificationOpenHandler { received.add(it) }

        tap(bodyIntent(url = null))

        assertEquals(launcher, shadowOf(app).nextStartedActivity.component)
        val action = received.single().notificationAction
        assertNull(action.url)
        assertFalse(action.urlOpenedBySdk)
    }

    @Test
    fun clickIsStillTracked_whenHandlerIsSetAndAppOpensLinks() {
        setAutoHandleMetaData(false)
        PushEngage.setNotificationOpenHandler { received.add(it) }

        val activity = tap(bodyIntent(url = "https://shop.example/p/1").putExtra(PEConstants.ACTION_EXTRA, "action2"))

        val service = shadowOf(activity).nextStartedService
        assertNotNull(service)
        assertEquals("tag-1", service.getStringExtra(PEConstants.TAG_EXTRA))
        assertEquals("action2", service.getStringExtra(PEConstants.ACTION_EXTRA))
    }

    // --- Sponsored ---

    @Test
    fun sponsoredTap_sdkOpensLinkAndHandlerIsNotCalled_evenWhenAppOpensLinks() {
        setAutoHandleMetaData(false)
        PushEngage.setNotificationOpenHandler { received.add(it) }

        val activity = tap(bodyIntent(url = "https://sponsor.example").putExtra(PEConstants.SPONSORED_EXTRA, true))

        assertEquals("https://sponsor.example", shadowOf(activity).nextStartedActivity.dataString)
        assertNotNull("the click is still tracked", shadowOf(activity).nextStartedService)
        assertTrue(received.isEmpty())
    }

    // --- Queue: taps before the handler is set ---

    @Test
    fun tapBeforeHandlerIsSet_isDeliveredWhenItIsSet() {
        val activity = tap(bodyIntent(url = "https://shop.example/p/1"))
        assertEquals("the SDK still opens the link", Intent.ACTION_VIEW, shadowOf(activity).nextStartedActivity.action)
        assertTrue(received.isEmpty())

        PushEngage.setNotificationOpenHandler { received.add(it) }

        assertEquals("tag-1", received.single().notification.tag)
        assertTrue(received.single().notificationAction.urlOpenedBySdk)
    }

    @Test
    fun queuedTaps_areDeliveredInOrder_once() {
        tap(bodyIntent(url = "https://a.example", tag = "a"))
        tap(bodyIntent(url = "https://b.example", tag = "b"))

        PushEngage.setNotificationOpenHandler { received.add(it) }
        PushEngage.setNotificationOpenHandler { received.add(it) }

        assertEquals(listOf("a", "b"), received.map { it.notification.tag })
    }

    @Test
    fun queue_dropsOldestBeyondCap() {
        repeat(PENotificationOpenDispatcher.MAX_PENDING + 2) { i ->
            tap(bodyIntent(url = "https://shop.example/$i", tag = "t$i"))
        }

        PushEngage.setNotificationOpenHandler { received.add(it) }

        assertEquals(PENotificationOpenDispatcher.MAX_PENDING, received.size)
        assertEquals("t2", received.first().notification.tag)
        assertEquals("t${PENotificationOpenDispatcher.MAX_PENDING + 1}", received.last().notification.tag)
    }

    @Test
    fun removingTheHandler_queuesLaterTaps() {
        PushEngage.setNotificationOpenHandler { received.add(it) }
        PushEngage.setNotificationOpenHandler(null)

        tap(bodyIntent(url = "https://shop.example/p/1"))
        assertTrue(received.isEmpty())

        PushEngage.setNotificationOpenHandler { received.add(it) }
        assertEquals(1, received.size)
    }

    @Test
    fun handlerSetFromBackgroundThread_receivesQueuedTapOnMainThread() {
        tap(bodyIntent(url = "https://shop.example/p/1"))
        var deliveredOnMain = false

        val thread = Thread {
            PushEngage.setNotificationOpenHandler {
                deliveredOnMain = Looper.myLooper() == Looper.getMainLooper()
                received.add(it)
            }
        }
        thread.start()
        thread.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, received.size)
        assertTrue(deliveredOnMain)
    }

    @Test
    fun handlerThatThrows_doesNotStopTheNextTap() {
        tap(bodyIntent(url = "https://a.example", tag = "a"))
        tap(bodyIntent(url = "https://b.example", tag = "b"))

        PushEngage.setNotificationOpenHandler {
            received.add(it)
            if (it.notification.tag == "a") throw IllegalStateException("app bug")
        }

        assertEquals(listOf("a", "b"), received.map { it.notification.tag })
    }

    // --- helpers ---

    private fun bodyIntent(url: String?, tag: String = "tag-1"): Intent =
        Intent(app, PENotificationHandlerActivity::class.java).apply {
            if (url != null) putExtra(PEConstants.URL_EXTRA, url)
            putExtra(PEConstants.TAG_EXTRA, tag)
            putExtra(PEConstants.ID_EXTRA, 42)
            putExtra(PEConstants.DATA_EXTRA, hashMapOf("sku" to "123"))
            putExtra(PEConstants.TITLE_EXTRA, "Sale")
            putExtra(PEConstants.BODY_EXTRA, "50% off")
            putExtra(PEConstants.LAUNCH_URL_EXTRA, url)
            putExtra(PEConstants.ACTION_BUTTONS_EXTRA,
                    """[{"l":"Buy","i":"","u":"https://shop.example/buy"},{"l":"Later","i":"","u":""}]""")
        }

    private fun tap(intent: Intent): PENotificationHandlerActivity =
        Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent).create().get()

    private fun setAutoHandleMetaData(value: Any?) {
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo
        info.metaData = when (value) {
            null -> null
            is Boolean -> Bundle().apply { putBoolean(PEConstants.AUTO_HANDLE_DEEPLINK_URL_META_DATA, value) }
            else -> Bundle().apply { putString(PEConstants.AUTO_HANDLE_DEEPLINK_URL_META_DATA, value.toString()) }
        }
    }
}
