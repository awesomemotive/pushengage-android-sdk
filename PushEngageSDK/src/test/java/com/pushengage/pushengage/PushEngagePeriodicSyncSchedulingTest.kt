package com.pushengage.pushengage

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

/**
 * A successful subscriber/add schedules the weekly and daily sync workers from its
 * main-thread callback. WorkManager.getInstance throws IllegalStateException when the host
 * app removed WorkManager's androidx.startup initializer and does not implement
 * Configuration.Provider; unguarded, that crashed the host on every new registration.
 *
 * Robolectric does not run androidx.startup, so WorkManager starts uninitialized here, as
 * in such a host app. The request goes through the real RestClient (BASE host pointed at
 * MockWebServer via prefs). On a device Retrofit runs the callback on the main thread, where
 * the exception crashes the app; on the JVM it runs it on OkHttp's thread inside a catch that
 * prints the exception to System.err. The tests capture System.err and fail on any trace.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngagePeriodicSyncSchedulingTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var prefs: PEPrefs
    private var previousSingleton: Any? = null
    private val originalErr = System.err
    private val capturedErr = java.io.ByteArrayOutputStream()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
        PELog.resetForTest()
        PushEngageTestSupport.resetWorkManager()
        System.setErr(java.io.PrintStream(TeeStream(originalErr, capturedErr), true))
        server = MockWebServer().also { it.start() }
        prefs = PEPrefs(context).apply {
            siteKey = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"
            siteStatus = PEConstants.ACTIVE
            backendUrl = server.url("/").toString()
            loggerUrl = server.url("/").toString()
            siteId = 1L
            deviceToken = "tok"
        }
        previousSingleton = PushEngageTestSupport.installFreshSingleton()
        PushEngageTestSupport.setStaticField("context", context)
        PushEngageTestSupport.setStaticField("prefs", prefs)
        PushEngageTestSupport.setStaticField("addSubscribeRetryCount", 0)
        PushEngageTestSupport.installRecordingRetryScheduler()
    }

    @After
    fun tearDown() {
        PushEngageTestSupport.retireSingleton(context, previousSingleton)
        server.shutdown()
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngageTestSupport.resetWorkManager()
        PELog.resetForTest()
        System.setErr(originalErr)
    }

    private class TeeStream(private val a: java.io.OutputStream, private val b: java.io.OutputStream) :
        java.io.OutputStream() {
        override fun write(byte: Int) { a.write(byte); synchronized(b) { b.write(byte) } }
        override fun write(bytes: ByteArray, off: Int, len: Int) { a.write(bytes, off, len); synchronized(b) { b.write(bytes, off, len) } }
    }

    /** One subscriber/add answered with a hash; fails if its callback threw. */
    private fun registerOnce(hash: String) {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":{"subscriber_hash":"$hash"}}"""))
        PushEngage.callAddSubscriberAPI()
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        val err = synchronized(capturedErr) { capturedErr.toString() }
        assertTrue("subscriber/add callback threw:\n$err", !err.contains("Exception"))
    }

    private fun warnings() = ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.type == Log.WARN }

    private fun headline(prefix: String) = warnings().filter { it.msg.startsWith(prefix) }

    @Test
    fun registration_withoutAnInitializedWorkManager_succeedsAndWarnsOncePerWorker() {
        registerOnce("h1")

        assertEquals("h1", prefs.hash)
        assertEquals(0, PushEngageTestSupport.getStaticField("addSubscribeRetryCount"))
        assertEquals(1, headline("[SYNC] Weekly site sync is not scheduled because WorkManager is not initialized").size)
        assertEquals(1, headline("[SYNC] Notification permission check is not scheduled because WorkManager is not initialized").size)
        // Logcat prints each line of the message as its own entry.
        val text = warnings().joinToString("\n") { it.msg }
        assertTrue(text, text.contains(
            "Fix: if you removed WorkManager's default initializer from your manifest, " +
                "implement Configuration.Provider in your Application"))
    }

    @Test
    fun secondRegistration_inTheSameProcess_doesNotWarnAgain() {
        registerOnce("h1")
        registerOnce("h2")

        assertEquals("h2", prefs.hash)
        assertEquals(1, headline("[SYNC] Weekly site sync is not scheduled because WorkManager is not initialized").size)
        assertEquals(1, headline("[SYNC] Notification permission check is not scheduled because WorkManager is not initialized").size)
    }

    @Test
    fun registration_withAnInitializedWorkManager_schedulesBothWorkersWithoutWarning() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        registerOnce("h1")

        val wm = WorkManager.getInstance(context)
        assertEquals(1, wm.getWorkInfosForUniqueWork(PEConstants.WEEKLY_SYNC_DATA).get().size)
        assertEquals(1, wm.getWorkInfosForUniqueWork(PEConstants.DAILY_SYNC_DATA).get().size)
        assertTrue(warnings().map { it.msg }.toString(), warnings().isEmpty())
    }
}
