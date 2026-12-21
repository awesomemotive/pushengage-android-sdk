package com.pushengage.pushengage.notificationchannel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Database.ChannelEntity
import com.pushengage.pushengage.Database.DaoInterface
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * Regression for audit finding C6
 * (pe-android/PENotificationChannelHelper/unbounded-server-channel-cardinality-unguarded-os-limit):
 *
 * Each distinct server-chosen channel id created a new system notification channel with no
 * cap. Once the package hit the platform per-package channel cap (5000 on Android 12L+),
 * createNotificationChannel threw IllegalStateException ("Limit exceed; cannot create more
 * channels") on the host main thread from the push callback, crashing the host app — on the
 * server-channel path and on the default-channel path alike. Reproduced on an API 34 emulator.
 *
 * The helper now refuses to register a brand-new server channel once near the cap (falling
 * back to the default channel) and wraps both createNotificationChannel sites so the platform
 * exception can never escape to crash the host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PENotificationChannelLimitTest {

    private lateinit var context: Context
    private lateinit var daoInterface: DaoInterface

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        daoInterface = mock(DaoInterface::class.java)
    }

    private fun payload() = FCMPayloadModel(title = "T", body = "B", channelId = "test_channel", notificationId = 1)
    // Bound to the server channel, as PENotificationBuilder does for a payload with a channel id.
    private fun builder() = NotificationCompat.Builder(context, "test_channel")
    private fun channel(id: String) = ChannelEntity(
        id, "Channel $id", null, null, null, "IMPORTANCE_DEFAULT",
        "DEFAULT", null, "DEFAULT", null, "OFF", null, null, false, "VISIBILITY_PUBLIC"
    )

    /** Runs the helper and returns the channel the notification would be posted on. */
    private fun invoke(helper: PENotificationChannelHelper, didFetch: Boolean, published: () -> Unit = {}): String? {
        val notificationBuilder = builder()
        helper.setChannelInfo(
            channelId = "test_channel",
            payload = payload(),
            isDefault = false,
            notificationBuilder = notificationBuilder,
            didFetchChannelInfo = didFetch,
            publishNotification = published,
            channelInfo = { }
        )
        return notificationBuilder.build().channelId
    }

    /** At the cap, a brand-new server channel id must not be created; fall back to default, no crash. */
    @Test
    fun atCap_newServerChannel_fallsBackToDefault_withoutCreatingServerChannel() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels)
            .thenReturn(Collections.nCopies(PEConstants.MAX_NOTIFICATION_CHANNELS, mock(NotificationChannel::class.java)))
        whenever(nm.getNotificationChannel("test_channel")).thenReturn(null) // brand-new id
        whenever(daoInterface.getChannel("test_channel")).thenReturn(channel("test_channel"))

        val helper = PENotificationChannelHelper(context, daoInterface, nm)
        val postedOn = invoke(helper, didFetch = false)

        val captor = argumentCaptor<NotificationChannel>()
        verify(nm, org.mockito.kotlin.atLeastOnce()).createNotificationChannel(captor.capture())
        assertFalse("server channel must not be created at the cap", captor.allValues.any { it.id == "test_channel" })
        assertTrue("default channel used as fallback", captor.allValues.any { it.id == PEConstants.DEFAULT_CHANNEL_ID })
        assertEquals("the notification is posted on the default channel, not dropped", PEConstants.DEFAULT_CHANNEL_ID, postedOn)
    }

    // --- The notification must land on a channel that exists (PR review finding) ---

    private val realNotificationManager get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Channel lookup failed (offline, 404, no channel_id): used to be dropped with "No Channel found". */
    @Test
    fun channelLookupFailed_isPostedOnTheDefaultChannel() {
        whenever(daoInterface.getChannel("test_channel")).thenReturn(null)
        val helper = PENotificationChannelHelper(context, daoInterface, realNotificationManager)

        var published = false
        val postedOn = invoke(helper, didFetch = true, published = { published = true })

        assertTrue(published)
        assertEquals(PEConstants.DEFAULT_CHANNEL_ID, postedOn)
        assertNotNull("the default channel exists", realNotificationManager.getNotificationChannel(PEConstants.DEFAULT_CHANNEL_ID))
    }

    /** The server channel is set up normally: the notification stays on it. */
    @Test
    fun serverChannelSetUp_keepsItsChannel() {
        whenever(daoInterface.getChannel("test_channel")).thenReturn(channel("test_channel"))
        val helper = PENotificationChannelHelper(context, daoInterface, realNotificationManager)

        assertEquals("test_channel", invoke(helper, didFetch = false))
    }

    /** A channel already on the device is kept even when this push could not look it up. */
    @Test
    fun channelAlreadyOnTheDevice_keepsItsChannel_evenIfTheLookupFailed() {
        realNotificationManager.createNotificationChannel(NotificationChannel("test_channel", "Existing", NotificationManager.IMPORTANCE_HIGH))
        whenever(daoInterface.getChannel("test_channel")).thenReturn(null)
        val helper = PENotificationChannelHelper(context, daoInterface, realNotificationManager)

        assertEquals("test_channel", invoke(helper, didFetch = true))
    }

    /** Below the cap, the server channel is created normally. */
    @Test
    fun belowCap_newServerChannel_isCreated() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels).thenReturn(emptyList())
        whenever(nm.getNotificationChannel("test_channel")).thenReturn(null)
        whenever(daoInterface.getChannel("test_channel")).thenReturn(channel("test_channel"))

        val helper = PENotificationChannelHelper(context, daoInterface, nm)
        invoke(helper, didFetch = false)

        val captor = argumentCaptor<NotificationChannel>()
        verify(nm, org.mockito.kotlin.atLeastOnce()).createNotificationChannel(captor.capture())
        assertTrue(captor.allValues.any { it.id == "test_channel" })
    }

    /** If createNotificationChannel throws (e.g. a cap reached under us), it must not crash the host. */
    @Test
    fun serverChannelCreateThrows_isContained_noCrash() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels).thenReturn(emptyList())
        whenever(nm.getNotificationChannel("test_channel")).thenReturn(null)
        doThrow(IllegalStateException("Limit exceed; cannot create more channels"))
            .whenever(nm).createNotificationChannel(any())
        whenever(daoInterface.getChannel("test_channel")).thenReturn(channel("test_channel"))

        val helper = PENotificationChannelHelper(context, daoInterface, nm)
        invoke(helper, didFetch = false) // must not throw
    }

    /**
     * The exact on-device repro path: a null DB channel with didFetchChannelInfo=true routes
     * to createDefaultChannelIfRequired; at the cap that createNotificationChannel throws and
     * used to crash the host. It must now be contained, and publishNotification still runs.
     */
    @Test
    fun defaultChannelCreateThrows_isContained_stillPublishes() {
        val nm = mock(NotificationManager::class.java)
        doThrow(IllegalStateException("Limit exceed; cannot create more channels"))
            .whenever(nm).createNotificationChannel(any())
        whenever(daoInterface.getChannel("test_channel")).thenReturn(null)

        val helper = PENotificationChannelHelper(context, daoInterface, nm)
        var published = false
        invoke(helper, didFetch = true, published = { published = true })

        assertTrue("publishNotification should still run after a contained channel failure", published)
        verify(nm, org.mockito.kotlin.atLeastOnce()).createNotificationChannel(any()) // default-channel attempts were made and contained
    }

    /** Re-registering an existing channel id at the cap is allowed (it is an update, not growth). */
    @Test
    fun atCap_existingServerChannel_isStillUpdated() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels)
            .thenReturn(Collections.nCopies(PEConstants.MAX_NOTIFICATION_CHANNELS, mock(NotificationChannel::class.java)))
        whenever(nm.getNotificationChannel("test_channel"))
            .thenReturn(NotificationChannel("test_channel", "n", NotificationManager.IMPORTANCE_LOW)) // already exists
        whenever(daoInterface.getChannel("test_channel")).thenReturn(channel("test_channel"))

        val helper = PENotificationChannelHelper(context, daoInterface, nm)
        invoke(helper, didFetch = false)

        val captor = argumentCaptor<NotificationChannel>()
        verify(nm, org.mockito.kotlin.atLeastOnce()).createNotificationChannel(captor.capture())
        assertTrue("existing channel id should still be updated at the cap", captor.allValues.any { it.id == "test_channel" })
    }
}
