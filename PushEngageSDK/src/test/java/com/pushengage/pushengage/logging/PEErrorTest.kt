package com.pushengage.pushengage.logging

import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler
import com.pushengage.pushengage.PEErrorCodes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEErrorTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun setUp() {
        ShadowLog.clear()
        PELog.resetForTest()
        PELog.init(context) // Robolectric's test app is debuggable: catalogue `level` applies.
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun logs() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    /**
     * LogcatSink prints one entry per line, so one integration error is three entries
     * (`[PE-nnnn] …`, `    Fix: …`, `    Docs: …`). Count errors by their first line.
     */
    private fun headlines() = logs().filter { it.msg.startsWith("[PE-") }

    /** A release (non-debuggable) host app: build default WARN, catalogue `releaseLevel`. */
    private fun asReleaseApp() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        assertFalse(PELog.isDebuggableApp)
    }

    private fun listener(into: MutableList<Int>) = FcmConfigErrorListener { code, _ -> into += code }

    // ---- catalogue ----

    @Test
    fun codes_areUnique_andTemplatesHaveNoLeftoverPlaceholders() {
        assertEquals(17, PEError.values().size)
        val codes = PEError.values().map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        PEError.values().forEach { e ->
            val args = Array<Any?>(e.argCount) { "x" }
            val text = e.format(*args)
            assertFalse("$e leaked a %s: $text", text.contains("%s"))
            assertTrue(text.startsWith("[PE-${e.code}] "))
            assertTrue(text.contains("\n    Fix: "))
            assertTrue(text.contains("\n    Docs: ${PEError.DOCS_BASE}#PE-${e.code}"))
            assertEquals(e, PEError.byCode(e.code))
        }
        assertNull(PEError.byCode(9999))
    }

    @Test
    fun everyTemplate_hasExactlyArgCountSlots_andNoOtherFormatSpecifier() {
        PEError.values().forEach { e ->
            assertEquals("$e", e.argCount, Regex("%s").findAll(e.template).count())
            // Any other % would be read as a format specifier.
            assertEquals("$e", e.argCount, e.template.count { it == '%' })
        }
    }

    @Test
    fun messages_useUsSpelling_andTheSharedAppIdLocation() {
        PEError.values().forEach { e ->
            assertFalse("$e", (e.template + e.fix).contains("initialis"))
            if (e.fix.contains("Dashboard →")) assertTrue("$e", e.fix.contains(PEError.APP_ID_LOCATION))
        }
        listOf(PEError.APP_ID_MISSING, PEError.APP_ID_PLACEHOLDER, PEError.APP_ID_UNEXPECTED_FORMAT, PEError.SITE_NOT_FOUND)
            .forEach { assertTrue("$it", it.fix.contains(PEError.APP_ID_LOCATION)) }
        // The example App ID must not be a real site key.
        assertTrue(PEError.APP_ID_UNEXPECTED_FORMAT.template.contains("xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"))
    }

    @Test
    fun existingFcmCodes_keepTheirValues() {
        assertEquals(5001, PEErrorCodes.FCM_SENDER_ID_MISMATCH)
        assertEquals(5002, PEErrorCodes.FCM_PROJECT_ID_MISMATCH)
        assertEquals(5003, PEErrorCodes.FCM_LOCAL_CONFIG_INVALID)
        assertEquals(5004, PEErrorCodes.FCM_CONFIG_BOTH_MISMATCH)
        assertEquals(PEErrorCodes.FCM_SENDER_ID_MISMATCH, PEError.FCM_SENDER_ID_MISMATCH.code)
        assertEquals(PEErrorCodes.FCM_PROJECT_ID_MISMATCH, PEError.FCM_PROJECT_ID_MISMATCH.code)
        assertEquals(PEErrorCodes.FCM_LOCAL_CONFIG_INVALID, PEError.FCM_LOCAL_CONFIG_INVALID.code)
        assertEquals(PEErrorCodes.FCM_CONFIG_BOTH_MISMATCH, PEError.FCM_CONFIG_BOTH_MISMATCH.code)
        assertEquals(PEErrorCodes.SITE_NOT_FOUND, PEError.SITE_NOT_FOUND.code)
        assertEquals(3001, PEErrorCodes.PERMISSION_NOT_GRANTED)
        assertEquals(3004, PEErrorCodes.CONFLICTING_MESSAGING_SERVICE)
    }

    @Test
    fun fcmMismatchMessages_carryTheStructuredValues() {
        assertEquals(
            "[PE-5001] FCM Sender ID mismatch: google-services.json has \"111\" but the PushEngage dashboard has \"222\". Push notifications will not be delivered.",
            PEError.FCM_SENDER_ID_MISMATCH.format("111", "222").lines()[0])
        assertTrue(PEError.FCM_CONFIG_BOTH_MISMATCH.format("1", "p1", "2", "p2").lines()[0]
            .contains("has sender \"1\" / project \"p1\" but the PushEngage dashboard has sender \"2\" / project \"p2\"."))
        assertEquals(
            "[PE-5003] Firebase Installations rejected this app's configuration (BAD_CONFIG); FCM cannot issue a token.",
            PEError.FCM_LOCAL_CONFIG_INVALID.format().lines()[0])
    }

    // ---- A. release-aware levels ----

    @Test
    fun releaseLevel_differsOnlyForDeviceStatesTheDeveloperCannotFixInRelease() {
        val differing = PEError.values().filter { it.releaseLevel != it.level }
        assertEquals(setOf(PEError.PERMISSION_NOT_GRANTED, PEError.NOTIFICATIONS_DISABLED, PEError.PLAY_SERVICES_UNAVAILABLE), differing.toSet())
        assertEquals(PELogLevel.WARN, PEError.PERMISSION_NOT_GRANTED.level)
        assertEquals(PELogLevel.ERROR, PEError.PLAY_SERVICES_UNAVAILABLE.level)
        assertEquals(PELogLevel.INFO, PEError.NOTIFICATIONS_DISABLED.level)
        differing.forEach { assertEquals("$it", PELogLevel.DEBUG, it.releaseLevel) }
    }

    @Test
    fun debuggableApp_printsDeviceStateErrorsAtTheirLevel() {
        assertTrue(PELog.isDebuggableApp)
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        PELog.integrationError(PEError.PLAY_SERVICES_UNAVAILABLE, 9)
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        assertEquals(listOf(Log.WARN, Log.ERROR, Log.INFO), headlines().map { it.type })
    }

    @Test
    fun releaseApp_hidesDeviceStateErrors_butStillPrintsConfigurationErrors() {
        asReleaseApp()
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        PELog.integrationError(PEError.PLAY_SERVICES_UNAVAILABLE, 9)
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        PELog.integrationError(PEError.APP_ID_MISSING)
        assertEquals(listOf("[PE-1001] App ID is missing or blank."), headlines().map { it.msg })
    }

    @Test
    fun releaseApp_withExplicitDebugLevel_printsDeviceStateErrorsAtDebug() {
        asReleaseApp()
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        assertEquals(listOf(Log.DEBUG), headlines().map { it.type })
    }

    @Test
    fun releaseApp_releaseDowngradedError_isNotDeliveredNorReplayed() {
        asReleaseApp()
        val live = mutableListOf<Int>()
        PELog.setErrorListener(listener(live))
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        PELog.integrationError(PEError.PLAY_SERVICES_UNAVAILABLE, 9)
        assertTrue(live.isEmpty())
        assertTrue(headlines().isEmpty())

        val late = mutableListOf<Int>()
        PELog.setErrorListener(listener(late))
        assertTrue(late.isEmpty())
    }

    @Test
    fun releaseApp_configurationError_isStillDelivered_evenWhenHidden() {
        asReleaseApp()
        PELog.setLevel(PELogLevel.NONE)
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        PELog.integrationError(PEError.APP_ID_MISSING)
        assertEquals(listOf(1001), seen)
    }

    @Test
    fun debuggableApp_releaseDowngradedError_isDeliveredAndReplayed() {
        assertTrue(PELog.isDebuggableApp)
        val live = mutableListOf<Int>()
        PELog.setErrorListener(listener(live))
        PELog.integrationError(PEError.PLAY_SERVICES_UNAVAILABLE, 9)
        assertEquals(listOf(3003), live)

        val late = mutableListOf<Int>()
        PELog.setErrorListener(listener(late))
        assertEquals(listOf(3003), late)
    }

    @Test
    fun debuggableApp_permissionNotGranted_printsAtWarn_butNeverReachesTheListener() {
        // A device state: wrappers forward the listener to Dart/JS, which would hear it on
        // every launch until the user grants the permission.
        assertTrue(PELog.isDebuggableApp)
        val live = mutableListOf<Int>()
        PELog.setErrorListener(listener(live))
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        assertTrue(live.isEmpty())
        assertEquals(listOf(Log.WARN), headlines().map { it.type })
        val late = mutableListOf<Int>()
        PELog.setErrorListener(listener(late))
        assertTrue(late.isEmpty())
    }

    @Test
    fun conflictingMessagingService_fixShowsTheManifestRemoval() {
        val fix = PEError.CONFLICTING_MESSAGING_SERVICE.fix
        assertTrue(fix, fix.contains("""<service android:name="…" tools:node="remove"/>"""))
        assertTrue(fix, fix.endsWith("or disable it, so FCM delivers to PushEngage."))
    }

    @Test
    fun reachesListener_matchesTheCatalogueFlags() {
        PEError.values().forEach { e ->
            assertEquals("$e", e.notifiesListener, e.reachesListener(true))
            assertEquals("$e", e.notifiesListener && e.releaseLevel == e.level, e.reachesListener(false))
        }
        assertFalse(PEError.PERMISSION_NOT_GRANTED.reachesListener(false))
        assertTrue(PEError.APP_ID_MISSING.reachesListener(false))
    }

    // ---- G. hidden errors ----

    @Test
    fun hiddenError_reachesNeitherLogcatNorTheHandler() {
        asReleaseApp()
        val handled = mutableListOf<String>()
        PELog.setHandler(PushEngageLogHandler { _, _, message, _ -> handled += message })
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        assertTrue(logs().isEmpty())
        assertTrue(handled.isEmpty())
    }

    @Test
    fun hiddenError_doesNotClaimItsKey_soRaisingTheLevelLaterShowsIt() {
        asReleaseApp() // PE-3001 is DEBUG here and never reaches the listener
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        assertTrue(headlines().isEmpty())
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.integrationError(PEError.PERMISSION_NOT_GRANTED)
        assertEquals(1, headlines().count { it.msg.startsWith("[PE-3001]") })
    }

    @Test
    fun integrationError_whenLevelNone_stillFiresListener_butPrintsNothing() {
        PELog.setLevel(PELogLevel.NONE)
        var fired = false
        PELog.setErrorListener(FcmConfigErrorListener { _, _ -> fired = true })
        PELog.integrationError(PEError.APP_ID_MISSING)
        assertTrue(fired)
        assertTrue(logs().isEmpty())
    }

    // ---- B. listener filtering ----

    @Test
    fun notifiesListener_isFalseOnlyForDeviceAndNetworkStates() {
        assertEquals(
            setOf(PEError.SERVER_UNREACHABLE, PEError.PERMISSION_NOT_GRANTED, PEError.NOTIFICATIONS_DISABLED),
            PEError.values().filter { !it.notifiesListener }.toSet())
    }

    @Test
    fun transientStates_areLogged_butNotDeliveredToTheListener() {
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "sync/android", 4, "sync/android")
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        PELog.integrationError(PEError.APP_ID_MISSING)
        assertEquals(listOf(1001), seen)
        assertEquals(listOf("[PE-2004]", "[PE-3002]", "[PE-1001]"), headlines().map { it.msg.substring(0, 9) })
    }

    @Test
    fun transientStates_areNotDelivered_evenAtLevelNone() {
        PELog.setLevel(PELogLevel.NONE)
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        PELog.integrationErrorKeyed(PEError.SERVER_UNREACHABLE, "subscriber/add", 4, "timeout")
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        assertTrue(seen.isEmpty())
    }

    // ---- D. dedup ----

    @Test
    fun integrationError_printsAtCatalogueLevel_withoutOptIn() {
        PELog.setLevel(null) // build default DEBUG here; ERROR prints at any level.
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "DOMAIN", "DOMAIN", 404)
        val entries = logs()
        assertEquals(3, entries.size)
        entries.forEach { assertEquals(Log.ERROR, it.type) }
        assertTrue(entries[0].msg.startsWith("[PE-2001] App ID \"DOMAIN\" was not found on PushEngage (HTTP 404)."))
        assertTrue(entries[1].msg.startsWith("    Fix: "))
        assertEquals("    Docs: ${PEError.DOCS_BASE}#PE-2001", entries[2].msg)
    }

    @Test
    fun integrationError_atReleaseDefault_stillPrintsWarnAndError() {
        PELog.resetForTest() // build default WARN, as in a release build
        PELog.integrationError(PEError.CALLED_BEFORE_BUILD, "getSubscriberId")
        PELog.integrationError(PEError.APP_ID_MISSING)
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED) // DEBUG in release: not printed
        assertEquals(listOf(Log.WARN, Log.ERROR), headlines().map { it.type })
    }

    @Test
    fun keyedError_isDedupedPerCodeAndKey_notPerArgs_untilReset() {
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "DOMAIN", "DOMAIN", 404)
        // Same key, different args (a retry that got a different status): suppressed.
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "DOMAIN", "DOMAIN", 410)
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "OTHER", "OTHER", 404)
        // Same key, other code: printed.
        PELog.integrationErrorKeyed(PEError.SYNC_REJECTED, "DOMAIN", "DOMAIN", 400, "bad")
        assertEquals(3, headlines().size)
        assertEquals(9, logs().size)
        PELog.resetDedup()
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "DOMAIN", "DOMAIN", 404)
        assertEquals(4, headlines().size)
    }

    @Test
    fun unkeyedError_printsOncePerCode_whateverTheArgs() {
        PELog.integrationError(PEError.FCM_SENDER_ID_MISMATCH, "1", "2")
        PELog.integrationError(PEError.FCM_SENDER_ID_MISMATCH, "1", "3")
        PELog.integrationErrorKeyed(PEError.FCM_SENDER_ID_MISMATCH, null, "4", "5")
        assertEquals(1, headlines().size)
        assertTrue(headlines()[0].msg.contains("has \"1\" but the PushEngage dashboard has \"2\""))
    }

    @Test
    fun dedupSet_isCapped_newKeysAreDropped_withOneDebugLine() {
        PELog.setLevel(PELogLevel.VERBOSE)
        repeat(PELog.MAX_DEDUP_KEYS) { PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "m$it", "m$it") }
        assertEquals(PELog.MAX_DEDUP_KEYS, headlines().size)
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        seen.clear() // drop the replay
        PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "overflow1", "overflow1")
        PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "overflow2", "overflow2")
        assertEquals(PELog.MAX_DEDUP_KEYS, headlines().size)
        assertTrue(seen.isEmpty())
        val capLines = logs().filter { it.msg.contains("dedup is full") }
        assertEquals(1, capLines.size)
        assertEquals(Log.DEBUG, capLines[0].type)
        // An already-seen key is still suppressed, not re-reported.
        PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "m0", "m0")
        assertEquals(PELog.MAX_DEDUP_KEYS, headlines().size)
        // resetDedup frees the set.
        PELog.resetDedup()
        PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "overflow1", "overflow1")
        assertEquals(PELog.MAX_DEDUP_KEYS + 1, headlines().size)
    }

    @Test
    fun javaCallers_resolveTheUnkeyedAndKeyedFormsAsWritten() {
        val seen = mutableListOf<String>()
        PELog.setErrorListener(FcmConfigErrorListener { _, m -> seen += m.lines()[0] })
        PELogJavaCallers.placeholder("YOUR_APP_ID")
        PELogJavaCallers.siteNotFound("DOMAIN", 404)
        PELogJavaCallers.siteNotFound("DOMAIN", 410) // same key: suppressed
        PELogJavaCallers.appIdMissing()
        assertEquals(
            listOf(
                "[PE-1002] App ID \"YOUR_APP_ID\" looks like a placeholder.",
                "[PE-2001] App ID \"DOMAIN\" was not found on PushEngage (HTTP 404).",
                "[PE-1001] App ID is missing or blank.",
            ),
            seen)
    }

    // ---- E. argument sanitising ----

    @Test
    fun multiLineHtmlBody_isFlattened_toAThreeLineMessage() {
        val html = buildString {
            append("<!DOCTYPE html>\n<html>\n<head><title>Attention Required!</title></head>\n<body>\n")
            while (length < 5 * 1024) append("  <div class=\"cf-error\">\r\n\tSorry, you have been blocked\n  </div>\n")
            append("</body>\n</html>\n")
        }
        val seen = mutableListOf<String>()
        PELog.setErrorListener(FcmConfigErrorListener { _, m -> seen += m })
        PELog.integrationErrorKeyed(PEError.SYNC_REJECTED, "DOMAIN", "DOMAIN", 403, html)
        val message = seen.single()
        assertEquals(3, message.lines().size)
        assertTrue(message, message.lines()[0].startsWith("[PE-2005]"))
        assertTrue(message.lines()[0].endsWith("…"))
        assertEquals(3, logs().size)
    }

    @Test
    fun sanitizeArg_collapsesWhitespace_trims_andCapsAt200() {
        assertEquals("a b c", PEError.sanitizeArg("  a\n\n b\t\r\nc  "))
        assertEquals("null", PEError.sanitizeArg(null))
        assertEquals("404", PEError.sanitizeArg(404))
        val capped = PEError.sanitizeArg("x".repeat(500))
        assertEquals(PEError.MAX_ARG_LENGTH + 1, capped.length)
        assertTrue(capped.endsWith("…"))
        assertEquals("y".repeat(200), PEError.sanitizeArg("y".repeat(200)))
    }

    @Test
    fun anArgumentWhoseToStringThrows_rendersAsItsClassName() {
        val bad = object : Any() { override fun toString(): String = throw IllegalStateException("boom") }
        PELog.integrationError(PEError.CALLED_BEFORE_BUILD, bad)
        val line = headlines().single().msg
        assertTrue(line, line.startsWith("[PE-1003] PushEngage.<"))
        assertFalse(line.contains("boom"))
    }

    @Test
    fun integrationError_onAWrongArgumentCount_degradesGracefully() {
        // Too few: the missing values render as "?"; the error is still printed and delivered once.
        val seen = mutableListOf<String>()
        PELog.setErrorListener(FcmConfigErrorListener { _, m -> seen += m })
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "k") // template needs two args
        assertEquals(listOf("[PE-2001] App ID \"?\" was not found on PushEngage (HTTP ?)."), headlines().map { it.msg })
        assertEquals(1, seen.size)
        assertEquals(headlines()[0].msg, seen[0].lines()[0])
        // Too many: the extras are ignored.
        PELog.integrationError(PEError.APP_ID_MISSING, "unexpected", 1)
        assertEquals("[PE-1001] App ID is missing or blank.", headlines()[1].msg)
        assertEquals(2, seen.size)
    }

    // ---- redaction, sinks, listener ----

    @Test
    fun integrationError_redactsTheFormattedText() {
        PELog.setLevel(PELogLevel.VERBOSE)
        val seen = mutableListOf<String>()
        PELog.setErrorListener(FcmConfigErrorListener { _, message -> seen += message })
        PELog.integrationErrorKeyed(PEError.SUBSCRIBER_REJECTED, "DOMAIN", 400, "email dev@example.com is invalid")
        val printed = logs().joinToString("\n") { it.msg }
        assertFalse(printed, printed.contains("dev@example.com"))
        assertTrue(printed, printed.contains("<email>"))
        assertEquals(1, seen.size)
        assertFalse(seen[0].contains("dev@example.com"))
        // The listener gets exactly what logcat printed.
        assertEquals(printed, seen[0])
    }

    @Test
    fun integrationError_goesToTheHostHandler() {
        val handled = mutableListOf<String>()
        PELog.setHandler(PushEngageLogHandler { _, _, message, _ -> handled += message })
        PELog.integrationError(PEError.APP_ID_MISSING)
        assertEquals(1, handled.size)
        assertTrue(handled[0].startsWith("[PE-1001] "))
    }

    @Test
    fun integrationError_firesFcmConfigErrorListener_forEveryCode() {
        val seen = mutableListOf<Pair<Int, String>>()
        PELog.setErrorListener(FcmConfigErrorListener { code, message -> seen += code to message })
        PELog.integrationError(PEError.APP_ID_MISSING)
        PELog.integrationError(PEError.FCM_LOCAL_CONFIG_INVALID)
        assertEquals(listOf(1001, 5003), seen.map { it.first })
        assertTrue(seen[0].second.contains("Fix: "))
        assertTrue(seen[1].second.startsWith("[PE-5003] Firebase Installations rejected this app's configuration (BAD_CONFIG)"))
    }

    @Test
    fun errorListener_ignoresOrdinaryLines_andIsReplacedNotStacked() {
        PELog.setLevel(PELogLevel.VERBOSE)
        val first = mutableListOf<Int>()
        val second = mutableListOf<Int>()
        PELog.setErrorListener(listener(first))
        PELog.e(PESubsystem.SYNC, "ordinary error line")
        PELog.setErrorListener(listener(second))
        PELog.integrationError(PEError.APP_ID_MISSING)
        PELog.setErrorListener(null)
        PELog.integrationError(PEError.APP_ID_PLACEHOLDER, "YOUR_APP_ID")
        assertTrue(first.isEmpty())
        assertEquals(listOf(1001), second)
    }

    @Test
    fun integrationError_neverThrows_whenTheListenerThrows() {
        PELog.setErrorListener(FcmConfigErrorListener { _, _ -> throw IllegalStateException("host bug") })
        PELog.integrationError(PEError.APP_ID_MISSING)
        PELog.setLevel(PELogLevel.NONE)
        PELog.integrationError(PEError.APP_ID_PLACEHOLDER, "DOMAIN")
        assertEquals(1, headlines().size)
    }

    // ---- F. late listener replay ----

    @Test
    fun lateListener_receivesErrorsEmittedBeforeItWasSet_once() {
        PELog.integrationError(PEError.APP_ID_MISSING)
        val first = mutableListOf<Int>()
        PELog.setErrorListener(listener(first))
        assertEquals(listOf(1001), first)
        // Later errors arrive live; the earlier one is not delivered again.
        PELog.integrationError(PEError.APP_ID_PLACEHOLDER, "DOMAIN")
        assertEquals(listOf(1001, 1002), first)

        val second = mutableListOf<Int>()
        PELog.setErrorListener(listener(second))
        assertEquals(listOf(1001, 1002), second)
        assertEquals(listOf(1001, 1002), first)
    }

    @Test
    fun replay_skipsTransientStates_keepsTheLast32_andSurvivesAThrowingListener() {
        PELog.integrationError(PEError.NOTIFICATIONS_DISABLED)
        repeat(PELog.MAX_REPLAY + 8) { PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "m$it", "m$it") }
        PELog.setErrorListener(FcmConfigErrorListener { _, _ -> throw IllegalStateException("host bug") })
        val seen = mutableListOf<String>()
        PELog.setErrorListener(FcmConfigErrorListener { _, m -> seen += m.lines()[0] })
        assertEquals(PELog.MAX_REPLAY, seen.size)
        assertTrue(seen.first(), seen.first().contains("PushEngage.m8()"))
        assertTrue(seen.last(), seen.last().contains("PushEngage.m39()"))
    }

    @Test
    fun replay_isDroppedWhenTheAppIdChanges() {
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, "OLD", "OLD", 404)
        PELog.resetDedup()
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        assertTrue(seen.isEmpty())
    }

    // ---- null tolerance ----

    @Test
    fun integrationError_withANullError_isIgnored() {
        val seen = mutableListOf<Int>()
        PELog.setErrorListener(listener(seen))
        PELog.integrationError(null)
        PELog.integrationErrorKeyed(null, "key", "arg")
        assertTrue(seen.isEmpty())
        assertTrue(logs().isEmpty())
    }

    // ---- concurrency ----

    @Test
    fun errorsRaisedWhileTheListenerIsSet_areEachDeliveredExactlyOnce() {
        // Every error fits in the replay window, so whether it is raised before or after
        // the listener is set, it must arrive exactly once.
        val n = PELog.MAX_REPLAY
        repeat(200) { round ->
            PELog.resetForTest()
            PELog.init(context)
            PELog.setLevel(PELogLevel.NONE) // the listener still fires; skips logcat work
            val seen = ConcurrentLinkedQueue<String>()
            val start = CountDownLatch(1)
            val emitter = Thread {
                start.await()
                repeat(n) { PELog.integrationErrorKeyed(PEError.CALLED_BEFORE_BUILD, "m$it", "m$it") }
            }
            val setter = Thread {
                start.await()
                PELog.setErrorListener(FcmConfigErrorListener { _, m -> seen += m.lines()[0] })
            }
            emitter.start(); setter.start()
            start.countDown()
            emitter.join(5_000); setter.join(5_000)
            assertEquals("round $round: $seen", n, seen.size)
            assertEquals("round $round: duplicates in $seen", n, seen.toSet().size)
        }
    }
}
