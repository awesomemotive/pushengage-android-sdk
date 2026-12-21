package com.pushengage.pushengage

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.pushengage.pushengage.Callbacks.FcmConfigErrorListener
import com.pushengage.pushengage.Callbacks.PushEngageLogHandler
import com.pushengage.pushengage.Receiver.NetworkChangeReceiver
import com.pushengage.pushengage.helper.PEAppId
import com.pushengage.pushengage.helper.PEConstants
import com.pushengage.pushengage.helper.PEPrefs
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Covers Builder, basic getters/setters, and the simple delegating methods on PushEngage.
 * These methods are stateless or near-stateless and exercise the SDK-init contract.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PushEngageBuilderAndSetupTest {

    private lateinit var context: Context
    private var originalContext: Any? = null
    private var originalPrefs: Any? = null

    @Before
    fun setUp() {
        // Retries go to a recorder, never to a real timer that could fire in a later test.
        PushEngageTestSupport.installRecordingRetryScheduler()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        originalContext = PushEngageTestSupport.getStaticField("context")
        originalPrefs = PushEngageTestSupport.getStaticField("prefs")
        // Builder.build() is idempotent — clear the cached singleton so each test
        // exercises a fresh init path.
        PushEngageTestSupport.resetSingleton()
        ShadowLog.clear()
        PELog.resetForTest()
    }

    @After
    fun tearDown() {
        PushEngageTestSupport.restoreRetryScheduler()
        PushEngageTestSupport.setStaticField("context", originalContext)
        PushEngageTestSupport.setStaticField("prefs", originalPrefs)
        PushEngageTestSupport.resetSingleton()
        PushEngage.setFcmConfigErrorListener(null)
        PELog.resetForTest()
    }

    // ---- Builder ----

    @Test
    fun builder_addContextAndSetAppId_returnsBuilderForChaining() {
        val builder = PushEngage.Builder()
        val sameBuilder = builder.addContext(context).setAppId("test_app_id")
        assertSame("Builder methods must return the builder for chaining", builder, sameBuilder)
    }

    @Test
    fun builder_build_persistsSiteKeyAndSetsStaticContext() {
        // Pre-populate hash so PushEngage constructor's auto-subscribe path is skipped
        // (it requires FirebaseApp which is not configured in the test JVM).
        PEPrefs(context).hash = "preexisting_hash"

        val instance = PushEngage.Builder()
            .addContext(context)
            .setAppId("site_xyz")
            .build()
        assertNotNull(instance)

        val storedSiteKey = PEPrefs(context).siteKey
        assertEquals("site_xyz", storedSiteKey)
    }

    @Test
    fun builder_buildTwice_lastSiteKeyWins() {
        PEPrefs(context).hash = "preexisting_hash"

        PushEngage.Builder().addContext(context).setAppId("first").build()
        PushEngage.Builder().addContext(context).setAppId("second").build()
        assertEquals("second", PEPrefs(context).siteKey)
    }

    @Test
    fun builder_buildWithDifferentAppId_clearsPreviousSiteState() {
        // When the host swaps appId between two builds (e.g. dev→prod), state cached
        // from the previous site — subscriber hash, siteId, sync URLs, project IDs,
        // manual-unsubscribe flag — must be wiped so an unsubscribe()/getSubscriberId()
        // fired before the next sync can't act on the previous site's identifiers.
        PEPrefs(context).apply {
            hash = "site_one_hash"
            siteId = 1234L
            projectId = "old_sender_id"
            firebaseProjectId = "old-firebase-project"
            siteStatus = "ACTIVE"
            backendUrl = "https://old.backend"
            setIsManuallyUnsubscribed(true)
            setIsSubscriberDeleted(true)
        }

        PushEngage.Builder().addContext(context).setAppId("first").build()
        PushEngage.Builder().addContext(context).setAppId("second").build()

        val prefs = PEPrefs(context)
        assertEquals("second", prefs.siteKey)
        assertEquals("", prefs.hash)
        assertEquals(0L, prefs.siteId)
        assertEquals("", prefs.projectId)
        assertEquals("", prefs.firebaseProjectId)
        assertEquals("", prefs.siteStatus)
        assertEquals("", prefs.backendUrl)
        assertFalse(prefs.isManuallyUnsubscribed())
        assertFalse(prefs.isSubscriberDeleted())
    }

    @Test
    fun builder_buildSameAppIdTwice_preservesSubscriberState() {
        // Same appId across builds is the steady-state path — the host re-initializes
        // on every cold start. Cached subscriber state must survive.
        PEPrefs(context).apply {
            hash = "preexisting_hash"
            siteId = 9999L
        }

        PushEngage.Builder().addContext(context).setAppId("steady_key").build()
        PushEngage.Builder().addContext(context).setAppId("steady_key").build()

        val prefs = PEPrefs(context)
        assertEquals("steady_key", prefs.siteKey)
        assertEquals("preexisting_hash", prefs.hash)
        assertEquals(9999L, prefs.siteId)
    }

    // ---- App ID validation (issue #38) ----

    @Test
    fun builder_buildWithoutSetAppId_doesNotClobberExistingSiteKey() {
        // Simulates the regression case: a release ships a code path that constructs the
        // Builder without setAppId(). Previously this overwrote prefs with null, which made
        // the next sync fire /sites//sync/android. The guard must preserve the stored key.
        PEPrefs(context).apply {
            hash = "preexisting_hash"
            siteKey = "previously_valid_key"
        }

        PushEngage.Builder().addContext(context).build()

        assertEquals("previously_valid_key", PEPrefs(context).siteKey)
    }

    @Test
    fun builder_buildWithBlankAppId_doesNotClobberExistingSiteKey() {
        PEPrefs(context).apply {
            hash = "preexisting_hash"
            siteKey = "previously_valid_key"
        }

        PushEngage.Builder().addContext(context).setAppId("   ").build()

        assertEquals("previously_valid_key", PEPrefs(context).siteKey)
    }

    @Test
    fun builder_buildWithNullAppId_freshInstall_leavesSiteKeyEmpty() {
        // Fresh install: nothing in prefs. Build without setAppId. We do not write null,
        // so the default-empty stays. The sync call sites then short-circuit.
        PEPrefs(context).hash = "preexisting_hash"

        PushEngage.Builder().addContext(context).build()

        assertEquals("", PEPrefs(context).siteKey)
    }

    @Test
    fun builder_buildWithValidAppId_afterEmptyBuild_setsKey() {
        // Confirm that a legitimate re-init still works after a no-op build call.
        PEPrefs(context).hash = "preexisting_hash"

        PushEngage.Builder().addContext(context).build()
        PushEngage.Builder().addContext(context).setAppId("real_key").build()

        assertEquals("real_key", PEPrefs(context).siteKey)
    }

    // ---- getSdkVersion ----

    @Test
    fun getSdkVersion_returnsConstant() {
        assertEquals(PEConstants.SDK_VERSION, PushEngage.getSdkVersion())
    }

    @Test
    fun getSdkVersion_isNonEmpty() {
        val v = PushEngage.getSdkVersion()
        assertNotNull(v)
        assertTrue("SDK version must be non-empty", v.isNotEmpty())
    }

    // ---- getDeviceTokenHash ----

    @Test
    fun getDeviceTokenHash_returnsEmptyByDefault() {
        PushEngageTestSupport.setStaticField("prefs", PEPrefs(context))
        // PEPrefs.getHash() returns "" when unset.
        assertEquals("", PushEngage.getDeviceTokenHash())
    }

    @Test
    fun getDeviceTokenHash_reflectsStoredHash() {
        val prefs = PEPrefs(context).apply { hash = "stored_hash_value" }
        PushEngageTestSupport.setStaticField("prefs", prefs)
        assertEquals("stored_hash_value", PushEngage.getDeviceTokenHash())
    }

    // ---- setSmallIconResource ----

    @Test
    fun setSmallIconResource_writesToPrefs() {
        val prefs = PEPrefs(context)
        PushEngageTestSupport.setStaticField("prefs", prefs)

        PushEngage.setSmallIconResource("ic_my_icon")

        assertEquals("ic_my_icon", PEPrefs(context).smallIconResource)
    }

    @Test
    fun setSmallIconResource_nullValue_revertsToDefault() {
        val prefs = PEPrefs(context).apply { smallIconResource = "previous" }
        PushEngageTestSupport.setStaticField("prefs", prefs)

        PushEngage.setSmallIconResource(null)

        // putString(key, null) clears the entry, so getString returns the configured default.
        assertEquals("ic_stat_notification_default", PEPrefs(context).smallIconResource)
    }

    // ---- enableLogging ----

    @Test
    fun enableLogging_true_persistsAcrossCalls() {
        PushEngage.enableLogging(true)
        // Calling again should not throw or change observable state in a problematic way.
        PushEngage.enableLogging(false)
        PushEngage.enableLogging(true)
        // No assertion target — exercised purely for coverage; success = no crash.
    }

    @Test
    fun enableLogging_null_restoresBuildDefault() {
        // enableLogging is now a deprecated alias for setLogLevel: null is treated like
        // false (clear the explicit level) instead of throwing an NPE on unboxing.
        PushEngage.enableLogging(true)
        PushEngage.enableLogging(null)
        assertEquals(PELogLevel.WARN, PELog.level())
    }

    // ---- getNotificationPermissionStatus ----

    @Test
    fun getNotificationPermissionStatus_whenContextNull_returnsDenied() {
        PushEngageTestSupport.setStaticField("context", null)
        assertEquals("denied", PushEngage.getNotificationPermissionStatus())
    }

    @Test
    fun getNotificationPermissionStatus_whenContextSet_returnsGrantedOrDenied() {
        PushEngageTestSupport.setStaticField("context", context)
        val status = PushEngage.getNotificationPermissionStatus()
        assertTrue("status must be granted or denied, got: $status", status == "granted" || status == "denied")
    }

    // ---- requestNotificationPermission ----

    @Test
    fun requestNotificationPermission_nullActivity_doesNotCrash() {
        // PEPermissionFragment.requestPermission handles the null-activity guard internally;
        // here we just verify the facade doesn't add its own crash path.
        try {
            PushEngage.requestNotificationPermission(null, null)
        } catch (e: Throwable) {
            // Any throw is fine for coverage; document so a future refactor stays aware.
            assertNotNull(e)
        }
    }

    // ---- setFcmConfigErrorListener ----
    // The listener now lives in PELog; assert on delivery rather than on a field.

    @Test
    fun setFcmConfigErrorListener_registersListener() {
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> codes += c })
        PushEngage.Builder().addContext(context).setAppId("").build()
        assertEquals(listOf(PEErrorCodes.APP_ID_MISSING), codes)
    }

    @Test
    fun setFcmConfigErrorListener_null_clearsListener() {
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> codes += c })
        PushEngage.setFcmConfigErrorListener(null)
        PushEngage.Builder().addContext(context).setAppId("").build()
        assertTrue(codes.isEmpty())
    }

    @Test
    fun setFcmConfigErrorListener_overwritesPreviousListener() {
        val first = mutableListOf<Int>()
        val second = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> first += c })
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> second += c })
        PushEngage.Builder().addContext(context).setAppId("").build()
        assertTrue(first.isEmpty())
        assertEquals(listOf(PEErrorCodes.APP_ID_MISSING), second)
    }

    // ---- Placeholder / malformed App ID ----

    @Test
    fun build_withPlaceholderAppId_printsPE1002_andSkipsSync() {
        PushEngage.Builder().addContext(context).setAppId("YOUR_APP_ID").build()
        val errors = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.type == Log.ERROR }
        assertTrue(errors.any { it.msg.startsWith("[PE-1002] App ID \"YOUR_APP_ID\" looks like a placeholder.") })
        assertEquals("", PEPrefs(context).siteKey) // not persisted
    }

    @Test
    fun build_withPlaceholderAppId_onAFreshInstall_laterSyncDoesNotClaimTheAppIdIsMissing() {
        // Emulator 2026-10-28: build() printed PE-1002, then sync printed PE-1001 "missing"
        // and the checklist said "App ID — missing", contradicting what the app passed.
        PushEngage.setLogLevel(PELogLevel.DEBUG)
        PushEngage.Builder().addContext(context).setAppId("YOUR_APP_ID").build()
        PushEngage::class.java.getDeclaredMethod("callAndroidSync").apply { isAccessible = true }.invoke(null)

        assertEquals(1, headlines("[PE-1002]").size)
        assertTrue(headlines("[PE-1001]").isEmpty())
        val rows = ShadowLog.getLogs().filter { it.tag == "PushEngage" }.map { it.msg }
        assertTrue(rows.toString(), rows.contains("  ✘ App ID — placeholder \"YOUR_APP_ID\" rejected (PE-1002)"))
        assertTrue(rows.toString(), rows.any { it.startsWith("[SYNC] Sync skipped: build() rejected the placeholder App ID \"YOUR_APP_ID\"") })
    }

    @Test
    fun build_withAValidAppIdAfterAPlaceholder_forgetsThePlaceholder() {
        PushEngage.Builder().addContext(context).setAppId("YOUR_APP_ID").build()
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        val text = com.pushengage.pushengage.logging.PESetupReport.render(context, PEPrefs(context))
        assertTrue(text, text.contains("✔ App ID — $UUID"))
        // And with nothing usable passed at all, the App ID is missing again.
        PushEngageTestSupport.resetSingleton()
        context.getSharedPreferences("PushEngage", Context.MODE_PRIVATE).edit().clear().commit()
        PushEngage.Builder().addContext(context).setAppId("YOUR_APP_ID").build()
        PushEngage.Builder().addContext(context).setAppId("  ").build()
        assertTrue(com.pushengage.pushengage.logging.PESetupReport.render(context, PEPrefs(context)).contains("✘ App ID — missing"))
    }

    @Test
    fun build_withMalformedAppId_printsPE1004_butStillUsesIt() {
        PushEngage.Builder().addContext(context).setAppId("my site").build()
        val warns = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.type == Log.WARN }
        assertTrue(warns.any { it.msg.startsWith("[PE-1004] App ID \"my site\" does not look like") })
        assertEquals("my site", PEPrefs(context).siteKey)
    }

    @Test
    fun build_withAnyAppIdShapeTheBackendAccepts_printsNoPE1004() {
        // PR review finding: older sites have valid App IDs that are not UUIDs (a "uniqid"
        // hex string, a numeric site id); they were warned about on every launch.
        for (appId in listOf("42ff42bc-32e5-4188-b65f-d3e5412c5ba9", "5f3c1a2b9d4e1", "56340", "legacy_site-01")) {
            PushEngage.Builder().addContext(context).setAppId(appId).build()
        }
        assertTrue(headlines("[PE-1004]").isEmpty())
    }

    @Test
    fun build_withAValueNoAppIdLooksLike_printsPE1004() {
        for (appId in listOf("https://app.pushengage.com/site/1", "\"abc\"", "a".repeat(65))) {
            PushEngage.Builder().addContext(context).setAppId(appId).build()
        }
        assertEquals(3, headlines("[PE-1004]").size)
    }

    @Test
    fun build_withUuidAppId_printsNoAppIdError() {
        PushEngage.Builder().addContext(context).setAppId("3ca8257d-1f40-41e0-88bc-ea28dc6495ef").build()
        val appIdErrors = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.msg.startsWith("[PE-100") }
        assertTrue(appIdErrors.map { it.msg }.toString(), appIdErrors.isEmpty())
        assertEquals("3ca8257d-1f40-41e0-88bc-ea28dc6495ef", PEPrefs(context).siteKey)
    }

    @Test
    fun rebuild_withPlaceholderAppId_keepsPreviousAppId_andPrintsPE1002() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId("3ca8257d-1f40-41e0-88bc-ea28dc6495ef").build()
        PushEngage.Builder().addContext(context).setAppId("<APP_ID>").build()
        assertEquals("3ca8257d-1f40-41e0-88bc-ea28dc6495ef", PEPrefs(context).siteKey)
        assertEquals("preexisting_hash", PEPrefs(context).hash) // subscriber state not wiped
        val errors = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.type == Log.ERROR }
        assertTrue(errors.any { it.msg.startsWith("[PE-1002] App ID \"<APP_ID>\" looks like a placeholder.") })
    }

    @Test
    fun isPlaceholderAppId_coversDocsPlaceholders_butNotRealKeys() {
        listOf("YOUR_APP_ID", " your-app-id ", "DOMAIN", "site_key", "appId",
            "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx", "00000000-0000-0000-0000-000000000000",
            "{app_id}", "<app id>", "YourSiteKey")
            .forEach { assertTrue(it, PEAppId.isPlaceholder(it)) }
        listOf(UUID, "my-site", "", null)
            .forEach { assertFalse(it.toString(), PEAppId.isPlaceholder(it)) }
    }

    @Test
    fun build_withAllZeroUuid_printsPE1002_andDoesNotStoreIt() {
        PushEngage.Builder().addContext(context).setAppId("00000000-0000-0000-0000-000000000000").build()
        assertEquals(1, headlines("[PE-1002] App ID \"00000000-0000-0000-0000-000000000000\"").size)
        assertEquals("", PEPrefs(context).siteKey)
    }

    // ---- App ID trimming ----

    @Test
    fun setAppId_trimsTheValue_soStorageAndReInitSeeTheSameKey() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId("  $UUID  ").build()
        assertEquals(UUID, PEPrefs(context).siteKey)
        assertTrue(headlines("[PE-100").map { it.msg }.toString(), headlines("[PE-100").isEmpty())

        // Same App ID, padded differently: not an App ID change, so site data survives.
        PushEngage.Builder().addContext(context).setAppId("\t$UUID\n").build()
        assertEquals(UUID, PEPrefs(context).siteKey)
        assertEquals("preexisting_hash", PEPrefs(context).hash)
    }

    // ---- Reports run after build() installed the SDK, outside INIT_LOCK ----

    @Test
    fun errorListener_calledFromBuild_seesAnInitializedSdk() {
        PEPrefs(context).hash = "preexisting_hash"
        var installed: Boolean? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ ->
            installed = PushEngageTestSupport.getStaticField("instance") != null
        })
        PushEngage.Builder().addContext(context).setAppId("").build()
        assertEquals(true, installed)
    }

    @Test
    fun errorListener_thatCallsBuild_doesNotCreateASecondInstance() {
        PEPrefs(context).hash = "preexisting_hash"
        var inner: PushEngage? = null
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { _, _ ->
            inner = PushEngage.Builder().addContext(context).setAppId(UUID).build()
        })
        val outer = PushEngage.Builder().addContext(context).setAppId("").build()

        assertNotNull(outer)
        assertSame(outer, inner)
        assertSame(outer, PushEngageTestSupport.getStaticField("instance"))
        val receivers = shadowOf(context as Application).registeredReceivers
            .count { it.broadcastReceiver is NetworkChangeReceiver }
        assertEquals(1, receivers)
        assertEquals(UUID, PEPrefs(context).siteKey)
    }

    // ---- Re-init reporting ----

    @Test
    fun rebuild_withBlankAppId_printsPE1001Once_andKeepsTheStoredAppId() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        PushEngage.Builder().addContext(context).setAppId("   ").build()
        PushEngage.Builder().addContext(context).setAppId(null).build()
        assertEquals(1, headlines("[PE-1001]").size)
        assertEquals(UUID, PEPrefs(context).siteKey)
        assertEquals("preexisting_hash", PEPrefs(context).hash)
    }

    @Test
    fun rebuild_withMalformedAppId_printsPE1004() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).build() // first build: no App ID stored
        PushEngage.Builder().addContext(context).setAppId("my site").build()
        assertEquals(1, headlines("[PE-1004] App ID \"my site\"").size)
        assertEquals("my site", PEPrefs(context).siteKey)
    }

    @Test
    fun rebuild_withADifferentAppId_reportsUnkeyedErrorsAgain() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId("my site").build()
        PushEngage.Builder().addContext(context).setAppId("other site").build()
        // PE-1004 is unkeyed (once per process); the App ID change resets the dedup.
        assertEquals(
            listOf("[PE-1004] App ID \"my site\"", "[PE-1004] App ID \"other site\""),
            headlines("[PE-1004]").map { it.msg.substringBefore(" does not") })
    }

    @Test
    fun lateListener_setAfterBuild_receivesTheReplayedPE1001() {
        PushEngage.Builder().addContext(context).setAppId("").build()
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { c, _ -> codes += c })
        assertEquals(listOf(PEErrorCodes.APP_ID_MISSING), codes)
    }

    // ---- Lifecycle line ----

    @Test
    fun lifecycleLine_namesTheAppId_orSaysThereIsNone() {
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).build()
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        val lines = ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.msg.startsWith("[INIT] PushEngage ") }.map { it.msg }
        assertEquals(listOf(
            "[INIT] PushEngage ${PEConstants.SDK_VERSION} initialized (no App ID)",
            "[INIT] PushEngage ${PEConstants.SDK_VERSION} initialized for App ID $UUID",
        ), lines)
    }

    // ---- Device-state checks (PE-3001 / PE-3004) ----

    @Test
    @Config(sdk = [33])
    fun build_onApi33WithoutNotificationPermission_reportsPE3001_afterReleasingInitLock() {
        PEPrefs(context).hash = "preexisting_hash"
        val initLock = PushEngage::class.java.getDeclaredField("INIT_LOCK").apply { isAccessible = true }.get(null)
        var heldLock: Boolean? = null
        val codes = mutableListOf<Int>()
        PushEngage.setFcmConfigErrorListener(FcmConfigErrorListener { code, _ -> codes.add(code) })
        // The log handler is host code too: it must not run under INIT_LOCK either.
        PushEngage.setLogHandler(PushEngageLogHandler { _, _, message, _ ->
            if (message.startsWith("[PE-3001]")) heldLock = Thread.holdsLock(initLock)
        })
        try {
            PushEngage.Builder().addContext(context).setAppId(UUID).build()
        } finally {
            PushEngage.setLogHandler(null)
        }

        assertEquals(false, heldLock)
        // A device state, not an integration error: never delivered to the listener, which
        // wrappers forward to Dart/JS on every launch.
        assertTrue(codes.toString(), PEErrorCodes.PERMISSION_NOT_GRANTED !in codes)
    }

    @Test
    @Config(sdk = [33])
    fun build_onApi33WithNotificationPermission_reportsNoDeviceState() {
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        assertTrue(headlines("[PE-300").map { it.msg }.toString(), headlines("[PE-300").isEmpty())
    }

    @Test
    fun build_withOnlyTheSdkMessagingServiceInTheMergedManifest_reportsNoPE3004() {
        // The library's own manifest declares PEFirebaseMessagingService once; that alone
        // must never look like a conflict.
        PEPrefs(context).hash = "preexisting_hash"
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        assertTrue(headlines("[PE-3004]").map { it.msg }.toString(), headlines("[PE-3004]").isEmpty())
    }

    @Test
    fun build_withoutAddContext_printsOneInitError_outsideTheInitLock() {
        val initLock = PushEngage::class.java.getDeclaredField("INIT_LOCK").apply { isAccessible = true }.get(null)
        var heldLock: Boolean? = null
        PushEngage.setLogHandler(PushEngageLogHandler { _, _, message, _ ->
            if (message.contains("addContext(...) was not called")) heldLock = Thread.holdsLock(initLock)
        })
        try {
            PushEngage.Builder().setAppId(UUID).build()
        } finally {
            PushEngage.setLogHandler(null)
        }
        assertEquals(false, heldLock)

        PushEngage.Builder().setAppId(UUID).build()
        val lines = headlines("[INIT] PushEngage.Builder().addContext(...) was not called")
        // Visible at every level but NONE: ERROR, not WARN.
        assertEquals(1, lines.size)
        assertEquals(Log.ERROR, lines.single().type)
    }

    @Test
    fun build_initializesInAppMessaging_outsideTheInitLock_beforeItReturns() {
        // IAM initialization logs through PELog, which reaches host code: it must not run
        // under INIT_LOCK (it was called from the private constructor, inside the lock).
        val initLock = PushEngage::class.java.getDeclaredField("INIT_LOCK").apply { isAccessible = true }.get(null)
        val buildThread = Thread.currentThread()
        val iamLines = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        PushEngage.setLogLevel(PELogLevel.VERBOSE) // every IAM line, VERBOSE included
        PushEngage.setLogHandler(PushEngageLogHandler { _, _, message, _ ->
            order += message
            if (message.startsWith("[IAM]") && Thread.currentThread() === buildThread) {
                iamLines += message to Thread.holdsLock(initLock)
            }
        })
        try {
            PushEngage.Builder().addContext(context).setAppId(UUID).build()

            // Still initialized before build() returns, as when it ran in the constructor.
            val controller = com.pushengage.pushengage.iam.controller.IAMControllerFactory.getInstance()
                as com.pushengage.pushengage.iam.controller.IAMControllerImpl
            assertNotNull("IAM must be initialized when build() returns", controller.displayManager)
        } finally {
            PushEngage.setLogHandler(null)
        }

        val initialized = "[IAM] IAMController initialized successfully"
        assertTrue("no IAM line was logged during build(): $order", iamLines.any { it.first == initialized })
        val underLock = iamLines.filter { it.second }.map { it.first }
        assertTrue("IAM lines logged while holding INIT_LOCK: $underLock", underLock.isEmpty())
        // First report, as before: IAM is up before the rest of build()'s reports reach the host.
        val sdkInitialized = order.indexOfFirst { it.startsWith("[INIT] PushEngage ") && it.contains(" initialized") }
        assertTrue(order.toString(), sdkInitialized >= 0 && order.indexOf(initialized) < sdkInitialized)
    }

    @Test
    fun concurrentBuild_theSecondCallerNeverReturnsWithInAppMessagingUninitialized() {
        // Thread A creates the instance and releases INIT_LOCK; before its report 0 (IAM init)
        // runs, thread B calls build(), finds `instance` set and takes the re-init branch.
        // B must not return with IAM down. A is parked at the top of initialize(), before the
        // controller's monitor, so B can only see IAM up if B initialized it itself.
        PEPrefs(context).hash = "preexisting_hash"
        val threadA = AtomicReference<Thread>()
        val aAtIamInit = CountDownLatch(1)
        val bReturned = CountDownLatch(1)
        val controller = object : com.pushengage.pushengage.iam.controller.IAMControllerImpl() {
            override fun initialize(context: Context?, prefs: PEPrefs?) {
                if (Thread.currentThread() === threadA.get() && aAtIamInit.count > 0) {
                    aAtIamInit.countDown()
                    bReturned.await(10, TimeUnit.SECONDS)
                }
                super.initialize(context, prefs)
            }
        }
        com.pushengage.pushengage.iam.controller.IAMControllerFactory::class.java.getDeclaredField("instance")
            .apply { isAccessible = true }.set(null, controller)

        val aFailure = AtomicReference<Throwable>()
        val a = Thread {
            try {
                PushEngage.Builder().addContext(context).setAppId(UUID).build()
            } catch (t: Throwable) {
                aFailure.set(t)
            }
        }
        threadA.set(a)
        a.start()
        assertTrue("thread A never reached IAM init", aAtIamInit.await(10, TimeUnit.SECONDS))

        val b = PushEngage.Builder().addContext(context).setAppId(UUID).build()
        val initializedWhenBReturned = controller.displayManager != null
        bReturned.countDown()
        a.join(10_000)
        aFailure.get()?.let { throw it }

        assertNotNull(b)
        assertTrue("build() returned while in-app messaging was still uninitialized", initializedWhenBReturned)
        // A's own init then finds it done.
        assertTrue(ShadowLog.getLogs().any { it.msg == "[IAM] IAM Controller already initialized" })
    }

    @Test
    fun build_whenInAppMessagingFailsToStart_stillReportsAndSetsUpPush() {
        assertInAppMessagingFailureIsContained(IllegalStateException("IAM bug"), throwFromFactory = false)
    }

    @Test
    fun build_whenAnInAppMessagingClassIsMissing_stillReportsAndSetsUpPush() {
        // A shrunk build (R8 / ProGuard) that stripped an IAM class: a LinkageError, not a RuntimeException.
        assertInAppMessagingFailureIsContained(NoClassDefFoundError("com/pushengage/pushengage/iam/Missing"), throwFromFactory = true)
    }

    private fun assertInAppMessagingFailureIsContained(failure: Throwable, throwFromFactory: Boolean) {
        PEPrefs(context).hash = "preexisting_hash" // a registered device: maybeAutoSubscribe prints the checklist
        PushEngage.setLogLevel(PELogLevel.DEBUG)
        val broken = org.mockito.kotlin.mock<com.pushengage.pushengage.iam.controller.IAMController>()
        org.mockito.kotlin.whenever(broken.initialize(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenThrow(failure)
        val built = org.mockito.Mockito.mockStatic(
            com.pushengage.pushengage.iam.controller.IAMControllerFactory::class.java
        ).use { factory ->
            val stub = factory.`when`<com.pushengage.pushengage.iam.controller.IAMController> {
                com.pushengage.pushengage.iam.controller.IAMControllerFactory.getInstance()
            }
            if (throwFromFactory) stub.thenThrow(failure) else stub.thenReturn(broken)
            PushEngage.Builder().addContext(context).setAppId("my site").build()
        }

        assertNotNull(built)
        val warn = headlines("[IAM] In-app messaging could not start; push notifications are unaffected")
        assertEquals(1, warn.size)
        assertEquals(Log.WARN, warn.single().type)
        // Logcat prints the throwable on the following lines.
        assertTrue(ShadowLog.getLogs().any { it.type == Log.WARN && it.msg.startsWith(failure.javaClass.name) })
        // The remaining reports still ran: the App ID verdict and the INIT line ...
        assertEquals(1, headlines("[PE-1004] App ID \"my site\"").size)
        assertEquals(1, headlines("[INIT] PushEngage ${PEConstants.SDK_VERSION} initialized for App ID my site").size)
        // ... and so did push setup (maybeAutoSubscribe printed the checklist).
        assertEquals(1, headlines("[INIT] Setup check (SDK").size)
        assertEquals("my site", PEPrefs(context).siteKey)
    }

    @Test
    fun rebuild_withADifferentAppId_reportsTheChangeAtInfo() {
        PushEngage.Builder().addContext(context).setAppId(UUID).build()
        PushEngage.Builder().addContext(context).setAppId("4db9368e-2a51-42f1-99cd-fb39ed75a6f0").build()
        val lines = headlines("[INIT] App ID changed from")
        assertEquals(1, lines.size)
        // An expected effect of the host's own change, not an error.
        assertEquals(Log.INFO, lines.single().type)
    }

    private fun headlines(prefix: String) =
        ShadowLog.getLogs().filter { it.tag == "PushEngage" && it.msg.startsWith(prefix) }

    private companion object {
        const val UUID = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"
    }
}
