package com.pushengage.pushengage.logging

import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PELogSinksTest {

    private val token = "cBKzP4CoSpqxZHD5aDZlGv:APA91bHMWdjoIJOwWWUWn5nH4ys6nk-zMoppltS9Kim79fuZpxw84Bdan6v4Wam-3iNqnZMzfwsrgKumAkYj0eQvZ_PouhWfBm-xZXwKywzvnqjzotRKkp8"

    @Before
    fun setUp() {
        ShadowLog.clear()
        PELog.resetForTest()
        PELog.init(ApplicationProvider.getApplicationContext())
        PELog.setLevel(PELogLevel.VERBOSE)
        PELog.addSink(captured)
    }

    @After
    fun tearDown() {
        PELog.resetForTest()
    }

    private fun logs() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    /** A second sink besides logcat/the handler: "<level letter> <message> (<cause line>)". */
    private val captured = object : PELogSink {
        val lines = mutableListOf<String>()
        override fun log(event: PELogEvent) {
            val cause = event.throwableText?.let { " (${it.substringBefore('\n')})" } ?: ""
            synchronized(lines) { lines += "${event.level.name.first()} ${event.message}$cause" }
        }
    }
    private fun ring() = synchronized(captured.lines) { captured.lines.toList() }

    @Test
    fun sinks_getOnlyTheRedactedThrowableText() {
        PELog.e(PESubsystem.SYNC, "failed", IllegalStateException("bad user jane@example.com"))
        assertEquals(listOf("E [SYNC] failed (java.lang.IllegalStateException: bad user <email>)"), ring())
    }

    @Test
    fun handler_receivesLevelTagMessageThrowable_andReplacesLogcat() {
        val seen = mutableListOf<Triple<PELogLevel, String, Throwable?>>()
        PELog.setHandler(PushEngageLogHandler { level, tag, message, throwable ->
            seen += Triple(level, "$tag|$message", throwable)
        })
        val boom = RuntimeException("boom jane@example.com")
        PELog.w(PESubsystem.SYNC, "warned", boom)
        assertEquals(1, seen.size)
        assertEquals(PELogLevel.WARN, seen[0].first)
        assertEquals("PushEngage|[SYNC] warned", seen[0].second)
        assertSame("hosts get the original exception object", boom, seen[0].third)
        assertTrue("no logcat while a handler is set", logs().isEmpty())
        assertEquals(1, ring().size)

        PELog.setHandler(null)
        PELog.w(PESubsystem.SYNC, "after")
        assertEquals(1, seen.size)
        assertEquals(listOf("[SYNC] after"), logs().map { it.msg })
    }

    @Test
    fun setHandlerTwice_deliversOnlyToTheSecond() {
        var a = 0
        var b = 0
        PELog.setHandler(PushEngageLogHandler { _, _, _, _ -> a++ })
        PELog.setHandler(PushEngageLogHandler { _, _, _, _ -> b++ })
        PELog.i(PESubsystem.INIT, "x")
        assertEquals(0, a)
        assertEquals(1, b)
        assertTrue(logs().isEmpty())
    }

    @Test
    fun handler_thatThrows_isIsolated() {
        PELog.setHandler(PushEngageLogHandler { _, _, _, _ -> throw IllegalStateException() })
        PELog.e(PESubsystem.INIT, "x", null)
        assertEquals(listOf("E [INIT] x"), ring())
    }

    @Test
    fun setHandlerNull_removesIt() {
        var calls = 0
        PELog.setHandler(PushEngageLogHandler { _, _, _, _ -> calls++ })
        PELog.setHandler(null)
        PELog.e(PESubsystem.INIT, "x", null)
        assertEquals(0, calls)
        assertEquals(1, logs().size)
    }

    @Test
    fun concurrentSetHandler_leavesNoOrphanedHandler() {
        val delivered = AtomicInteger()
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                start.await()
                repeat(2_000) {
                    PELog.setHandler(PushEngageLogHandler { _, _, _, _ -> delivered.incrementAndGet() })
                    PELog.setHandler(null)
                }
                done.countDown()
            }.start()
        }
        start.countDown()
        done.await()
        PELog.setHandler(null)
        delivered.set(0)
        PELog.w(PESubsystem.INIT, "after the race")
        assertEquals("a handler survived setHandler(null)", 0, delivered.get())
        assertEquals(1, logs().size)
    }

    @Test
    fun emit_redactsMessages_beforeEverySink() {
        PELog.d(PESubsystem.FCM) { "token $token" }
        PELog.w(PESubsystem.FCM, "token $token")
        PELog.e(PESubsystem.FCM, "token $token", null)
        assertEquals(List(3) { "[FCM] token <fcm-token>" }, logs().map { it.msg })
        assertEquals(listOf("D", "W", "E").map { "$it [FCM] token <fcm-token>" }, ring())
    }

    @Test
    fun emit_redactsThrowableText_inLogcatAndOtherSinks() {
        PELog.e(PESubsystem.SUBSCRIBE, "failed", RuntimeException("no subscriber for jane@example.com"))
        val all = logs().joinToString("\n") { it.msg }
        assertTrue(all.contains("java.lang.RuntimeException: no subscriber for <email>"))
        assertFalse(all.contains("jane@example.com"))
        assertEquals(listOf("E [SUBSCRIBE] failed (java.lang.RuntimeException: no subscriber for <email>)"), ring())
    }
}
