package com.pushengage.pushengage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.pushengage.pushengage.Callbacks.PushEngageResponseCallback
import com.pushengage.pushengage.helper.PEAppId
import com.pushengage.pushengage.helper.PEDaemonRetryScheduler
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.helper.PERetryScheduler
import com.pushengage.pushengage.iam.controller.IAMControllerFactory
import com.pushengage.pushengage.iam.controller.IAMControllerImpl
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test helpers for poking at PushEngage state. Originally these manipulated static
 * fields; after the Stage 2 migration most SDK state lives on the singleton instance,
 * so these helpers transparently route reads/writes through the singleton (auto-
 * installing a stub via the package-private test-seam constructor when needed).
 * Existing tests keep their "setStaticField('context', x)" style without changes.
 *
 * Retry safety net: the production `PushEngage.retryScheduler` runs retries on a real daemon
 * timer minutes later, where they would fire into whichever test is running by then. A test
 * that can reach a retry should call [installRecordingRetryScheduler] in `@Before` (and
 * [restoreRetryScheduler] in `@After`) so it can assert and run them. As a net for tests that
 * forget, [resetSingleton] also installs a recorder when the production scheduler is in place;
 * a recorder that is already installed is kept, so a test's own handle stays valid.
 */
internal object PushEngageTestSupport {

    fun getStaticField(name: String): Any? {
        val field = PushEngage::class.java.getDeclaredField(name)
        field.isAccessible = true
        val raw = if (Modifier.isStatic(field.modifiers)) {
            field.get(null)
        } else {
            val singleton = singletonOrNull() ?: return null
            field.get(singleton)
        }
        // AtomicBoolean / AtomicInteger wrap the old Boolean flag and Int counters; unwrap
        // so legacy assertions keep working.
        return when (raw) {
            is AtomicBoolean -> raw.get()
            is AtomicInteger -> raw.get()
            else -> raw
        }
    }

    fun setStaticField(name: String, value: Any?) {
        val field = PushEngage::class.java.getDeclaredField(name)
        field.isAccessible = true
        if (Modifier.isStatic(field.modifiers)) {
            if (!setAtomic(field.type, field.get(null), value)) field.set(null, value)
            return
        }
        // Instance field — ensure a singleton exists, then write to it.
        val singleton = singletonOrInstall()
        if (!setAtomic(field.type, field.get(singleton), value)) field.set(singleton, value)
    }

    /** Atomic fields are final; mutate them in place rather than replacing. */
    private fun setAtomic(type: Class<*>, current: Any?, value: Any?): Boolean = when {
        AtomicBoolean::class.java.isAssignableFrom(type) -> {
            (current as AtomicBoolean).set((value as? Boolean) ?: false); true
        }
        AtomicInteger::class.java.isAssignableFrom(type) -> {
            (current as AtomicInteger).set((value as? Int) ?: 0); true
        }
        else -> false
    }

    // ---- Retry scheduler ----

    /**
     * Replaces `PushEngage.retryScheduler` with a recorder, so a retry never runs on a real
     * timer (where it could fire minutes later, in another test). Call from @Before, and call
     * [restoreRetryScheduler] from @After.
     */
    fun installRecordingRetryScheduler(): RecordingRetryScheduler {
        val recorder = RecordingRetryScheduler()
        PushEngage.retryScheduler = recorder
        return recorder
    }

    fun restoreRetryScheduler() {
        PushEngage.retryScheduler = PEDaemonRetryScheduler
    }

    /** Records scheduled retries; the test runs them when it chooses. */
    class RecordingRetryScheduler : PERetryScheduler {
        class Scheduled(val task: Runnable, val delayMs: Long)

        private val pending = mutableListOf<Scheduled>()

        @Synchronized
        override fun schedule(task: Runnable, delayMs: Long) {
            pending += Scheduled(task, delayMs)
        }

        /** Retries scheduled and not yet run. */
        val scheduled: List<Scheduled> @Synchronized get() = pending.toList()

        val count: Int @Synchronized get() = pending.size

        /** Runs (and removes) the oldest pending retry. Fails if there is none. */
        fun runNext() {
            val next = synchronized(this) {
                check(pending.isNotEmpty()) { "no retry was scheduled" }
                pending.removeAt(0)
            }
            next.task.run()
        }
    }

    fun resetSingleton() {
        // Safety net (see the class KDoc): never leave the real timer in place for a test
        // that resets the SDK. Tests that assert retries install their own recorder first.
        if (PushEngage.retryScheduler !is RecordingRetryScheduler) installRecordingRetryScheduler()

        // Builder.build() also initialized the process-wide IAM controller and left it
        // running. Its app-open sync goes to the real backend (these tests never point
        // it at a mock), takes seconds, and its continuation calls back into the
        // PushEngage statics — whichever test class has them installed by then. Stop
        // it and drop the factory instance so the next test starts from nothing.
        (IAMControllerFactory.getInstance() as? IAMControllerImpl)?.shutdown()
        IAMControllerFactory::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }

        val instField = PushEngage::class.java.getDeclaredField("instance")
        instField.isAccessible = true
        instField.set(null, null)
        // Process memory of the last build(): a placeholder rejected by an earlier test's
        // build() must not explain an empty App ID in the next one.
        PEAppId.recordBuildVerdict(null)
        PEAppId.forgetSyncRejection()

        resetWorkManager()
    }

    /**
     * Back to an uninitialized WorkManager, as Robolectric starts (it does not run
     * androidx.startup). A test that calls WorkManagerTestInitHelper.initializeTestWorkManager
     * would otherwise leave it initialized for every later test in the same sandbox, which
     * then could not see the uninitialized path (IAMSyncManager's "iam-sync-schedule" WARN).
     */
    fun resetWorkManager() {
        val impl = androidx.work.impl.WorkManagerImpl::class.java
        for (name in listOf("sDelegatedInstance", "sDefaultInstance")) {
            impl.getDeclaredField(name).apply { isAccessible = true }.set(null, null)
        }
    }

    // ---- Per-test singleton (late-callback isolation) ----

    /**
     * Installs a fresh stub singleton for one test and returns the one it replaced, for
     * [retireSingleton]. Retrofit delivers callbacks on OkHttp's threads, so a response or a
     * connection failure can arrive after the test that caused it has ended. Each callback
     * holds the singleton it started with; giving every test its own means a late one never
     * reads or writes the next test's state.
     */
    fun installFreshSingleton(): Any? {
        val previous = singletonOrNull()
        setSingleton(newStub())
        PEAppId.recordBuildVerdict(null)
        PEAppId.forgetSyncRejection()
        return previous
    }

    /**
     * Ends a test begun with [installFreshSingleton]. Late callbacks still hold the test's
     * singleton: it keeps a context and gets [throwawayPrefs] (never null, so they cannot
     * NPE; no App ID, so a late retry is dropped), and [previous] is put back.
     */
    fun retireSingleton(context: Context, previous: Any?) {
        singletonOrNull()?.let { retired ->
            PushEngage::class.java.getDeclaredField("context").apply { isAccessible = true }.set(retired, context)
            PushEngage::class.java.getDeclaredField("prefs").apply { isAccessible = true }
                .set(retired, throwawayPrefs(context))
        }
        setSingleton(previous)
    }

    /** PEPrefs on a SharedPreferences file no test reads ("PushEngage" is the real one). */
    fun throwawayPrefs(context: Context): PEPrefs = PEPrefs(object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            super.getSharedPreferences("PushEngage-late-callbacks", mode)
    })

    private fun setSingleton(value: Any?) {
        PushEngage::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, value)
    }

    private fun newStub(): Any {
        val ctor = PushEngage::class.java.getDeclaredConstructor(
            Context::class.java, PEPrefs::class.java, PEManagerType::class.java
        )
        ctor.isAccessible = true
        return ctor.newInstance(null, null, null)
    }

    private fun singletonOrNull(): Any? {
        val instField = PushEngage::class.java.getDeclaredField("instance")
        instField.isAccessible = true
        return instField.get(null)
    }

    private fun singletonOrInstall(): Any {
        singletonOrNull()?.let { return it }
        val ctor = PushEngage::class.java.getDeclaredConstructor(
            Context::class.java, PEPrefs::class.java, PEManagerType::class.java
        )
        ctor.isAccessible = true
        val stub = ctor.newInstance(null, null, null)
        val instField = PushEngage::class.java.getDeclaredField("instance")
        instField.isAccessible = true
        instField.set(null, stub)
        return stub
    }

    /**
     * A simple recording callback. Synchronous in our tests because retrofit calls either
     * short-circuit (validation) or use Robolectric's main-thread executor.
     */
    class RecordingCallback : PushEngageResponseCallback {
        var successInvoked: Boolean = false
        var failureInvoked: Boolean = false
        var successObject: Any? = null
        var failureCode: Int? = null
        var failureMessage: String? = null

        override fun onSuccess(responseObject: Any?) {
            successInvoked = true
            successObject = responseObject
        }

        override fun onFailure(errorCode: Int?, errorMessage: String?) {
            failureInvoked = true
            failureCode = errorCode
            failureMessage = errorMessage
        }
    }
}
