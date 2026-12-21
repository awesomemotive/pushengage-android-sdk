package com.pushengage.pushengage.iam

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import com.pushengage.pushengage.iam.action.IAMActionHandler
import com.pushengage.pushengage.iam.model.IAMMessage
import com.pushengage.pushengage.iam.model.IAMMessageResponse
import com.pushengage.pushengage.iam.network.IAMJson
import com.pushengage.pushengage.iam.repository.IAMRepository
import com.pushengage.pushengage.iam.rules.IAMDevicePropertiesManager
import com.pushengage.pushengage.iam.rules.IAMRulesEngine
import com.pushengage.pushengage.iam.util.IAMWebViewUtil
import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PELogLevel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * WARN prints by default in production and reaches the host's log handler, so a healthy
 * campaign must never produce one. Feeds the reference campaigns of the backend contract
 * (docs/plans/2026-07-10-iam-sdk-flow-and-backend-contract.md, Appendix A.1–A.5, read
 * from the doc so the fixtures cannot drift from it) through the path a sync takes:
 * store, eligibility, trigger matching, every button action, HTML preparation. Then
 * content from a newer backend (a match mode or an action type this SDK does not know):
 * forward compatibility, not a fault, so not WARN either.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IAMHealthyCampaignLoggingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var originalFlags = 0
    private lateinit var repository: IAMRepository
    private lateinit var engine: IAMRulesEngine
    /** Each reference campaign's `trigger.parameters`, by campaign id (not part of the stored model). */
    private val triggerParams = mutableMapOf<String, Map<String, String>>()

    @Before
    fun setUp() {
        IAMTestDb.clearIamTables(context)
        IAMDevicePropertiesManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        originalFlags = context.applicationInfo.flags
        context.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_DEBUGGABLE
        ShadowLog.clear()
        ShadowLog.setLoggable(PELog.TAG, Log.INFO) // no setprop override
        PELog.resetForTest()
        PELog.init(context)
        // Every lambda runs; WARN and ERROR are what is asserted.
        PELog.setLevel(PELogLevel.VERBOSE)
        repository = IAMRepository.getInstance(context)
        engine = IAMRulesEngine.create(context, repository)
    }

    @After
    fun tearDown() {
        context.applicationInfo.flags = originalFlags
        IAMTestDb.clearIamTables(context)
        PELog.resetForTest()
    }

    @Test
    fun appendixACampaigns_printNoWarnOrError_inADebuggableApp() {
        val campaigns = appendixA()
        assertEquals("Appendix A.1–A.5", 5, campaigns.size)
        store(campaigns)

        for (response in campaigns) {
            val message = repository.getMessageById(response.id)
            assertNotNull("stored: ${response.id}", message)
            exercise(message!!, response)
            assertTrue("eligible: ${response.id}: ${recent()}", engine.isEligibleForDisplay(message))
        }
        assertNoWarnOrError()
        // The pipeline did log, so an empty WARN/ERROR list is not just silence.
        assertTrue(sdkLines().any { it.type == Log.VERBOSE || it.type == Log.DEBUG })
    }

    @Test
    fun appendixACampaign_targetedAtAndroid_printsNoWarnOrError() {
        // §3: platform is matched exactly, case-sensitively, against "Android".
        val audience = """{"match":"any","groups":[{"match":"all","conditions":
            [{"field":"platform","op":"in","value":["Android"]}]}]}"""
        val response = withField(appendixA()[1], "audience", audience)
        store(listOf(response))
        val message = repository.getMessageById(response.id)!!
        exercise(message, response)
        assertTrue(recent(), engine.isEligibleForDisplay(message))
        assertNoWarnOrError()
    }

    @Test
    fun contentFromANewerBackend_isNotAWarning() {
        val base = appendixA()[1]
        val futureAudience = withField(base, "audience", """{"match":"most","groups":[{"conditions":
            [{"field":"platform","op":"in","value":["Android"]}]}]}""", id = "future-audience")
        val futureGroup = withField(base, "audience", """{"match":"any","groups":[{"match":"most","conditions":
            [{"field":"platform","op":"in","value":["Android"]}]}]}""", id = "future-group")
        val futureTrigger = withField(base, "trigger", """{"type":"custom","event":"center_message","match":"most",
            "conditions":[{"field":"plan","op":"eq","value":"pro"}]}""", id = "future-trigger")
        store(listOf(futureAudience, futureGroup, futureTrigger))

        // Not shown (fail closed on what it cannot evaluate), but not a WARN.
        assertFalse(engine.isEligibleForDisplay(repository.getMessageById("future-audience")!!))
        assertFalse(engine.isEligibleForDisplay(repository.getMessageById("future-group")!!))
        assertFalse(engine.matchesTriggerConditions(repository.getMessageById("future-trigger")!!, mapOf("plan" to "pro")))
        // An action type added later: the tap does nothing, the SDK says so at DEBUG.
        assertNull(IAMActionHandler.createActionFromJson(JSONObject("""{"type":"share_sheet","label":"Share"}""")))

        assertNoWarnOrError()
        assertTrue(recent(), sdkLines().any { it.type == Log.DEBUG && it.msg.contains("'share_sheet'") })
        assertTrue(recent(), sdkLines().any { it.type == Log.DEBUG && it.msg.contains("unknown audience match mode") })
    }

    // ---- helpers ----

    private fun exercise(message: IAMMessage, response: IAMMessageResponse) {
        // What the app passes to triggerIAMEvent: the reference campaign's own parameters.
        val params = triggerParams[response.id] ?: emptyMap()
        assertTrue("trigger with its parameters: ${message.id}", engine.matchesTriggerConditions(message, params))
        engine.matchesTriggerConditions(message, null)
        val actions = JSONObject(message.actionsJson ?: "{}")
        assertTrue("has actions: ${message.id}", actions.length() > 0)
        for (key in actions.keys()) {
            assertNotNull("action $key of ${message.id}", IAMActionHandler.createActionFromJson(actions.getJSONObject(key)))
        }
        IAMWebViewUtil.prepareHtmlContent(message.htmlContent)
    }

    private fun store(campaigns: List<IAMMessageResponse>) {
        val stored = CountDownLatch(1)
        var ok = false
        repository.replaceAllMessages(campaigns) { success -> ok = success; stored.countDown() }
        assertTrue(stored.await(5, TimeUnit.SECONDS))
        assertTrue("campaigns stored", ok)
    }

    /**
     * The five reference campaigns: each section's `json` config plus its `html` block as
     * `htmlContent`, with the start/end dates the reference provider sets (now, now + 30 days; the start a
     * day back here).
     */
    private fun appendixA(): List<IAMMessageResponse> {
        val doc = File("../docs/plans/2026-07-10-iam-sdk-flow-and-backend-contract.md")
        assertTrue("contract doc not found from ${File("").absolutePath}", doc.isFile)
        val appendix = doc.readText().substringAfter("## Appendix A")
        val sections = appendix.split(Regex("""(?m)^### A\.\d""")).drop(1)
        val now = Instant.now()
        return sections.map { section ->
            val config = JsonParser.parseString(fenced(section, "json")).asJsonObject
            val parameters = config.getAsJsonObject("trigger").getAsJsonObject("parameters")
            triggerParams[config.get("id").asString] =
                parameters?.entrySet()?.associate { it.key to it.value.asString } ?: emptyMap()
            config.addProperty("htmlContent", fenced(section, "html"))
            // A day back, not "now": Robolectric's clock (what the SDK reads) is not java.time's.
            config.addProperty("startDate", now.minus(1, ChronoUnit.DAYS).toString())
            config.addProperty("endDate", now.plus(30, ChronoUnit.DAYS).toString())
            IAMJson.gson.fromJson(config, IAMMessageResponse::class.java)
        }
    }

    private fun fenced(section: String, lang: String): String =
        Regex("""(?s)```$lang\n(.*?)\n```""").find(section)?.groupValues?.get(1)
            ?: throw AssertionError("no ```$lang block in: ${section.take(80)}")

    private fun withField(base: IAMMessageResponse, field: String, json: String, id: String = base.id): IAMMessageResponse {
        val tree = IAMJson.gson.toJsonTree(base).asJsonObject
        tree.add(field, JsonParser.parseString(json))
        tree.addProperty("id", id)
        return IAMJson.gson.fromJson(tree, IAMMessageResponse::class.java)
    }

    private fun recent() = sdkLines().takeLast(12).joinToString("\n") { "${it.type} ${it.msg}" }

    private fun sdkLines() = ShadowLog.getLogs().filter { it.tag == PELog.TAG }

    private fun assertNoWarnOrError() {
        val bad = sdkLines().filter { it.type >= Log.WARN }.map { it.msg }
        assertTrue("WARN/ERROR from healthy or forward-compatible campaigns:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
