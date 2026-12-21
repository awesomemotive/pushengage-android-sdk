package com.pushengage.pushengage.logging

import okhttp3.logging.HttpLoggingInterceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEHttpLoggerTest {

    private val token = "cBKzP4CoSpqxZHD5aDZlGv:APA91bHMWdjoIJOwWWUWn5nH4ys6nk-zMoppltS9Kim79fuZpxw84Bdan6v4Wam-3iNqnZMzfwsrgKumAkYj0eQvZ_PouhWfBm"

    @Before
    fun setUp() { ShadowLog.clear(); PELog.resetForTest() }

    @After
    fun tearDown() { PELog.resetForTest() }

    private fun lines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }.map { it.msg }

    @Test
    fun interceptorLevel_followsSdkLevel() {
        PELog.setLevel(PELogLevel.VERBOSE)
        assertEquals(HttpLoggingInterceptor.Level.BODY, PEHttpLogger.newInterceptor().level)
        PELog.setLevel(PELogLevel.DEBUG)
        assertEquals(HttpLoggingInterceptor.Level.BASIC, PEHttpLogger.newInterceptor().level)
        for (l in listOf(PELogLevel.INFO, PELogLevel.WARN, PELogLevel.ERROR, PELogLevel.NONE)) {
            PELog.setLevel(l)
            assertEquals(l.name, HttpLoggingInterceptor.Level.NONE, PEHttpLogger.newInterceptor().level)
        }
    }

    @Test
    fun shortLine_isRedactedAndUncapped() {
        assertEquals("{\"note\":\"<fcm-token>\"}", PEHttpLogger.prepare("{\"note\":\"$token\"}"))
    }

    @Test
    fun tokenStraddlingTheCap_isMaskedBeforeTheCut() {
        // The token starts 10 chars before MAX_LINE: capping first would print its prefix.
        val filler = ", ".repeat((PEHttpLogger.MAX_LINE - 10) / 2)
        val out = PEHttpLogger.prepare(filler + token + " tail")
        assertFalse(out, out.contains("APA91b"))
        assertFalse(out, out.contains("cBKzP"))
        assertTrue(out, out.endsWith(" chars)"))
        assertTrue(out.length <= PEHttpLogger.MAX_LINE + 20)
    }

    @Test
    fun jsonSecretStraddlingTheCap_isMaskedBeforeTheCut() {
        val filler = ", ".repeat((PEHttpLogger.MAX_LINE - 25) / 2)
        val out = PEHttpLogger.prepare(filler + "\"subscriber_hash\":\"Zx9_abc-123def456\"}")
        assertFalse(out, out.contains("Zx9_"))
    }

    @Test
    fun tokenStraddlingTheRedactorInputCap_isNotPrintedInPart() {
        val filler = ", ".repeat((PERedactor.MAX_INPUT - 10) / 2)
        val out = PEHttpLogger.prepare(filler + token + ", " + "x".repeat(1000))
        assertFalse(out.contains("APA91b"))
        assertFalse(out.contains("cBKzP"))
    }

    @Test
    fun lineThatIsOneHugeRun_printsNothingOfIt() {
        val out = PEHttpLogger.prepare("a".repeat(PERedactor.MAX_INPUT + 500))
        assertEquals("…(+${PERedactor.MAX_INPUT + 500} chars)", out)
    }

    @Test
    fun multiLineMessage_isLoggedLineByLine_atTheInterceptorLevel() {
        PELog.setLevel(PELogLevel.VERBOSE)
        PEHttpLogger(PELogLevel.VERBOSE).log("{\n  \"a\": 1,\r\n\n  \"note\": \"$token\"\n}")
        assertEquals(listOf("[NETWORK] {", "[NETWORK]   \"a\": 1,", "[NETWORK]   \"note\": \"<fcm-token>\"", "[NETWORK] }"), lines())
        assertTrue(ShadowLog.getLogs().filter { it.tag == PELog.TAG }.all { it.type == android.util.Log.VERBOSE })
    }

    @Test
    fun attributeBody_atVerbose_masksEmailPhoneDobAndName() {
        PELog.setLevel(PELogLevel.VERBOSE)
        PEHttpLogger(PELogLevel.VERBOSE).log(
            """{"email":"qa.test@example.com","phone":"15550001111","dob":"1990-01-01","last_name":"Tester","plan":"gold"}"""
        )
        assertEquals(
            listOf("""[NETWORK] {"email":"<email>","phone":"<redacted>","dob":"<redacted>","last_name":"<redacted>","plan":"gold"}"""),
            lines()
        )
    }

    @Test
    fun verboseLines_hiddenAtDebug_debugLinesShown() {
        PELog.setLevel(PELogLevel.DEBUG)
        PEHttpLogger(PELogLevel.VERBOSE).log("body")
        PEHttpLogger(PELogLevel.DEBUG).log("--> GET https://x/y")
        assertEquals(listOf("[NETWORK] --> GET https://x/y"), lines())
    }
}
