package com.pushengage.pushengage.logging

/** One emitted line, after level gating and redaction. */
internal class PELogEvent(
    val level: PELogLevel,
    val subsystem: PESubsystem,
    /** Fully formatted text, including the `[SUB]` or `[PE-nnnn]` prefix. */
    val message: String,
    /** The original exception. Only [HandlerSink] may pass it on; other sinks print [throwableText]. */
    val throwable: Throwable?,
    /** Non-null only for catalogued integration errors. */
    val error: PEError?,
    /**
     * Redacted stack trace of [throwable] (first line is its `toString()`), or
     * `null` when there is none. Computed once in [PELog.emit] so no sink can
     * print an exception message unredacted.
     */
    val throwableText: String? = null,
)

internal interface PELogSink {
    fun log(event: PELogEvent)
}

/** Default sink: android.util.Log under the single "PushEngage" tag. */
internal object LogcatSink : PELogSink {
    /** Log.println truncates a single entry at about 4 KB; stay under it. */
    internal const val MAX_CHUNK = 4000

    override fun log(event: PELogEvent) {
        val priority = when (event.level) {
            PELogLevel.VERBOSE -> android.util.Log.VERBOSE
            PELogLevel.DEBUG -> android.util.Log.DEBUG
            PELogLevel.INFO -> android.util.Log.INFO
            PELogLevel.WARN -> android.util.Log.WARN
            PELogLevel.ERROR -> android.util.Log.ERROR
            PELogLevel.NONE -> return
        }
        val text = if (event.throwableText != null) event.message + '\n' + event.throwableText else event.message
        // One println per line, and per MAX_CHUNK slice of an over-long line, so
        // nothing past the logcat entry limit is silently dropped.
        for (line in text.split('\n')) {
            var start = 0
            do {
                var end = minOf(start + MAX_CHUNK, line.length)
                // Never split a surrogate pair across two entries.
                if (end < line.length && Character.isHighSurrogate(line[end - 1])) end--
                android.util.Log.println(priority, PELog.TAG, line.substring(start, end))
                start = end
            } while (start < line.length)
        }
    }
}
