package com.pushengage.pushengage.helper

import java.util.Locale

/**
 * App ID shape checks shared by `PushEngage.Builder.build()`, `PushEngage.callAndroidSync()`
 * and `WeeklySyncDataWorker`. A separate object rather than statics on `PushEngage`, so a
 * worker test that mocks `PushEngage`'s statics still runs the real checks.
 */
internal object PEAppId {

    /**
     * Values a developer is likely to copy from docs or a sample without replacing them,
     * compared lower-cased and trimmed. Only obvious placeholders: a real App ID must
     * never match.
     */
    private val PLACEHOLDERS = setOf(
        "your_app_id", "your-app-id", "yourappid", "app_id", "appid", "site_key", "sitekey",
        "domain", "pushengage_app_id", "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
        "00000000-0000-0000-0000-000000000000",
    )

    /**
     * What the backend accepts as an App ID (`sites.site_key` is a VARCHAR(64)): a UUID on
     * current sites, a shorter "uniqid" hex string on older ones, or a legacy numeric site id.
     * Matches the web SDK server's own App ID rule.
     */
    private val APP_ID_SHAPE = Regex("^[A-Za-z0-9_-]{1,64}$")

    /**
     * True when [appId] is a value copied from docs without being replaced. Also used on
     * the stored App ID: an older SDK version persisted placeholders.
     */
    @JvmStatic
    fun isPlaceholder(appId: String?): Boolean {
        if (appId == null) return false
        val v = appId.trim().lowercase(Locale.US)
        return v in PLACEHOLDERS || v.startsWith("your") || v.startsWith("<") || v.startsWith("{")
    }

    /**
     * True when [appId], trimmed, could be a PushEngage App ID: 1-64 letters, digits, `-` or
     * `_`. Not a UUID check: older sites have valid App IDs in other shapes.
     */
    @JvmStatic
    fun hasAppIdShape(appId: String): Boolean = APP_ID_SHAPE.matches(appId.trim())

    /**
     * The placeholder the last `Builder.build()` of this process rejected (PE-1002), or
     * null. A rejected App ID is never stored, so on a fresh install the stored key stays
     * empty; without this, sync, the weekly worker and the setup checklist would call it
     * "missing" (PE-1001) right after build() said "placeholder". Process memory only.
     */
    @Volatile
    private var rejectedPlaceholder: String? = null

    /**
     * Records what `Builder.build()` was given: a placeholder is remembered (trimmed), any
     * other value (missing, or usable) forgets an earlier one, and an earlier sync rejection
     * ([recordSyncRejected]) is forgotten. Called under INIT_LOCK: it must not log.
     */
    @JvmStatic
    fun recordBuildVerdict(appId: String?) {
        rejectedPlaceholder = if (isPlaceholder(appId)) appId!!.trim() else null
        // A build() is a fresh start: its own sync goes out even for an App ID the server
        // rejected earlier in this process.
        rejectedBySync = null
    }

    /**
     * The placeholder build() rejected in this process, when it explains an empty stored
     * App ID ([storedAppId] blank); otherwise null.
     */
    @JvmStatic
    fun placeholderRejectedByBuild(storedAppId: String?): String? =
        if (storedAppId.isNullOrBlank()) rejectedPlaceholder else null

    /**
     * The App ID whose sync the server rejected with a configuration error in this process
     * (trimmed), or null. Process memory only: the next launch syncs and reports again.
     * Without it, `NetworkChangeReceiver` calls `subscribe()` on every connectivity change
     * while the device is unregistered, and each one re-sent a sync the server rejects.
     */
    @Volatile
    private var rejectedBySync: String? = null

    @JvmStatic
    fun recordSyncRejected(appId: String) {
        rejectedBySync = appId.trim()
    }

    /** True when the server rejected the sync for [appId] earlier in this process. */
    @JvmStatic
    fun isRejectedBySync(appId: String?): Boolean =
        appId != null && appId.trim() == rejectedBySync

    /** Forgets [recordSyncRejected]; for tests, which share one process. */
    @JvmStatic
    fun forgetSyncRejection() {
        rejectedBySync = null
    }
}
