package com.pushengage.pushengage.helper

import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Runs a delayed retry of a sync or subscriber/add request. `PushEngage` holds one in a
 * package-private static so tests can install a recording fake and run the retries on demand
 * instead of waiting for (or leaking) real timers.
 */
internal fun interface PERetryScheduler {
    fun schedule(task: Runnable, delayMs: Long)
}

/**
 * The production scheduler: one shared daemon thread for every retry. It replaces a
 * `new Timer()` per retry, each of which started a non-daemon thread that lived until the
 * process died. The executor is created on first use, so an app that never retries starts
 * no thread at all.
 */
internal object PEDaemonRetryScheduler : PERetryScheduler {

    private val executor: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "PushEngage-retry").apply { isDaemon = true }
        }
    }

    override fun schedule(task: Runnable, delayMs: Long) {
        executor.schedule({
            // A ScheduledExecutorService keeps running after a task throws, but would
            // swallow the throwable silently in the task's Future; say what happened
            // instead. Throwable, not Exception: an Error from a retry (a missing class
            // on an old device, an assertion) would vanish the same way.
            try {
                task.run()
            } catch (e: Throwable) {
                PELog.w(PESubsystem.NETWORK, "A scheduled retry failed", e)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }
}
