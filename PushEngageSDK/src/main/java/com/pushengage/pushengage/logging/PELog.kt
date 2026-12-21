package com.pushengage.pushengage.logging

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The SDK's logging facade. Every SDK log line goes through here.
 *
 * Level resolution, highest priority first: an explicit [setLevel]; a
 * `setprop log.tag.PushEngage VERBOSE|DEBUG` override read via [Log.isLoggable];
 * the build default from [init] (DEBUG when the host app is debuggable, WARN otherwise).
 *
 * Never throws: sink failures are swallowed so a host's log handler cannot crash the SDK.
 *
 * Sinks: logcat, replaced by the host handler while one is set. The host's
 * [FcmConfigErrorListener] is not a sink:
 * [integrationError] delivers catalogued errors to it directly, so it can also get
 * errors whose line is hidden and replay errors emitted before it was set.
 */
internal object PELog {
    const val TAG = "PushEngage"
    /**
     * Dedup keys kept per process; past this, new integration errors are dropped and new
     * [wOnce] keys print at DEBUG. The two key sets are separate, each with this cap.
     */
    internal const val MAX_DEDUP_KEYS = 256
    /** Listener-bound errors kept for replay to a late [setErrorListener]. */
    internal const val MAX_REPLAY = 32

    @Volatile private var explicitLevel: PELogLevel? = null
    @Volatile private var buildDefault: PELogLevel = PELogLevel.WARN
    private val sinks = CopyOnWriteArrayList<PELogSink>(listOf(LogcatSink))
    @Volatile private var handlerSink: HandlerSink? = null
    @Volatile private var errorListenerSink: ErrorListenerSink? = null

    /**
     * True when the host app is debuggable (set by [init]). Selects [PEError.level]
     * over [PEError.releaseLevel]. False until [init] runs, matching the WARN default.
     */
    @Volatile
    internal var isDebuggableApp: Boolean = false
        private set

    /** Guards [emittedErrors], [dedupCapLogged], [recentErrors], [onceKeys] and [errorListenerSink] hand-over. */
    private val errorLock = Any()
    /** `code|dedupKey` of integration errors already reported in this process. */
    private val emittedErrors = HashSet<String>()
    private var dedupCapLogged = false
    /** Last [MAX_REPLAY] listener-bound errors, replayed to a listener set after they fired. */
    private val recentErrors = ArrayDeque<PELogEvent>(MAX_REPLAY)
    /** Keys already reported at WARN by [wOnce] in this process. */
    private val onceKeys = HashSet<String>()

    /**
     * Reads whether the host app is debuggable. Called from Builder.build() and, before
     * their first log line, from the other entry points with a Context (FCM service,
     * workers, connectivity receiver), some of which run in a cold process without build(). Idempotent and cheap; never
     * throws (a context without ApplicationInfo leaves the current state).
     */
    @JvmStatic
    fun init(context: Context?) {
        val info = try { context?.applicationInfo } catch (_: Throwable) { null } ?: return
        val debuggable = (info.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        isDebuggableApp = debuggable
        buildDefault = if (debuggable) PELogLevel.DEBUG else PELogLevel.WARN
    }

    /** `null` clears the explicit level and returns to the build default / setprop override. */
    @JvmStatic
    fun setLevel(level: PELogLevel?) { explicitLevel = level }

    @JvmStatic
    fun level(): PELogLevel = explicitLevel ?: implicitLevel()

    /** setprop override or build default; only consulted when no explicit level is set. */
    private fun implicitLevel(): PELogLevel {
        // Log.isLoggable is true at INFO and above by default, so only VERBOSE/DEBUG mean "overridden".
        // It reads a system property and can throw (an over-long tag on old APIs, a hostile
        // ROM, a JVM without the Android runtime): the logger must not, so fall back.
        return try {
            when {
                Log.isLoggable(TAG, Log.VERBOSE) -> PELogLevel.VERBOSE
                Log.isLoggable(TAG, Log.DEBUG) -> PELogLevel.DEBUG
                else -> buildDefault
            }
        } catch (_: Throwable) {
            buildDefault
        }
    }

    @JvmStatic
    fun isEnabled(level: PELogLevel): Boolean {
        // NONE is a threshold, never a line's level.
        if (level == PELogLevel.NONE) return false
        val explicit = explicitLevel
        // Fast path for the always-on levels: with no explicit level the effective level is
        // buildDefault (DEBUG or WARN, never above WARN) or a setprop override, which can only
        // lower it. So WARN and ERROR are enabled without the Log.isLoggable property read.
        if (explicit == null && level.ordinal >= PELogLevel.WARN.ordinal) return true
        val current = explicit ?: implicitLevel()
        return current != PELogLevel.NONE && level.ordinal >= current.ordinal
    }

    @JvmStatic fun addSink(sink: PELogSink) { sinks.addIfAbsent(sink) }
    @JvmStatic fun removeSink(sink: PELogSink) { sinks.remove(sink) }

    /**
     * Routes every emitted line to [handler] instead of logcat (other sinks are
     * unaffected); `null` removes the current handler and restores logcat.
     *
     * The new sink is added before the old one is removed, so a line emitted
     * concurrently may reach both but is never dropped.
     */
    @JvmStatic
    @Synchronized
    fun setHandler(handler: PushEngageLogHandler?) {
        val old = handlerSink
        val new = handler?.let { HandlerSink(it) }
        if (new != null) {
            sinks.add(new)
            sinks.remove(LogcatSink)
        } else {
            sinks.addIfAbsent(LogcatSink)
        }
        old?.let { sinks.remove(it) }
        handlerSink = new
    }

    // ---- Kotlin call sites: lazy message ----
    // The message is built through [text], so a lambda that throws (a null payload field,
    // a toString() that fails) prints a placeholder at the same level instead of
    // propagating into SDK code (decision 12).
    inline fun v(sub: PESubsystem, msg: () -> String) { if (isEnabled(PELogLevel.VERBOSE)) emit(PELogLevel.VERBOSE, sub, text(msg), null) }
    inline fun v(sub: PESubsystem, t: Throwable?, msg: () -> String) { if (isEnabled(PELogLevel.VERBOSE)) emit(PELogLevel.VERBOSE, sub, text(msg), t) }
    inline fun d(sub: PESubsystem, msg: () -> String) { if (isEnabled(PELogLevel.DEBUG)) emit(PELogLevel.DEBUG, sub, text(msg), null) }
    inline fun d(sub: PESubsystem, t: Throwable?, msg: () -> String) { if (isEnabled(PELogLevel.DEBUG)) emit(PELogLevel.DEBUG, sub, text(msg), t) }
    inline fun i(sub: PESubsystem, msg: () -> String) { if (isEnabled(PELogLevel.INFO)) emit(PELogLevel.INFO, sub, text(msg), null) }
    inline fun w(sub: PESubsystem, msg: () -> String) { if (isEnabled(PELogLevel.WARN)) emit(PELogLevel.WARN, sub, text(msg), null) }
    inline fun w(sub: PESubsystem, t: Throwable?, msg: () -> String) { if (isEnabled(PELogLevel.WARN)) emit(PELogLevel.WARN, sub, text(msg), t) }
    inline fun e(sub: PESubsystem, msg: () -> String) { if (isEnabled(PELogLevel.ERROR)) emit(PELogLevel.ERROR, sub, text(msg), null) }
    inline fun e(sub: PESubsystem, t: Throwable?, msg: () -> String) { if (isEnabled(PELogLevel.ERROR)) emit(PELogLevel.ERROR, sub, text(msg), t) }

    /**
     * WARN the first time [key] is seen in this process, DEBUG afterwards (still visible
     * while debugging, silent in a release build). For per-push / per-click guards where
     * the push was dropped or degraded: the developer should hear about it once, not once
     * per notification. Keys must be bounded (a fixed name, or a name plus a channel ID);
     * at most [MAX_DEDUP_KEYS] are kept, after which new keys print at DEBUG. A key is
     * only claimed when its WARN line would actually print (so `setLogLevel(ERROR)` does
     * not use up the one WARN). Cleared by [resetDedup].
     */
    inline fun wOnce(sub: PESubsystem, key: String, t: Throwable?, msg: () -> String) {
        val level = onceLevel(key) ?: return
        if (isEnabled(level)) emit(level, sub, text(msg), t)
    }

    /**
     * [wOnce] in a debuggable host app, DEBUG in a release one. For guards on content the
     * PushEngage backend or the campaign author controls (a campaign or action the server
     * sent in a shape the SDK does not expect): the host developer cannot fix it, and WARN
     * prints by default in production and reaches the host's log handler, so a backend
     * regression must not light up every customer's production logs. It still shows
     * once while the app is being developed, where someone can report it.
     */
    inline fun wOnceInDebug(sub: PESubsystem, key: String, t: Throwable?, msg: () -> String) {
        if (isDebuggableApp) wOnce(sub, key, t, msg) else d(sub, t, msg)
    }

    /**
     * Evaluates a lazy message; never throws. `@PublishedApi` so the inline functions
     * above can reach it.
     */
    @PublishedApi
    internal inline fun text(msg: () -> String): String =
        try { msg() } catch (e: Throwable) { messageFailed(e) }

    @PublishedApi
    internal fun messageFailed(e: Throwable): String =
        try { "<log message failed: ${e.javaClass.name}>" } catch (_: Throwable) { "<log message failed>" }

    // ---- Java call sites: eager String ----
    @JvmStatic fun v(sub: PESubsystem, msg: String) { if (isEnabled(PELogLevel.VERBOSE)) emit(PELogLevel.VERBOSE, sub, msg, null) }
    @JvmStatic fun v(sub: PESubsystem, msg: String, t: Throwable?) { if (isEnabled(PELogLevel.VERBOSE)) emit(PELogLevel.VERBOSE, sub, msg, t) }
    @JvmStatic fun d(sub: PESubsystem, msg: String) { if (isEnabled(PELogLevel.DEBUG)) emit(PELogLevel.DEBUG, sub, msg, null) }
    @JvmStatic fun d(sub: PESubsystem, msg: String, t: Throwable?) { if (isEnabled(PELogLevel.DEBUG)) emit(PELogLevel.DEBUG, sub, msg, t) }
    @JvmStatic fun i(sub: PESubsystem, msg: String) { if (isEnabled(PELogLevel.INFO)) emit(PELogLevel.INFO, sub, msg, null) }
    @JvmStatic fun w(sub: PESubsystem, msg: String) { if (isEnabled(PELogLevel.WARN)) emit(PELogLevel.WARN, sub, msg, null) }
    @JvmStatic fun w(sub: PESubsystem, msg: String, t: Throwable?) { if (isEnabled(PELogLevel.WARN)) emit(PELogLevel.WARN, sub, msg, t) }
    @JvmStatic fun e(sub: PESubsystem, msg: String) { if (isEnabled(PELogLevel.ERROR)) emit(PELogLevel.ERROR, sub, msg, null) }
    @JvmStatic fun e(sub: PESubsystem, msg: String, t: Throwable?) { if (isEnabled(PELogLevel.ERROR)) emit(PELogLevel.ERROR, sub, msg, t) }
    /** Java form of [wOnce]. */
    @JvmStatic fun wOnce(sub: PESubsystem, key: String, msg: String, t: Throwable?) {
        val level = onceLevel(key) ?: return
        if (isEnabled(level)) emit(level, sub, msg, t)
    }
    /** Java form of [wOnceInDebug]. */
    @JvmStatic fun wOnceInDebug(sub: PESubsystem, key: String, msg: String, t: Throwable?) {
        if (isDebuggableApp) wOnce(sub, key, msg, t) else d(sub, msg, t)
    }

    /**
     * WARN when [key] is new (and is recorded), DEBUG when it was seen before or the key
     * set is full; `null` (key not claimed) when WARN is hidden, since then nothing
     * [wOnce] could print is visible. `@PublishedApi` so the inline [wOnce] can reach it.
     */
    @PublishedApi
    internal fun onceLevel(key: String): PELogLevel? {
        if (!isEnabled(PELogLevel.WARN)) return null
        return synchronized(errorLock) {
            when {
                key in onceKeys -> PELogLevel.DEBUG
                onceKeys.size >= MAX_DEDUP_KEYS -> PELogLevel.DEBUG
                else -> { onceKeys.add(key); PELogLevel.WARN }
            }
        }
    }

    /**
     * Shared emit path. `@PublishedApi` so the inline functions above can reach it.
     */
    @PublishedApi
    internal fun emit(level: PELogLevel, sub: PESubsystem, text: String, t: Throwable?, error: PEError? = null) {
        dispatch(buildEvent(level, sub, text, t, error))
    }

    /**
     * The only place a [PELogEvent] is built: adds the `[SUB]` prefix (catalogued
     * errors carry their own `[PE-nnnn]`), and redacts the message and the exception
     * text once, before any sink sees them.
     */
    private fun buildEvent(level: PELogLevel, sub: PESubsystem, text: String, t: Throwable?, error: PEError?): PELogEvent {
        val prefix = if (error == null) "[${sub.name}] " else ""
        val throwableText = t?.let {
            // A host exception whose toString()/getMessage() throws must not escape the logger.
            val raw = try { throwableText(it) } catch (_: Throwable) { it.javaClass.name }
            PERedactor.redact(raw)
        }
        return PELogEvent(level, sub, prefix + PERedactor.redact(text), t, error, throwableText)
    }

    /**
     * Delivers catalogued integration errors to [listener] (configuration errors only:
     * entries with [PEError.notifiesListener] false are logged but not delivered, and in
     * a release app neither are entries with a release downgrade, see
     * [PEError.reachesListener]); `null` removes it. Replaces any previous listener.
     *
     * A non-null listener first receives, in order, the last [MAX_REPLAY] errors emitted
     * before it was set, so a wrapper that registers late (after build() and the first
     * sync) still sees them. Each error is delivered to a listener exactly once. Replayed
     * and live deliveries may interleave: an error raised on another thread while the
     * replay runs can arrive before the older ones. An error in flight when the listener
     * is cleared or replaced may still reach the old listener.
     *
     * Runs synchronously: the replay on the calling thread, live errors on the thread
     * that raised them.
     */
    @JvmStatic
    fun setErrorListener(listener: FcmConfigErrorListener?) {
        val sink = listener?.let { ErrorListenerSink(it) }
        val replay: List<PELogEvent>
        synchronized(errorLock) {
            errorListenerSink = sink
            // Taken under the same lock integrationError records under: an error is
            // either in this snapshot or delivered live to the new sink, never both.
            replay = if (sink != null) recentErrors.toList() else emptyList()
        }
        for (event in replay) {
            try { sink!!.log(event) } catch (_: Throwable) { /* a host listener must not take the SDK down */ }
        }
    }

    /**
     * Logs a catalogued integration error once per process per code, at the catalogue's
     * level for this build ([PEError.effectiveLevel]), and fires the error listener.
     * Same as [integrationErrorKeyed] with a null key: one report per code per process.
     * Never throws, including on a null [error] from Java (ignored).
     */
    @JvmStatic
    fun integrationError(error: PEError?, vararg args: Any?) {
        integrationErrorKeyed(error, null, *args)
    }

    /**
     * Logs a catalogued integration error once per process per (code, [dedupKey]): pass
     * the App ID for 2xxx codes, the method name for PE-1003, the endpoint for PE-2004.
     * The key is NOT derived from [args], so a retry with a different status, attempt
     * count or server message does not print again. At most [MAX_DEDUP_KEYS] keys are
     * kept; once full, new keys are dropped (one DEBUG line says so).
     *
     * The listener fires even when the level hides the line (including NONE): silencing
     * logcat must not hide the error from a Flutter/React Native wrapper. Only errors
     * that [PEError.reachesListener] in this build are delivered or kept for replay.
     * As with [wOnce], the key is claimed only when something happens (the line prints
     * or the listener is told): an error hidden by the level is reported when the level
     * is raised later in the process. Never throws, including on a null [error] from
     * Java (ignored).
     *
     * Named differently from [integrationError] on purpose: as overloads, Java would pick
     * the keyed form for `integrationError(e, "value")` and treat the value as the key.
     */
    @JvmStatic
    fun integrationErrorKeyed(error: PEError?, dedupKey: String?, vararg args: Any?) {
        if (error == null) return
        try {
            // Format before claiming the key: if anything here fails, the error is not
            // marked as reported. format() itself never throws on bad arguments.
            val level = error.effectiveLevel(isDebuggableApp)
            val event = buildEvent(level, error.subsystem, error.format(*args), null, error)
            val key = error.code.toString() + '|' + (dedupKey ?: "")
            val notify = error.reachesListener(isDebuggableApp)
            val visible = isEnabled(level)
            if (!visible && !notify) return
            val listenerSink: ErrorListenerSink?
            var capJustHit = false
            synchronized(errorLock) {
                if (key in emittedErrors) return
                if (emittedErrors.size >= MAX_DEDUP_KEYS) {
                    if (dedupCapLogged) return
                    dedupCapLogged = true
                    capJustHit = true
                } else {
                    emittedErrors.add(key)
                    if (notify) {
                        if (recentErrors.size == MAX_REPLAY) recentErrors.removeFirst()
                        recentErrors.addLast(event)
                    }
                }
                listenerSink = if (notify) errorListenerSink else null
            }
            if (capJustHit) {
                d(PESubsystem.INIT, "Integration-error dedup is full ($MAX_DEDUP_KEYS keys); further new errors are not reported in this process.")
                return
            }
            if (visible) dispatch(event)
            if (listenerSink != null) {
                try { listenerSink.log(event) } catch (_: Throwable) { /* a host listener must not take the SDK down */ }
            }
        } catch (_: Throwable) {
            // Nothing in the error path may take the SDK down.
        }
    }

    /**
     * Call when the App ID changes so errors for the new key print again; also drops the
     * replay queue and the [wOnce] keys.
     */
    @JvmStatic
    fun resetDedup() {
        synchronized(errorLock) {
            emittedErrors.clear()
            dedupCapLogged = false
            recentErrors.clear()
            onceKeys.clear()
        }
    }

    /**
     * Full stack trace of [t]. Log.getStackTraceString returns "" when an
     * UnknownHostException is anywhere in the chain (to keep offline logs short), which
     * would hide the error entirely; fall back to the toString() of each throwable in
     * the chain.
     */
    private fun throwableText(t: Throwable): String {
        val trace = Log.getStackTraceString(t).trimEnd('\n')
        if (trace.isNotEmpty()) return trace
        val chain = ArrayList<String>()
        var cur: Throwable? = t
        while (cur != null && chain.size < MAX_CAUSES) {
            chain += cur.toString()
            val next = cur.cause
            cur = if (next === cur) null else next
        }
        return chain.joinToString("\nCaused by: ")
    }

    private const val MAX_CAUSES = 16

    internal fun dispatch(event: PELogEvent) {
        for (sink in sinks) {
            try { sink.log(event) } catch (_: Throwable) { /* a sink must never take the SDK down */ }
        }
    }

    /** Test hook: back to a fresh process state. */
    @VisibleForTesting
    @JvmStatic
    @Synchronized
    fun resetForTest() {
        explicitLevel = null
        buildDefault = PELogLevel.WARN
        handlerSink = null
        isDebuggableApp = false
        synchronized(errorLock) {
            errorListenerSink = null
            emittedErrors.clear()
            dedupCapLogged = false
            recentErrors.clear()
            onceKeys.clear()
        }
        sinks.clear()
        sinks.add(LogcatSink)
        PESetupReport.resetForTest()
    }
}
