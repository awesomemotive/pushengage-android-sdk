package com.pushengage.pushengage.notificationchannel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Database.ChannelEntity
import com.pushengage.pushengage.Database.DaoInterface
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.Collections

/**
 * Log levels of the channel helper's guards (design decision 3): a bad server-side channel
 * setting is recovered per push and nothing the host developer can fix, so it is DEBUG with
 * the channel ID and the bad value; a push that loses its channel or is not shown is WARN
 * once per process (per channel for a failed create), then DEBUG.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PENotificationChannelHelperLoggingTest {

    private lateinit var context: Context
    private lateinit var daoInterface: DaoInterface

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        daoInterface = mock(DaoInterface::class.java)
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO)
        PELog.resetForTest()
        PELog.setLevel(PELogLevel.DEBUG)
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun lines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }
    private fun warnings() = lines().filter { it.type >= Log.WARN }.map { it.msg }

    private fun entity(id: String, vibration: String = "DEFAULT", pattern: String? = null, led: String = "DEFAULT", ledCode: String? = null) =
        ChannelEntity(id, "Channel $id", null, null, null, "DEFAULT", "DEFAULT", null, vibration, pattern, led, ledCode, null, false, "PUBLIC")

    private fun push(helper: PENotificationChannelHelper, channelId: String, didFetch: Boolean = false) {
        helper.setChannelInfo(
            channelId = channelId,
            payload = FCMPayloadModel(title = "T", body = "B", channelId = channelId, notificationId = 1),
            isDefault = false,
            notificationBuilder = NotificationCompat.Builder(context, channelId),
            didFetchChannelInfo = didFetch,
            publishNotification = { },
            channelInfo = { }
        )
    }

    private val realNm get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    fun invalidLedColour_isDebug_withTheChannelAndTheValue() {
        whenever(daoInterface.getChannel("promo")).thenReturn(entity("promo", led = "CUSTOM", ledCode = "ZZZ"))
        push(PENotificationChannelHelper(context, daoInterface, realNm), "promo")

        assertEquals(emptyList<String>(), warnings())
        val debug = lines().filter { it.type == Log.DEBUG }.map { it.msg }
        // Both the builder (pre-O path, always run) and the channel setter report it.
        assertEquals(
            debug.toString(), 2,
            debug.count { it == "[NOTIFICATION] Channel 'promo': LED colour 'ZZZ' from the channel settings is invalid; using the default" }
        )
        // The throwable is attached (its stack follows the line), not appended to the text.
        val all = lines()
        val i = all.indexOfFirst { it.msg.contains("LED colour 'ZZZ'") }
        assertTrue(all[i + 1].msg, all[i + 1].type == Log.DEBUG && all[i + 1].msg.matches(Regex("""java\.lang\.\w+Exception.*""")))
    }

    @Test
    fun invalidVibrationPattern_isDebug_withTheChannelAndTheValue() {
        whenever(daoInterface.getChannel("promo")).thenReturn(entity("promo", vibration = "CUSTOM", pattern = "not-json"))
        push(PENotificationChannelHelper(context, daoInterface, realNm), "promo")

        assertEquals(emptyList<String>(), warnings())
        assertTrue(lines().map { it.msg }.toString(), lines().any {
            it.type == Log.DEBUG && it.msg == "[NOTIFICATION] Channel 'promo': vibration pattern 'not-json' from the channel settings is invalid; using the default"
        })
    }

    @Test
    fun nearTheChannelLimit_warnsOnce_thenDebug() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels)
            .thenReturn(Collections.nCopies(PEConstants.MAX_NOTIFICATION_CHANNELS, mock(NotificationChannel::class.java)))
        whenever(daoInterface.getChannel(any())).thenAnswer { entity(it.arguments[0] as String) }
        val helper = PENotificationChannelHelper(context, daoInterface, nm)

        push(helper, "new-1")
        push(helper, "new-2")

        val limit = lines().filter { it.msg.contains("close to the system limit") }
        assertEquals(listOf(Log.WARN, Log.DEBUG), limit.map { it.type })
        assertTrue(limit[0].msg, limit[0].msg.contains("channel 'new-1' was not created"))
    }

    @Test
    fun channelCreateFailure_warnsOncePerChannel() {
        val nm = mock(NotificationManager::class.java)
        whenever(nm.notificationChannels).thenReturn(emptyList())
        doThrow(IllegalStateException("boom")).whenever(nm).createNotificationChannel(any())
        whenever(daoInterface.getChannel(any())).thenAnswer { entity(it.arguments[0] as String) }
        val helper = PENotificationChannelHelper(context, daoInterface, nm)

        push(helper, "a")
        push(helper, "a")
        push(helper, "b")

        val create = lines().filter { it.msg.startsWith("[NOTIFICATION] Could not create notification channel") }
        assertEquals(listOf(Log.WARN, Log.DEBUG, Log.WARN), create.map { it.type })
        assertTrue(create[2].msg, create[2].msg.contains("'b'"))
        // The default-channel fallback also fails here: reported once, not once per push.
        assertEquals(1, warnings().count { it.startsWith("[NOTIFICATION] Could not create the default notification channel") })
    }

    @Test
    fun defaultChannelCreateFailure_warnsOnce() {
        val nm = mock(NotificationManager::class.java)
        doThrow(IllegalStateException("boom")).whenever(nm).createNotificationChannel(any())
        whenever(daoInterface.getChannel(any())).thenReturn(null)
        val helper = PENotificationChannelHelper(context, daoInterface, nm)

        repeat(3) { push(helper, "x", didFetch = true) }

        val lines = lines().filter { it.msg.startsWith("[NOTIFICATION] Could not create the default notification channel") }
        assertEquals(Log.WARN, lines.first().type)
        assertEquals(1, lines.count { it.type == Log.WARN })
        assertTrue(lines.drop(1).all { it.type == Log.DEBUG })
    }
}
