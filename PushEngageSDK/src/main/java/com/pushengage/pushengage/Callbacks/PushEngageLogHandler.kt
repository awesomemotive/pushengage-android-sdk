package com.pushengage.pushengage.Callbacks

import com.pushengage.pushengage.logging.PELogLevel

/**
 * Receives every line the PushEngage SDK would print to logcat, after level
 * filtering and redaction, so a host can route SDK logs into Timber,
 * Crashlytics or its own logger. While a handler is set the SDK does not also
 * print to logcat (no duplicate lines); clearing it with null restores logcat.
 * Nothing is delivered when the level is [PELogLevel.NONE]. Called synchronously on
 * whichever thread produced the log line, often the main thread: keep it fast and do
 * not block.
 *
 * `message` is redacted; `throwable` is the original exception object, passed
 * unchanged so it can be recorded as a non-fatal (its own message is not redacted).
 */
fun interface PushEngageLogHandler {
    fun log(level: PELogLevel, tag: String, message: String, throwable: Throwable?)
}
