package com.pushengage.pushengage.helper

import android.util.Log
import com.pushengage.pushengage.logging.PELog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PEDaemonRetrySchedulerTest {

    @Before
    fun setUp() { ShadowLog.clear(); PELog.resetForTest() }

    @After
    fun tearDown() { PELog.resetForTest() }

    private fun runAndWait(task: () -> Unit) {
        val done = CountDownLatch(1)
        PEDaemonRetryScheduler.schedule({ try { task() } finally { done.countDown() } }, 0)
        assertTrue("the task ran", done.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun task_runsOnTheNamedDaemonThread() {
        val thread = AtomicReference<Thread>()
        runAndWait { thread.set(Thread.currentThread()) }
        assertEquals("PushEngage-retry", thread.get().name)
        assertTrue("never keeps the process alive", thread.get().isDaemon)
    }

    @Test
    fun throwingTask_isLoggedAtWarn_andTheSchedulerKeepsWorking() {
        // An Error, not an Exception: it must be logged too, not swallowed by the executor.
        val failed = CountDownLatch(1)
        PEDaemonRetryScheduler.schedule({ failed.countDown(); throw AssertionError("boom") }, 0)
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        val ran = AtomicReference(false)
        runAndWait { ran.set(true) }
        assertTrue("a later retry still runs", ran.get())
        val warns = ShadowLog.getLogs().filter { it.tag == PELog.TAG && it.type == Log.WARN }
        assertTrue(warns.toString(), warns.any { it.msg.contains("A scheduled retry failed") })
        // PELog prints the throwable as the following WARN lines.
        assertTrue(warns.toString(), warns.any { it.msg.contains("java.lang.AssertionError: boom") })
    }
}
