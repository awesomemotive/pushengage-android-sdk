package com.pushengage.pushengage.logging

/**
 * Verbosity of the PushEngage SDK's logcat output. Set with
 * `PushEngage.setLogLevel(...)`. Defaults to [DEBUG] in debuggable builds and
 * [WARN] otherwise; `adb shell setprop log.tag.PushEngage VERBOSE` raises the
 * level on any build without a code change.
 */
enum class PELogLevel { VERBOSE, DEBUG, INFO, WARN, ERROR, NONE }
