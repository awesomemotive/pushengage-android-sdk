package com.pushengage.pushengage.notificationhandling

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Regression for audit finding
 * (pe-android/PENotificationImageLoader/unguarded-notify-in-io-coroutine):
 *
 * setNotificationImages launches an unsupervised Dispatchers.IO coroutine with no handler,
 * and completion() -- which posts the notification via notify(build()) -- runs inside it.
 * A throw there (e.g. an oversized server-supplied bitmap making build/notify fail) reached
 * the thread's uncaught handler and could crash the host. The coroutine now contains any
 * throw from image loading and from completion().
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PENotificationImageLoaderCrashSafetyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun builder() = NotificationCompat.Builder(context, PEConstants.DEFAULT_CHANNEL_ID)

    /** A throwing completion (stand-in for notify/build failing on a bad bitmap) must not escape. */
    @Test
    fun throwingCompletion_doesNotReachUncaughtHandler() {
        val loader = PENotificationImageLoader(context)
        val payload = FCMPayloadModel(notificationId = 1) // no image URLs -> no Glide needed
        val latch = CountDownLatch(1)
        val uncaught = AtomicReference<Throwable?>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            loader.setNotificationImages(payload, builder()) {
                latch.countDown()
                throw RuntimeException("simulated notify/build failure on oversized bitmap")
            }
            assertTrue("completion should be invoked", latch.await(5, TimeUnit.SECONDS))
            Thread.sleep(300) // allow any propagation to a thread handler
            assertNull("completion's throw must be contained, not crash the host", uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /** With no images, completion must still run exactly once (notification still posts). */
    @Test
    fun noImages_completionStillRuns() {
        val loader = PENotificationImageLoader(context)
        val payload = FCMPayloadModel(notificationId = 2)
        val latch = CountDownLatch(1)
        loader.setNotificationImages(payload, builder()) { latch.countDown() }
        assertTrue("completion should run even with no images", latch.await(5, TimeUnit.SECONDS))
    }
}
