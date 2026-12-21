package com.pushengage.pushengage

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngageLoggingApiTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
        PELog.resetForTest()
        PushEngageTestSupport.resetSingleton()
    }

    @After
    fun tearDown() {
        PushEngage.setFcmConfigErrorListener(null)
        PushEngage.setLogHandler(null)
        PELog.resetForTest()
        PushEngageTestSupport.resetSingleton()
    }

    @Test
    fun setLogLevel_setsTheEffectiveLevel() {
        PushEngage.setLogLevel(PELogLevel.VERBOSE)
        assertEquals(PELogLevel.VERBOSE, PELog.level())
    }

    @Test
    fun enableLoggingTrue_meansDebug_andFalseReturnsToDefault() {
        PushEngage.enableLogging(true)
        assertEquals(PELogLevel.DEBUG, PELog.level())
        PushEngage.enableLogging(false)
        // No build()/PELog.init in this test, so the build default is resetForTest()'s WARN.
        // (Robolectric's test app is debuggable: after init the default would be DEBUG.)
        assertEquals(PELogLevel.WARN, PELog.level())
    }

    @Test
    fun setLogHandler_receivesSdkLines() {
        val seen = mutableListOf<String>()
        PushEngage.setLogHandler(PushEngageLogHandler { _, _, m, _ -> seen += m })
        PushEngage.setLogLevel(PELogLevel.DEBUG)
        PushEngage.Builder().addContext(context).setAppId("3ca8257d-1f40-41e0-88bc-ea28dc6495ef").build()
        assertTrue(seen.isNotEmpty())
    }

    @Test
    fun fcmConfigErrorListener_receivesNonFcmCodes() {
        var code = -1
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> code = c })
        PushEngage.Builder().addContext(context).setAppId("").build()
        assertEquals(PEErrorCodes.APP_ID_MISSING, code)
    }

    @Test
    fun missingAppId_printsErrorWithoutOptIn() {
        PushEngage.Builder().addContext(context).setAppId(null).build()
        val line = ShadowLog.getLogs().first { it.tag == PELog.TAG && it.type == Log.ERROR }
        assertTrue(line.msg, line.msg.startsWith("[PE-1001] App ID is missing or blank."))
    }

    @Test
    fun logHandler_calledForTheInitLine_seesAnInitializedSdk() {
        PEPrefs(context).hash = "preexisting_hash"
        // As in an app: androidx.startup initializes WorkManager (Robolectric does not), so no
        // other component's "not initialized" line is in the report.
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val installed = mutableListOf<Boolean>()
        PushEngage.setLogHandler(PushEngageLogHandler { _, _, m, _ ->
            if (m.startsWith("[INIT] PushEngage ")) installed += PushEngageTestSupport.getStaticField("instance") != null
        })
        PushEngage.setLogLevel(PELogLevel.DEBUG)
        PushEngage.Builder().addContext(context).setAppId("3ca8257d-1f40-41e0-88bc-ea28dc6495ef").build()
        assertEquals(listOf(true), installed)
    }
}
