package com.pushengage.pushengage.logging;

/**
 * Calls {@link PELog#integrationError} and {@link PELog#integrationErrorKeyed} the way
 * the SDK's Java call sites (PushEngage.java, WeeklySyncDataWorker) will, so the test
 * suite proves Java overload resolution picks the form that was written. With two
 * same-name overloads, Java would bind {@code integrationError(e, "value")} to the keyed
 * one and use the value as the dedup key; distinct names rule that out.
 */
final class PELogJavaCallers {
    private PELogJavaCallers() { }

    static void placeholder(String appId) {
        PELog.integrationError(PEError.APP_ID_PLACEHOLDER, appId);
    }

    static void siteNotFound(String appId, int httpCode) {
        PELog.integrationErrorKeyed(PEError.SITE_NOT_FOUND, appId, appId, httpCode);
    }

    static void appIdMissing() {
        PELog.integrationError(PEError.APP_ID_MISSING);
    }

    /** Java resolution of the DEBUG/VERBOSE throwable overloads and of wOnce. */
    static void throwableOverloads(Throwable t) {
        PELog.d(PESubsystem.NETWORK, "java d", t);
        PELog.v(PESubsystem.NETWORK, "java v", t);
        PELog.wOnce(PESubsystem.NETWORK, "java-key", "java wOnce", t);
    }

    /** Java resolution of wOnceInDebug. */
    static void wOnceInDebug(String msg) {
        PELog.wOnceInDebug(PESubsystem.IAM, "java-in-debug", msg, null);
    }
}
