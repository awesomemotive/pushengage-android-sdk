package com.pushengage.pushengage.logging

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEDeviceStateChecksTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // no setprop override
        PELog.resetForTest()
        setDebuggable(true)
        PELog.init(context)
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun setDebuggable(debuggable: Boolean) {
        val info = context.applicationInfo
        info.flags = if (debuggable) info.flags or ApplicationInfo.FLAG_DEBUGGABLE
        else info.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
    }

    /** One catalogued error is three ShadowLog entries; count the headline only. */
    private fun headlines(prefix: String) =
        ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.msg.startsWith(prefix) }

    // ---- PE-3001 / PE-3002 ----

    @Test
    @Config(sdk = [33])
    fun api33_withoutPostNotifications_warnsPE3001() {
        PEDeviceStateChecks.runAtInit(context)
        val lines = headlines("[PE-3001]")
        assertEquals(1, lines.size)
        assertEquals(Log.WARN, lines.single().type)
        // PE-3002 is implied by a missing permission on 33+; only the actionable one prints.
        assertTrue(headlines("[PE-3002]").isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun api33_withoutPostNotifications_debuggableApp_doesNotNotifyTheListener() {
        val codes = mutableListOf<Int>()
        PELog.setErrorListener(FcmConfigErrorListener { code, _ -> codes += code })
        PEDeviceStateChecks.runAtInit(context)
        assertEquals(1, headlines("[PE-3001]").size)
        assertTrue(codes.toString(), codes.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun api33_withPostNotifications_noPE3001() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3001]").isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun api33_releaseApp_printsNoPE3001() {
        PELog.resetForTest()
        setDebuggable(false)
        PELog.init(context)
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3001]").isEmpty())
    }

    @Test
    @Config(sdk = [32])
    fun api32_needsNoRuntimePermission_noPE3001() {
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3001]").isEmpty())
    }

    @Test
    fun notificationsDisabled_logsPE3002AtInfo() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        PEDeviceStateChecks.runAtInit(context)
        val lines = headlines("[PE-3002]")
        assertEquals(1, lines.size)
        assertEquals(Log.INFO, lines.single().type)
    }

    @Test
    fun notificationsEnabled_noDeviceStateLines() {
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-300").isEmpty())
    }

    // ---- PE-3004: FCM delivers to PackageManager.resolveService(MESSAGING_EVENT, package) ----

    private fun addMessagingService(name: String, priority: Int) {
        val intent = Intent(MESSAGING_EVENT).setPackage(context.packageName)
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = context.packageName; this.name = name }
            this.priority = priority
        })
    }

    @Test
    fun onlyPushEngageService_noPE3004() {
        addMessagingService(PE_SERVICE, 0)
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3004]").isEmpty())
    }

    @Test
    fun conflictingMessagingService_withHigherPriority_warnsPE3004() {
        addMessagingService(OTHER_SERVICE, 10)
        addMessagingService(PE_SERVICE, 0)
        PEDeviceStateChecks.runAtInit(context)
        val lines = headlines("[PE-3004]")
        assertEquals(1, lines.size)
        assertEquals(Log.WARN, lines.single().type)
        assertTrue(lines.single().msg, lines.single().msg.contains(OTHER_SERVICE))
    }

    @Test
    fun conflictingMessagingService_withHigherPriority_declaredLater_warnsPE3004() {
        addMessagingService(PE_SERVICE, 0)
        addMessagingService(OTHER_SERVICE, 10)
        PEDeviceStateChecks.runAtInit(context)
        assertEquals(1, headlines("[PE-3004]").size)
    }

    @Test
    fun pushEngageServiceWithHigherPriority_noPE3004() {
        addMessagingService(OTHER_SERVICE, 0)
        addMessagingService(PE_SERVICE, 10)
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3004]").isEmpty())
    }

    @Test
    fun samePriority_otherDeclaredFirst_warnsPE3004() {
        addMessagingService(OTHER_SERVICE, 0)
        addMessagingService(PE_SERVICE, 0)
        PEDeviceStateChecks.runAtInit(context)
        assertEquals(1, headlines("[PE-3004]").size)
    }

    @Test
    fun samePriority_pushEngageDeclaredFirst_noPE3004() {
        addMessagingService(PE_SERVICE, 0)
        addMessagingService(OTHER_SERVICE, 0)
        PEDeviceStateChecks.runAtInit(context)
        assertTrue(headlines("[PE-3004]").isEmpty())
    }

    @Test
    fun runAtInit_twice_reportsEachCodeOnce() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        addMessagingService(OTHER_SERVICE, 10)
        addMessagingService(PE_SERVICE, 0)
        PEDeviceStateChecks.runAtInit(context)
        PEDeviceStateChecks.runAtInit(context)
        assertEquals(1, headlines("[PE-3002]").size)
        assertEquals(1, headlines("[PE-3004]").size)
    }

    // ---- PE-3003 (token-failure path only) ----

    @Test
    fun checkPlayServices_neverThrows_andReportsAtMostOnce() {
        // Robolectric has no Google Play services package; whatever the status, the check
        // must not throw and must not print more than one PE-3003.
        PEDeviceStateChecks.checkPlayServices(context)
        PEDeviceStateChecks.checkPlayServices(context)
        assertTrue(headlines("[PE-3003]").size <= 1)
    }

    private fun withPlayServicesStatus(status: () -> Int, block: () -> Unit) {
        val availability = mock(GoogleApiAvailabilityLight::class.java)
        Mockito.`when`(availability.isGooglePlayServicesAvailable(Mockito.any(Context::class.java)))
            .thenAnswer { status() }
        Mockito.mockStatic(GoogleApiAvailabilityLight::class.java).use { static ->
            static.`when`<GoogleApiAvailabilityLight> { GoogleApiAvailabilityLight.getInstance() }
                .thenReturn(availability)
            block()
        }
    }

    @Test
    fun checkPlayServices_unavailable_reportsPE3003AtError_withStatus() {
        withPlayServicesStatus({ ConnectionResult.SERVICE_MISSING }) {
            PEDeviceStateChecks.checkPlayServices(context)
        }
        val lines = headlines("[PE-3003]")
        assertEquals(1, lines.size)
        assertEquals(Log.ERROR, lines.single().type)
        assertTrue(lines.single().msg, lines.single().msg.contains("status ${ConnectionResult.SERVICE_MISSING}"))
    }

    @Test
    fun checkPlayServices_unavailable_releaseApp_isDebugOnly_andSkipsTheListener() {
        PELog.resetForTest()
        setDebuggable(false)
        PELog.init(context)
        var fired = false
        PELog.setErrorListener(FcmConfigErrorListener { _, _ -> fired = true })
        withPlayServicesStatus({ ConnectionResult.SERVICE_MISSING }) {
            PEDeviceStateChecks.checkPlayServices(context)
        }
        assertTrue(headlines("[PE-3003]").isEmpty())
        assertTrue(!fired)
    }

    @Test
    fun checkPlayServices_available_noPE3003() {
        withPlayServicesStatus({ ConnectionResult.SUCCESS }) {
            PEDeviceStateChecks.checkPlayServices(context)
        }
        assertTrue(headlines("[PE-3003]").isEmpty())
    }

    @Test
    fun checkPlayServices_statusLookupThrows_isSwallowed() {
        withPlayServicesStatus({ throw IllegalStateException("missing gms meta-data") }) {
            PEDeviceStateChecks.checkPlayServices(context)
        }
        assertTrue(headlines("[PE-3003]").isEmpty())
    }

    private companion object {
        const val MESSAGING_EVENT = "com.google.firebase.MESSAGING_EVENT"
        const val PE_SERVICE = "com.pushengage.pushengage.core.PEFirebaseMessagingService"
        const val OTHER_SERVICE = "com.example.OtherFcmService"
    }
}
