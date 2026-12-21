package com.pushengage.pushengage.logging

/** Area of the SDK a log line comes from; printed as a `[TAG]` prefix so output can be filtered. */
internal enum class PESubsystem {
    INIT, SYNC, SUBSCRIBE, FCM, PERMISSION, NOTIFICATION, IAM, NETWORK, WORKER, ANALYTICS
}
