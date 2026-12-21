package com.pushengage.pushengage.logging

import com.pushengage.pushengage.Callbacks.PushEngageLogHandler

/**
 * Forwards to the host's [PushEngageLogHandler]. Passes the raw [PELogEvent.throwable],
 * not [PELogEvent.throwableText]: hosts need the real object for Crashlytics and the like.
 */
internal class HandlerSink(private val handler: PushEngageLogHandler) : PELogSink {
    override fun log(event: PELogEvent) {
        handler.log(event.level, PELog.TAG, event.message, event.throwable)
    }
}
