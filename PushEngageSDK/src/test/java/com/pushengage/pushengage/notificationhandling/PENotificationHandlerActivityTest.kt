package com.pushengage.pushengage.notificationhandling

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEConstants
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Tests for PENotificationHandlerActivity — notification click handling.
 *
 * This activity is completely untested. It handles intent navigation when
 * a user taps a notification or action button. Key crash risks:
 * - getLaunchIntentForPackage() returning null (line 70)
 * - Missing intent extras
 * - Invalid URL format
 *
 * Uses Theme.AppCompat.Light.NoActionBar to satisfy AppCompatActivity requirements.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class PENotificationHandlerActivityTest {

    @Before
    fun setUp() {
        // Set the application theme to AppCompat to avoid IllegalStateException
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        app.setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
    }

    // --- Intent with URL ---

    @Test
    fun handleIntent_withUrl_opensActionView() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.URL_EXTRA, "https://example.com/page")
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        val shadowActivity = shadowOf(activity)
        val nextStartedActivity = shadowActivity.nextStartedActivity

        // Should have started an ACTION_VIEW or service intent
        assertNotNull("Should start an activity or service", nextStartedActivity)
        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    // --- Intent without URL ---

    @Test
    fun handleIntent_withoutUrl_launchesMainPackage() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)
        // No URL_EXTRA

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    @Test
    fun handleIntent_nullUrl_launchesMainPackage() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.URL_EXTRA, null as String?)
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    // --- Missing extras ---

    @Test
    fun handleIntent_nullDataExtra_doesNotCrash() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        // No DATA_EXTRA set
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    @Test
    fun handleIntent_missingAllExtras_doesNotCrash() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        // Completely bare intent — no extras at all

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    // --- Service started ---

    @Test
    fun handleIntent_startsNotificationService() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)
        intent.putExtra(PEConstants.ACTION_EXTRA, "action1")

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        val shadowActivity = shadowOf(activity)
        val startedService = shadowActivity.nextStartedService

        assertNotNull("Should start NotificationService", startedService)
        assertEquals("test_tag", startedService?.getStringExtra(PEConstants.TAG_EXTRA))
    }

    // --- Activity finishes ---

    @Test
    fun handleIntent_finishesActivity() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should call finish()", activity.isFinishing)
    }

    // --- URL handling edge cases ---

    @Test
    fun handleIntent_invalidUrl_doesNotCrash() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.URL_EXTRA, "not a valid url ://@@")
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing even with invalid URL", activity.isFinishing)
    }

    @Test
    fun handleIntent_withData_doesNotCrash() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.URL_EXTRA, "https://example.com")
        intent.putExtra(PEConstants.TAG_EXTRA, "test_tag")
        intent.putExtra(PEConstants.ID_EXTRA, 42)
        val data = hashMapOf("key1" to "value1", "key2" to "value2")
        intent.putExtra(PEConstants.DATA_EXTRA, data)

        val activity = Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent)
            .create()
            .get()

        assertTrue("Activity should be finishing", activity.isFinishing)
    }

    // --- Audit A2: scheme gating of the payload URL ---

    private fun startWithUrl(url: String, data: HashMap<String, String>? = null): android.app.Activity {
        val intent = Intent(ApplicationProvider.getApplicationContext(), PENotificationHandlerActivity::class.java)
        intent.putExtra(PEConstants.URL_EXTRA, url)
        intent.putExtra(PEConstants.ID_EXTRA, 42)
        if (data != null) intent.putExtra(PEConstants.DATA_EXTRA, data)
        return Robolectric.buildActivity(PENotificationHandlerActivity::class.java, intent).create().get()
    }

    @Test
    fun httpsUrl_opensBrowsableView_withoutDataExtra() {
        val activity = startWithUrl("https://example.com/page", hashMapOf("k" to "v"))
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("https should open a VIEW intent", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertTrue("must be a browsable link-out", started.categories?.contains(Intent.CATEGORY_BROWSABLE) == true)
        assertEquals("https", started.data?.scheme)
        // Must NOT hand the notification's data to a third-party browser.
        assertNull("no data extra to third-party browser", started.getStringExtra(PEConstants.DATA_EXTRA))
    }

    // --- Other apps' links: opened like a link on a web page (PR review finding) ---

    /** A browsable VIEW of [url], to no particular app, carrying none of the notification's data. */
    private fun assertOpenedLikeAWebLink(started: Intent?, url: String) {
        assertNotNull("$url should be opened", started)
        assertEquals(Intent.ACTION_VIEW, started!!.action)
        assertEquals(url, started.dataString)
        assertTrue("only apps that accept browser links: $url", started.categories?.contains(Intent.CATEGORY_BROWSABLE) == true)
        assertNull("Android picks the app: $url", started.`package`)
        assertNull("no notification data for another app: $url", started.getStringExtra(PEConstants.DATA_EXTRA))
    }

    @Test
    fun telMailtoAndMarketLinks_openInTheirAppsLikeAWebLink_withoutTheData() {
        // The dashboard's Android Deep Link and action-button URLs accept these. tel: only
        // fills in the dialer; it never places a call.
        for (url in listOf("tel:+15550001111", "mailto:support@example.com", "sms:+15550001111",
                "market://details?id=com.example.app", "whatsapp://send?text=hi")) {
            val activity = startWithUrl(url, hashMapOf("k" to "v"))
            assertOpenedLikeAWebLink(shadowOf(activity).nextStartedActivity, url)
        }
    }

    @Test
    fun schemesABrowserNeverOpens_areNotOpened_theAppIsLaunchedWithTheUrl() {
        registerLauncher()
        for (url in listOf("content://com.other.provider/secret", "file:///sdcard/a.txt",
                "intent://scan/#Intent;scheme=zxing;package=com.other;end", "javascript:alert(1)",
                "data:text/html,hi", "android-app://com.other/http/example.com")) {
            startWithUrl(url, hashMapOf("k" to "v"))
            val launched = shadowOf(app).nextStartedActivity
            assertEquals("$url must not be opened", Intent.ACTION_MAIN, launched?.action)
            assertEquals(url, launched!!.getStringExtra(PEConstants.URL_EXTRA))
            assertNull("nothing else is started for $url", shadowOf(app).nextStartedActivity)
        }
    }

    @Test
    fun schemesABrowserNeverOpens_areNotOpened_evenWhenTheHostHandlesThem() {
        registerLauncher()
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.FileViewer"), viewFilter("file"))

        startWithUrl("file:///data/data/com.example/secret", hashMapOf("k" to "v"))

        assertEquals(Intent.ACTION_MAIN, shadowOf(app).nextStartedActivity?.action)
        assertNull("nothing else is started", shadowOf(app).nextStartedActivity)
    }

    // --- Host's own deep links (custom schemes) ---

    private val app get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun registerActivity(component: android.content.ComponentName, filter: android.content.IntentFilter) {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(component, filter)
    }

    private fun viewFilter(scheme: String) = android.content.IntentFilter(Intent.ACTION_VIEW).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataScheme(scheme)
    }

    private fun registerLauncher() {
        registerActivity(
            android.content.ComponentName(app.packageName, "com.example.host.MainActivity"),
            android.content.IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )
    }

    @Test
    fun hostDeepLink_opensInsideTheHostApp_withTheNotificationData() {
        // The documented deep link (app://www.pushengage.com/trigger) worked before the scheme
        // gate and must keep working with no extra setup by the host.
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.DeepLinkActivity"), viewFilter("app"))
        val url = "app://www.pushengage.com/trigger?key1=v1"

        val activity = startWithUrl(url, hashMapOf("k" to "v"))

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("the host's own deep-link screen should open", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(url, started.dataString)
        assertEquals("opened inside the host app only", app.packageName, started.`package`)
        assertTrue("the notification data reaches the host", started.getStringExtra(PEConstants.DATA_EXTRA)!!.contains("\"k\":\"v\""))
    }

    private fun browsableHttpsFilter(host: String) = android.content.IntentFilter(Intent.ACTION_VIEW).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addCategory(Intent.CATEGORY_BROWSABLE)
        addDataScheme("https")
        addDataAuthority(host, null)
    }

    @Test
    fun httpsLinkHandledByTheHostsOwnAppLink_getsTheNotificationData() {
        // A host that opens its own https links (App Links) read the data extra before the
        // scheme gate; it must keep getting it.
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.ProductActivity"), browsableHttpsFilter("shop.example.com"))
        val url = "https://shop.example.com/product/123"

        val activity = startWithUrl(url, hashMapOf("k" to "v"))

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(url, started.dataString)
        assertEquals("pinned to the host app", app.packageName, started.`package`)
        assertTrue("the host's App Link gets the data", started.getStringExtra(PEConstants.DATA_EXTRA)!!.contains("\"k\":\"v\""))
    }

    @Test
    fun httpsLinkHandledByABrowser_doesNotGetTheNotificationData() {
        registerActivity(android.content.ComponentName("com.example.browser", "com.example.browser.Main"), browsableHttpsFilter("shop.example.com"))

        val activity = startWithUrl("https://shop.example.com/product/123", hashMapOf("k" to "v"))

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertNull("not pinned to any app", started.`package`)
        assertNull("a browser never gets the data", started.getStringExtra(PEConstants.DATA_EXTRA))
    }

    @Test
    fun upperCaseSchemes_areOpenedLikeLowerCaseOnes() {
        // Review finding: intent-filter scheme matching is case-sensitive, so these reached
        // nothing and fell back to the launch screen.
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.DeepLinkActivity"), viewFilter("app"))

        val web = startWithUrl("HTTPS://example.com/Page")
        val opened = shadowOf(web).nextStartedActivity
        assertEquals("https://example.com/Page", opened.dataString)
        assertTrue(opened.categories?.contains(Intent.CATEGORY_BROWSABLE) == true)

        val own = startWithUrl("APP://www.pushengage.com/trigger", hashMapOf("k" to "v"))
        val deepLink = shadowOf(own).nextStartedActivity
        assertEquals("app://www.pushengage.com/trigger", deepLink.dataString)
        assertEquals("opened in the host", app.packageName, deepLink.`package`)
    }

    @Test
    fun upperCaseNeverOpenedSchemes_areStillNotOpened() {
        registerLauncher()
        startWithUrl("FILE:///sdcard/a.txt")
        assertEquals(Intent.ACTION_MAIN, shadowOf(app).nextStartedActivity?.action)
    }

    @Test
    fun deepLinkTheHostAlsoHandles_opensInTheHost_notInAnotherAppClaimingIt() {
        registerActivity(android.content.ComponentName("com.other.app", "com.other.app.Grabber"), viewFilter("app"))
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.DeepLinkActivity"), viewFilter("app"))

        val activity = startWithUrl("app://www.pushengage.com/trigger", hashMapOf("k" to "v"))

        val started = shadowOf(activity).nextStartedActivity
        assertEquals("the host's own screen wins", app.packageName, started.`package`)
        assertNotNull(started.getStringExtra(PEConstants.DATA_EXTRA))
    }

    @Test
    fun deepLinkOnlyAnotherAppHandles_opensLikeAWebLink_withoutTheData() {
        registerActivity(android.content.ComponentName("com.other.app", "com.other.app.Handler"), viewFilter("otherapp"))

        val activity = startWithUrl("otherapp://open?id=1", hashMapOf("k" to "v"))

        assertOpenedLikeAWebLink(shadowOf(activity).nextStartedActivity, "otherapp://open?id=1")
    }

    // --- Issue 69: the same link tapped again after it cold-started the app ---

    // The first tap's VIEW intent became the root of the app's task, so an equal intent
    // only brought the task to the front (START_TASK_TO_FRONT) and the screen never opened.

    @Test
    @Config(sdk = [34])
    fun sameHostDeepLinkTappedTwice_startsTwoDifferentIntents() {
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.DeepLinkActivity"), viewFilter("app"))
        val url = "app://www.pushengage.com/trigger?source=qa"

        val first = shadowOf(startWithUrl(url)).nextStartedActivity
        val second = shadowOf(startWithUrl(url)).nextStartedActivity

        assertNotNull(first.identifier)
        assertNotNull(second.identifier)
        assertFalse("each tap is its own intent, so the screen opens on top", first.filterEquals(second))
        assertEquals(url, second.dataString)
        assertEquals(app.packageName, second.`package`)
    }

    @Test
    @Config(sdk = [34])
    fun sameHostAppLinkTappedTwice_startsTwoDifferentIntents() {
        registerActivity(android.content.ComponentName(app.packageName, "com.example.host.ProductActivity"), browsableHttpsFilter("shop.example.com"))
        val url = "https://shop.example.com/product/123"

        val first = shadowOf(startWithUrl(url)).nextStartedActivity
        val second = shadowOf(startWithUrl(url)).nextStartedActivity

        assertEquals(app.packageName, second.`package`)
        assertFalse(first.filterEquals(second))
    }

    @Test
    @Config(sdk = [34])
    fun linksToOtherApps_getNoIdentifier() {
        registerActivity(android.content.ComponentName("com.example.browser", "com.example.browser.Main"), browsableHttpsFilter("shop.example.com"))

        val web = shadowOf(startWithUrl("https://shop.example.com/product/123")).nextStartedActivity
        val tel = shadowOf(startWithUrl("tel:+15550001111")).nextStartedActivity

        assertNull("a browser link is left as it was", web.identifier)
        assertNull("another app's link is left as it was", tel.identifier)
    }

    @Test
    fun linkNoAppOpens_launchesTheAppWithTheUrl() {
        registerLauncher()
        shadowOf(app).checkActivities(true) // startActivity now throws when nothing handles it
        val url = "myapp://pay?to=someone"

        startWithUrl(url)

        val launched = shadowOf(app).nextStartedActivity
        assertNotNull("the app is launched instead", launched)
        assertEquals("a launch, not a VIEW of the link", Intent.ACTION_MAIN, launched.action)
        assertEquals("the launch screen gets the URL so the host can handle it", url, launched.getStringExtra(PEConstants.URL_EXTRA))
        assertNull("nothing else is started", shadowOf(app).nextStartedActivity)
    }
}
