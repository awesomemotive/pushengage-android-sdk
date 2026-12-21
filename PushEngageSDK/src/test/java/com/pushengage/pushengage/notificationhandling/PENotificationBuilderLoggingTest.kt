package com.pushengage.pushengage.notificationhandling

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import com.pushengage.pushengage.model.payload.FCMPayloadModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Malformed action buttons arrive per push and the host developer cannot fix the payload:
 * WARN once per process (the buttons are visibly missing), DEBUG for every later push.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PENotificationBuilderLoggingTest {

    private lateinit var context: Context
    private lateinit var builder: PENotificationBuilder

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        builder = PENotificationBuilder(context, Gson(), PEPrefs(context), mock(PENotificationImageLoaderType::class.java))
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO)
        PELog.resetForTest()
        PELog.setLevel(PELogLevel.DEBUG)
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    @Test
    fun malformedActionButtons_warnOnce_thenDebug_andKeepTheButtonsBeforeTheBadOne() {
        // The second element is not an object: the first button is added, the rest skipped.
        val payload = FCMPayloadModel(title = "T", body = "B", notificationId = 1, actionButtons = """[{"l":"Shop","u":"https://example.com"},"oops"]""")

        val first = builder.createNotificationBuilder(payload, null).build()
        builder.createNotificationBuilder(payload, null)

        assertEquals(1, first.actions.size)
        val lines = ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.msg.contains("action buttons are malformed") }
        assertEquals(listOf(Log.WARN, Log.DEBUG), lines.map { it.type })
        assertEquals("[NOTIFICATION] The push payload's action buttons are malformed; the remaining buttons are skipped", lines[0].msg)
    }
}
