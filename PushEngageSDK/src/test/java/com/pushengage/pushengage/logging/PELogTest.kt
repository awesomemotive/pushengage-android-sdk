package com.pushengage.pushengage.logging

import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PELogTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun setUp() {
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // platform default: no setprop override
        PELog.resetForTest()
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun logs() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    @Test
    fun defaultLevel_isWarn_whenAppNotDebuggable() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        assertEquals(PELogLevel.WARN, PELog.level())
    }

    @Test
    fun defaultLevel_isDebug_whenAppDebuggable() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        assertEquals(PELogLevel.DEBUG, PELog.level())
    }

    @Test
    fun explicitLevel_winsOverBuildDefault() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        PELog.setLevel(PELogLevel.NONE)
        assertEquals(PELogLevel.NONE, PELog.level())
    }

    @Test
    fun setpropOverride_raisesLevel_whenNoExplicitLevel() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        ShadowLog.setLoggable(PELog.TAG, Log.VERBOSE)
        assertEquals(PELogLevel.VERBOSE, PELog.level())
    }

    @Test
    fun setpropOverride_doesNotBeatExplicitLevel() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.ERROR)
        ShadowLog.setLoggable(PELog.TAG, Log.VERBOSE)
        assertEquals(PELogLevel.ERROR, PELog.level())
    }

    @Test
    fun warnAndError_printWithoutOptIn() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        PELog.w(PESubsystem.SYNC, "warned")
        PELog.e(PESubsystem.SYNC, "errored", null)
        PELog.d(PESubsystem.SYNC, "debugged")
        assertEquals(listOf("[SYNC] warned", "[SYNC] errored"), logs().map { it.msg })
        assertEquals(Log.WARN, logs()[0].type)
        assertEquals(Log.ERROR, logs()[1].type)
    }

    @Test
    fun none_silencesEverything() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.NONE)
        PELog.e(PESubsystem.INIT, "should not print", null)
        assertTrue(logs().isEmpty())
    }

    @Test
    fun lazyMessage_notEvaluated_whenGated() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.WARN)
        var evaluated = false
        PELog.d(PESubsystem.IAM) { evaluated = true; "x" }
        assertFalse(evaluated)
        PELog.w(PESubsystem.IAM) { evaluated = true; "y" }
        assertTrue(evaluated)
    }

    @Test
    fun throwingSink_neverPropagates() {
        PELog.init(context)
        PELog.addSink(object : PELogSink {
            override fun log(event: PELogEvent) = throw IllegalStateException("boom")
        })
        PELog.e(PESubsystem.INIT, "still logged to logcat", null)
        assertEquals(1, logs().size)
    }

    @Test
    fun isEnabledNone_isAlwaysFalse() {
        PELog.init(context)
        (PELogLevel.values().toList() + listOf<PELogLevel?>(null)).forEach { level ->
            PELog.setLevel(level)
            assertFalse("isEnabled(NONE) at level $level", PELog.isEnabled(PELogLevel.NONE))
        }
    }

    @Test
    @Config(shadows = [CountingShadowLog::class])
    fun warnAndError_skipIsLoggable_whenNoExplicitLevel() {
        PELog.init(context)
        CountingShadowLog.isLoggableCalls = 0
        assertTrue(PELog.isEnabled(PELogLevel.WARN))
        assertTrue(PELog.isEnabled(PELogLevel.ERROR))
        assertEquals(0, CountingShadowLog.isLoggableCalls)
        // Below WARN the setprop override still has to be consulted.
        PELog.isEnabled(PELogLevel.DEBUG)
        assertTrue(CountingShadowLog.isLoggableCalls > 0)
    }

    @Test
    fun javaStringOverloads_printAtEachLevel() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.VERBOSE)
        PELog.v(PESubsystem.IAM, "v-line")
        PELog.d(PESubsystem.IAM, "d-line")
        PELog.i(PESubsystem.IAM, "i-line")
        PELog.w(PESubsystem.IAM, "w-line")
        PELog.e(PESubsystem.IAM, "e-line")
        assertEquals(
            listOf("[IAM] v-line", "[IAM] d-line", "[IAM] i-line", "[IAM] w-line", "[IAM] e-line"),
            logs().map { it.msg }
        )
        assertEquals(listOf(Log.VERBOSE, Log.DEBUG, Log.INFO, Log.WARN, Log.ERROR), logs().map { it.type })
        logs().forEach { assertNull(it.throwable) }
    }

    @Test
    fun kotlinLambdaError_withoutThrowable_prints() {
        PELog.init(context)
        PELog.e(PESubsystem.SYNC) { "lazy error" }
        assertEquals(listOf("[SYNC] lazy error"), logs().map { it.msg })
        assertEquals(Log.ERROR, logs()[0].type)
    }

    @Test
    fun longMessage_isSplitIntoChunksUnderTheLogcatLimit() {
        PELog.init(context)
        val msg = (0 until 10_000).map { 'a' + it % 26 }.joinToString("")
        PELog.w(PESubsystem.NETWORK, msg)
        val chunks = logs().map { it.msg }
        assertTrue("expected >= 3 chunks, got ${chunks.size}", chunks.size >= 3)
        chunks.forEach { assertTrue(it.length <= 4000) }
        assertEquals("[NETWORK] $msg", chunks.joinToString(""))
    }

    @Test
    fun throwable_isPrintedLineByLine_andRedacted() {
        PELog.init(context)
        PELog.e(PESubsystem.SYNC, "failed", IllegalStateException("bad user jane@example.com"))
        val lines = logs().map { it.msg }
        assertEquals("[SYNC] failed", lines[0])
        assertEquals("java.lang.IllegalStateException: bad user <email>", lines[1])
        assertTrue(lines[2].trimStart().startsWith("at "))
        assertTrue(lines.none { it.contains("jane@example.com") })
    }

    @Test
    fun throwable_withUnknownHostInChain_fallsBackToToStringChain() {
        assertEquals("", Log.getStackTraceString(RuntimeException("x", UnknownHostException("h"))))
        PELog.init(context)
        val t = RuntimeException("sync for jane@example.com", UnknownHostException("clients-api.pushengage.com"))
        PELog.w(PESubsystem.SYNC, "offline", t)
        assertEquals(
            listOf(
                "[SYNC] offline",
                "java.lang.RuntimeException: sync for <email>",
                "Caused by: java.net.UnknownHostException: clients-api.pushengage.com",
            ),
            logs().map { it.msg }
        )
    }

    @Test
    fun throwableWhoseToStringThrows_neverPropagates() {
        PELog.init(context)
        val hostile = object : RuntimeException() {
            override fun toString(): String = throw IllegalStateException("hostile")
        }
        PELog.e(PESubsystem.INIT, "still logged", hostile)
        assertEquals("[INIT] still logged", logs()[0].msg)
    }

    // ---- DEBUG / VERBOSE with a throwable ----

    @Test
    fun debugAndVerbose_withThrowable_printRedactedStack() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.VERBOSE)
        PELog.d(PESubsystem.SYNC, IllegalStateException("kd jane@example.com")) { "kotlin d" }
        PELog.v(PESubsystem.SYNC, IllegalStateException("kv jane@example.com")) { "kotlin v" }
        PELog.d(PESubsystem.SYNC, "java d", IllegalStateException("jd jane@example.com"))
        PELog.v(PESubsystem.SYNC, "java v", IllegalStateException("jv jane@example.com"))

        val all = logs()
        assertTrue(all.none { it.msg.contains("jane@example.com") })
        for ((text, type, cause) in listOf(
            Triple("kotlin d", Log.DEBUG, "kd"), Triple("kotlin v", Log.VERBOSE, "kv"),
            Triple("java d", Log.DEBUG, "jd"), Triple("java v", Log.VERBOSE, "jv"),
        )) {
            val i = all.indexOfFirst { it.msg == "[SYNC] $text" }
            assertTrue("missing '$text' in ${all.map { it.msg }}", i >= 0)
            assertEquals(type, all[i].type)
            assertEquals("java.lang.IllegalStateException: $cause <email>", all[i + 1].msg)
            assertEquals(type, all[i + 1].type)
            assertTrue(all[i + 2].msg.trimStart().startsWith("at "))
        }
    }

    @Test
    fun debugWithThrowable_isGated_andLazyMessageNotEvaluated() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.WARN)
        var evaluated = false
        PELog.d(PESubsystem.SYNC, RuntimeException("x")) { evaluated = true; "d" }
        PELog.v(PESubsystem.SYNC, RuntimeException("x")) { evaluated = true; "v" }
        PELog.d(PESubsystem.SYNC, "java d", RuntimeException("x"))
        assertFalse(evaluated)
        assertTrue(logs().isEmpty())
    }

    @Test
    fun debugAndVerbose_withThrowableWhoseToStringThrows_neverPropagate() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.VERBOSE)
        val hostile = object : RuntimeException() {
            override fun toString(): String = throw IllegalStateException("hostile")
            override val message: String? get() = throw IllegalStateException("hostile")
        }
        PELog.d(PESubsystem.INIT, hostile) { "kotlin d" }
        PELog.v(PESubsystem.INIT, hostile) { "kotlin v" }
        PELog.d(PESubsystem.INIT, "java d", hostile)
        PELog.v(PESubsystem.INIT, "java v", hostile)
        val msgs = logs().map { it.msg }
        listOf("kotlin d", "kotlin v", "java d", "java v").forEach { assertTrue(msgs.toString(), "[INIT] $it" in msgs) }
    }

    // ---- wOnce ----

    @Test
    fun wOnce_warnsTheFirstTimePerKey_thenDebug() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k1", null) { "first" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "k1", null) { "second" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "k2", null) { "other key" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "k1", "java third", null)
        assertEquals(
            listOf("[NOTIFICATION] first", "[NOTIFICATION] second", "[NOTIFICATION] other key", "[NOTIFICATION] java third"),
            logs().map { it.msg }
        )
        assertEquals(listOf(Log.WARN, Log.DEBUG, Log.WARN, Log.DEBUG), logs().map { it.type })
    }

    @Test
    fun wOnce_inAReleaseApp_printsOnlyTheFirstOccurrence() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        var evaluations = 0
        repeat(3) { PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { evaluations++; "dropped push" } }
        assertEquals(listOf("[NOTIFICATION] dropped push"), logs().map { it.msg })
        assertEquals(Log.WARN, logs()[0].type)
        assertEquals("later occurrences are gated before the message is built", 1, evaluations)
    }

    @Test
    fun wOnce_carriesTheThrowable_redacted() {
        PELog.init(context)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", IllegalStateException("for jane@example.com")) { "failed" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "j", "java failed", IllegalStateException("for jane@example.com"))
        val msgs = logs().map { it.msg }
        assertEquals("[NOTIFICATION] failed", msgs[0])
        assertEquals("java.lang.IllegalStateException: for <email>", msgs[1])
        assertTrue(msgs.contains("[NOTIFICATION] java failed"))
        assertTrue(msgs.none { it.contains("jane@example.com") })
    }

    @Test
    fun wOnce_isResetByResetDedup_andResetForTest() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "a" }
        PELog.resetDedup()
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "b" }
        PELog.resetForTest()
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "c" }
        assertEquals(listOf(Log.WARN, Log.WARN, Log.WARN), logs().map { it.type })
    }

    @Test
    fun wOnce_whenTheKeySetIsFull_newKeysPrintAtDebug() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.DEBUG)
        repeat(PELog.MAX_DEDUP_KEYS) { PELog.wOnce(PESubsystem.NOTIFICATION, "key-$it", null) { "fill $it" } }
        ShadowLog.clear()
        PELog.wOnce(PESubsystem.NOTIFICATION, "one-more", null) { "past the cap" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "key-0", null) { "known key" }
        assertEquals(listOf("[NOTIFICATION] past the cap", "[NOTIFICATION] known key"), logs().map { it.msg })
        assertEquals(listOf(Log.DEBUG, Log.DEBUG), logs().map { it.type })
    }

    @Test
    fun javaCallers_throwableOverloadsAndWOnce_resolve() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.VERBOSE)
        PELogJavaCallers.throwableOverloads(IllegalStateException("boom"))
        val withLevels = logs().filter { it.msg.startsWith("[NETWORK]") }.map { it.msg to it.type }
        assertEquals(
            listOf("[NETWORK] java d" to Log.DEBUG, "[NETWORK] java v" to Log.VERBOSE, "[NETWORK] java wOnce" to Log.WARN),
            withLevels
        )
        assertEquals(3, logs().count { it.msg == "java.lang.IllegalStateException: boom" })
    }

    // ---- never throws: message lambdas, setprop read, hidden wOnce ----

    @Test
    fun throwingMessageLambda_printsAPlaceholderAtTheSameLevel_andNeverPropagates() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.VERBOSE)
        val boom: () -> String = { throw IllegalStateException("payload field was null") }
        PELog.v(PESubsystem.IAM) { boom() }
        PELog.d(PESubsystem.IAM, IllegalArgumentException("x")) { boom() }
        PELog.i(PESubsystem.IAM) { boom() }
        PELog.w(PESubsystem.IAM) { boom() }
        PELog.e(PESubsystem.IAM) { boom() }
        PELog.wOnce(PESubsystem.IAM, "throwing-lambda", null) { boom() }
        val placeholder = "[IAM] <log message failed: java.lang.IllegalStateException>"
        val lines = logs().filter { it.msg == placeholder }
        assertEquals(
            listOf(Log.VERBOSE, Log.DEBUG, Log.INFO, Log.WARN, Log.ERROR, Log.WARN),
            lines.map { it.type }
        )
        assertTrue(logs().none { it.msg.contains("payload field was null") })
    }

    @Test
    @Config(shadows = [ThrowingIsLoggableShadowLog::class])
    fun isLoggableThatThrows_fallsBackToTheBuildDefault() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        val seen = mutableListOf<String>()
        PELog.addSink(object : PELogSink {
            override fun log(event: PELogEvent) { seen += event.message }
        })
        assertEquals(PELogLevel.DEBUG, PELog.level())
        assertTrue(PELog.isEnabled(PELogLevel.DEBUG))
        assertFalse(PELog.isEnabled(PELogLevel.VERBOSE))
        PELog.d(PESubsystem.INIT) { "still logs" }
        assertEquals(listOf("[INIT] still logs"), seen)
    }

    @Test
    fun wOnce_whileWarnIsHidden_doesNotClaimTheKey() {
        PELog.init(context)
        PELog.setLevel(PELogLevel.ERROR)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "hidden" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "j", "java hidden", null)
        PELog.setLevel(PELogLevel.NONE)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "silenced" }
        assertTrue(logs().isEmpty())

        PELog.setLevel(null)
        PELog.wOnce(PESubsystem.NOTIFICATION, "k", null) { "first visible" }
        PELog.wOnce(PESubsystem.NOTIFICATION, "j", "java first visible", null)
        assertEquals(listOf(Log.WARN, Log.WARN), logs().map { it.type })
    }

    @Test
    fun wOnceInDebug_inADebuggableApp_warnsOncePerKey() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        PELog.init(context)
        PELog.wOnceInDebug(PESubsystem.IAM, "k", null) { "first" }
        PELog.wOnceInDebug(PESubsystem.IAM, "k", null) { "second" }
        PELogJavaCallers.wOnceInDebug("java")
        assertEquals(listOf("[IAM] first", "[IAM] second", "[IAM] java"), logs().map { it.msg })
        assertEquals(listOf(Log.WARN, Log.DEBUG, Log.WARN), logs().map { it.type })
    }

    @Test
    fun wOnceInDebug_inAReleaseApp_isDebugOnly_soNothingPrintsByDefault() {
        context.applicationInfo.flags = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE.inv()
        PELog.init(context)
        val handled = mutableListOf<PELogLevel>()
        PELog.addSink(object : PELogSink {
            override fun log(event: PELogEvent) { handled += event.level }
        })
        PELog.wOnceInDebug(PESubsystem.IAM, "k", IllegalStateException("x")) { "server shape" }
        PELogJavaCallers.wOnceInDebug("java")
        assertTrue(logs().isEmpty())
        assertTrue("nothing reaches a host handler at the release default: $handled", handled.isEmpty())

        // Still there for support with setprop / setLogLevel(DEBUG); the key is not used up.
        PELog.setLevel(PELogLevel.DEBUG)
        PELog.wOnceInDebug(PESubsystem.IAM, "k", null) { "server shape" }
        assertEquals(listOf(Log.DEBUG), logs().map { it.type })
    }

    @Test
    fun wOnce_doesNotShareKeysWithIntegrationErrorDedup() {
        PELog.init(context)
        PELog.integrationError(PEError.APP_ID_MISSING)
        PELog.wOnce(PESubsystem.INIT, PEError.APP_ID_MISSING.code.toString() + "|", null) { "independent" }
        assertEquals(Log.WARN, logs().last { it.msg == "[INIT] independent" }.type)
    }
}

/**
 * Replaces ShadowLog for one test: counts Log.isLoggable calls and answers like a
 * device with no setprop override. (Not a ShadowLog subclass: Kotlin cannot redeclare
 * its static isLoggable.) ShadowLog.getLogs() records nothing while it is installed.
 */
@Implements(Log::class)
class CountingShadowLog {
    companion object {
        @JvmStatic var isLoggableCalls = 0

        @JvmStatic
        @Implementation
        fun isLoggable(tag: String, level: Int): Boolean {
            isLoggableCalls++
            return level >= Log.INFO
        }
    }
}

/** Replaces ShadowLog for one test: Log.isLoggable throws, as on a hostile ROM. */
@Implements(Log::class)
class ThrowingIsLoggableShadowLog {
    companion object {
        @JvmStatic
        @Implementation
        fun isLoggable(tag: String, level: Int): Boolean = throw IllegalArgumentException("log.tag property unreadable")
    }
}
