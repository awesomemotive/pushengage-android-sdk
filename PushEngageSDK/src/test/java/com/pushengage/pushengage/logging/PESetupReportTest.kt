package com.pushengage.pushengage.logging

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PESetupReportTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appId = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"

    @Before
    fun setUp() {
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // no setprop override
        PELog.resetForTest()
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun reportLines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.msg.contains("Setup check") }

    /** Logcat gets one entry per row: the header's rows follow it. */
    private fun printedRows() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg }
        .dropWhile { !it.contains("Setup check") }.drop(1).takeWhile { it.startsWith("  ") }


    @Test
    fun render_marksEachCheck() {
        val prefs = PEPrefs(context).apply { siteKey = appId; deviceToken = "t"; hash = "" }
        val text = PESetupReport.render(context, prefs)
        assertTrue(text, text.contains("✔ App ID — $appId"))
        assertTrue(text, text.contains("✔ FCM token"))
        assertTrue(text, text.contains("✔ Notifications enabled"))
        assertTrue(text, text.contains("✘ Subscribed"))
    }

    @Test
    fun render_siteStatusBeforeAnySuccessfulSync_isNeutral_notAFailure() {
        val text = PESetupReport.render(context, PEPrefs(context).apply { siteKey = appId })
        assertTrue(text, text.contains("  • Site status — not known yet (no successful sync)"))
        assertFalse(text, text.contains("Site active"))
    }

    @Test
    fun render_inactiveSite_isAFailure() {
        val text = PESetupReport.render(context, PEPrefs(context).apply { siteKey = appId; siteStatus = "inactive" })
        assertTrue(text, text.contains("✘ Site status — inactive"))
    }

    @Test
    fun render_activeSubscribedSite_isAllTicks_exceptFirebaseInTests() {
        val prefs = PEPrefs(context).apply {
            siteKey = appId; deviceToken = "t"; hash = "h"; siteStatus = PEConstants.ACTIVE
        }
        val text = PESetupReport.render(context, prefs)
        assertTrue(text, text.contains("✔ Site status — active"))
        assertTrue(text, text.contains("✔ Subscribed"))
        assertFalse(text, text.contains("Sync"))
    }

    @Test
    fun render_subscribed_isFalse_afterUnsubscribe_evenWithAStoredHash() {
        val prefs = PEPrefs(context).apply { siteKey = appId; hash = "h"; setIsManuallyUnsubscribed(true) }
        val text = PESetupReport.render(context, prefs)
        assertTrue(text, text.contains("✘ Subscribed — unsubscribed by the app"))
    }

    @Test
    fun render_subscribed_isFalse_whenTheServerDeletedTheSubscriber() {
        val prefs = PEPrefs(context).apply { siteKey = appId; hash = "h"; setIsSubscriberDeleted(true) }
        val text = PESetupReport.render(context, prefs)
        assertTrue(text, text.contains("✘ Subscribed — deleted on the server (notifications off or site inactive)"))
    }

    @Test
    fun render_flagsAMissingOrPlaceholderAppId() {
        assertTrue(PESetupReport.render(context, PEPrefs(context)).contains("✘ App ID — missing"))
        val placeholder = PEPrefs(context).apply { siteKey = "YOUR_APP_ID" }
        assertTrue(PESetupReport.render(context, placeholder).contains("✘ App ID — \"YOUR_APP_ID\" looks like a placeholder"))
    }

    @Test
    fun render_placeholderRejectedByBuildInThisProcess_saysSo_notMissing() {
        com.pushengage.pushengage.helper.PEAppId.recordBuildVerdict("YOUR_APP_ID")
        try {
            val text = PESetupReport.render(context, PEPrefs(context))
            assertTrue(text, text.contains("  ✘ App ID — placeholder \"YOUR_APP_ID\" rejected (PE-1002)"))
            assertFalse(text, text.contains("App ID — missing"))
            // A stored App ID is what sync uses, whatever build() rejected.
            assertTrue(PESetupReport.render(context, PEPrefs(context).apply { siteKey = appId }).contains("✔ App ID — $appId"))
        } finally {
            com.pushengage.pushengage.helper.PEAppId.recordBuildVerdict(null)
        }
        assertTrue(PESetupReport.render(context, PEPrefs(context).apply { siteKey = "" }).contains("✘ App ID — missing"))
    }

    @Test
    fun render_neverContainsTheTokenOrTheSubscriberHash() {
        val token = "fcm-token-" + "x".repeat(140)
        val hash = "a".repeat(40)
        val prefs = PEPrefs(context).apply { siteKey = appId; deviceToken = token; this.hash = hash }
        val text = PESetupReport.render(context, prefs, PESyncOutcome.ok())
        assertFalse(text.contains(token))
        assertFalse(text.contains(hash))
    }

    @Test
    fun render_withoutAnOutcome_hasNoSyncRow() {
        val text = PESetupReport.render(context, PEPrefs(context).apply { siteKey = appId })
        assertFalse(text, text.contains("Sync"))
    }

    @Test
    fun render_syncRow_showsTheOutcomeWithItsMarker() {
        val prefs = PEPrefs(context).apply { siteKey = appId }
        fun row(outcome: PESyncOutcome) =
            PESetupReport.render(context, prefs, outcome).lines().single { it.contains("Sync —") }.trim()
        assertEquals("✔ Sync — ok", row(PESyncOutcome.ok()))
        assertEquals("✔ Sync — not needed: already registered", row(PESyncOutcome.notNeeded()))
        assertEquals("✘ Sync — failed: HTTP 503, retrying", row(PESyncOutcome.httpFailed("HTTP 503", true)))
        assertEquals("✘ Sync — failed: network error, retrying", row(PESyncOutcome.networkError(true)))
        assertEquals("✘ Sync — failed: network error, retries used up", row(PESyncOutcome.networkError(false)))
        assertEquals("✘ Sync — no network, retrying", row(PESyncOutcome.noNetwork(true)))
        assertEquals("✘ Sync — rejected: HTTP 404 (App ID not found)", row(PESyncOutcome.rejected(404)))
        assertEquals("✘ Sync — rejected: HTTP 400", row(PESyncOutcome.rejected(400)))
        assertEquals("✘ Sync — skipped: no App ID", row(PESyncOutcome.skipped("no App ID")))
        assertEquals("• Sync — not attempted: notifications permission not granted",
            row(PESyncOutcome.notAttempted("notifications permission not granted")))
        assertEquals("• Sync — no result yet", row(PESyncOutcome.pending()))
    }

    @Test
    fun render_notificationsOff_isFlagged() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)
        assertTrue(PESetupReport.render(context, PEPrefs(context)).contains("✘ Notifications enabled"))
    }

    @Test
    @Config(sdk = [33])
    fun render_api33WithoutPermission_namesThePermission() {
        val text = PESetupReport.render(context, PEPrefs(context))
        assertTrue(text, text.contains("✘ Notifications enabled — POST_NOTIFICATIONS not granted"))
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(PESetupReport.render(context, PEPrefs(context)).contains("✔ Notifications enabled"))
    }

    @Test
    fun logOnce_printsAtDebug_onlyOnce() {
        PELog.init(context); PELog.setLevel(PELogLevel.DEBUG)
        val prefs = PEPrefs(context)
        PESetupReport.logOnce(context, prefs, PESyncOutcome.ok()); PESetupReport.logOnce(context, prefs, PESyncOutcome.ok())
        val lines = reportLines()
        assertEquals(1, lines.size)
        assertEquals(Log.DEBUG, lines.single().type)
        assertTrue(printedRows().toString(), "  ✔ Sync — ok" in printedRows())
    }

    @Test
    fun logOnce_withoutAnOutcome_stillRendersTheSyncRow() {
        PELog.setLevel(PELogLevel.DEBUG)
        PESetupReport.logOnce(context, PEPrefs(context), null)
        assertEquals(1, reportLines().size)
        assertTrue(printedRows().toString(), "  • Sync — no result yet" in printedRows())
    }

    @Test
    fun logOnce_whenDebugIsOff_printsNothing_andDoesNotUseUpTheReport() {
        PELog.setLevel(PELogLevel.WARN) // a release build's default
        val prefs = PEPrefs(context)
        PESetupReport.logOnce(context, prefs)
        assertTrue(reportLines().isEmpty())
        // Raising the level later in the same process (setLogLevel, setprop) still gets it.
        PELog.setLevel(PELogLevel.DEBUG)
        PESetupReport.logOnce(context, prefs)
        assertEquals(1, reportLines().size)
    }

    @Test
    fun logOnce_printsAgainAfterPELogResetForTest() {
        PELog.setLevel(PELogLevel.DEBUG)
        PESetupReport.logOnce(context, PEPrefs(context))
        PELog.resetForTest()
        PELog.setLevel(PELogLevel.DEBUG)
        PESetupReport.logOnce(context, PEPrefs(context))
        assertEquals(2, reportLines().size)
    }

    @Test
    fun logOnce_afterANotAttemptedReport_printsOnceMore_forTheFirstRealOutcome() {
        // QA #64: at build() the checklist can only say "not attempted" (permission not
        // granted yet); the registration that follows the user's "Allow" prints it again.
        PELog.setLevel(PELogLevel.DEBUG)
        val prefs = PEPrefs(context)
        PESetupReport.logOnce(context, prefs, PESyncOutcome.notAttempted("notifications permission not granted"))
        assertEquals(1, reportLines().size)
        // Still nothing known (the build() fallback), or another "not attempted": no reprint.
        PESetupReport.logOnce(context, prefs, null)
        PESetupReport.logOnce(context, prefs, PESyncOutcome.pending())
        PESetupReport.logOnce(context, prefs, PESyncOutcome.notAttempted("no FCM token"))
        assertEquals(1, reportLines().size)

        PESetupReport.logOnce(context, prefs, PESyncOutcome.ok())
        assertEquals("the first real outcome prints once more", 2, reportLines().size)
        val msgs = ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg }
        val secondHeader = msgs.indices.filter { msgs[it].contains("Setup check") }[1]
        val secondRows = msgs.drop(secondHeader + 1).takeWhile { it.startsWith("  ") }
        assertTrue(secondRows.toString(), "  ✔ Sync — ok" in secondRows)

        PESetupReport.logOnce(context, prefs, PESyncOutcome.httpFailed("HTTP 503", true))
        PESetupReport.logOnce(context, prefs, PESyncOutcome.ok())
        assertEquals("then once per launch again", 2, reportLines().size)
    }

    @Test
    fun logOnce_afterARealOutcome_aLaterOutcomeDoesNotPrint() {
        PELog.setLevel(PELogLevel.DEBUG)
        val prefs = PEPrefs(context)
        PESetupReport.logOnce(context, prefs, PESyncOutcome.rejected(404))
        PESetupReport.logOnce(context, prefs, PESyncOutcome.ok())
        PESetupReport.logOnce(context, prefs, PESyncOutcome.notAttempted("unsubscribed by the app"))
        assertEquals(1, reportLines().size)
    }

    @Test
    fun logOnce_neverThrows_onAContextThatFails() {
        PELog.setLevel(PELogLevel.DEBUG)
        val broken = object : android.content.ContextWrapper(context) {
            override fun getSystemService(name: String): Any? = throw IllegalStateException("boom")
            override fun getApplicationContext(): Context = this
        }
        PESetupReport.logOnce(broken, PEPrefs(context))
    }
}
