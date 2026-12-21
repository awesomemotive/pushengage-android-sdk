package com.pushengage.pushengage.logging

import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener

/**
 * Delivers catalogued integration errors to the host's listener. Ignores ordinary log
 * lines and errors with [PEError.notifiesListener] false (transient states such as
 * offline or notifications switched off by the user).
 * Passes [PELogEvent.message] (redacted, with the Fix and Docs lines), never raw exception text.
 */
internal class ErrorListenerSink(private val listener: FcmConfigErrorListener) : PELogSink {
    override fun log(event: PELogEvent) {
        val error = event.error ?: return
        if (!error.notifiesListener) return
        listener.onFcmConfigError(error.code, event.message)
    }
}
