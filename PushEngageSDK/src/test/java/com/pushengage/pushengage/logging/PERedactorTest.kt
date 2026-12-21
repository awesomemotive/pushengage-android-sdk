package com.pushengage.pushengage.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PERedactorTest {

    private val token = "cBKzP4CoSpqxZHD5aDZlGv:APA91bHMWdjoIJOwWWUWn5nH4ys6nk-zMoppltS9Kim79fuZpxw84Bdan6v4Wam-3iNqnZMzfwsrgKumAkYj0eQvZ_PouhWfBm-xZXwKywzvnqjzotRKkp8"

    @Test
    fun fcmToken_isMasked() {
        assertEquals("token=<fcm-token>", PERedactor.redact("token=$token"))
    }

    @Test
    fun urlEncodedFcmToken_isMasked() {
        val encoded = token.replace(":", "%3A")
        assertEquals("https://x/y?token=<fcm-token>&a=1", PERedactor.redact("https://x/y?token=$encoded&a=1"))
    }

    @Test
    fun bareLegacyFcmToken_isMasked() {
        val legacy = token.substringAfter(':')
        assertEquals("legacy <fcm-token> end", PERedactor.redact("legacy $legacy end"))
    }

    @Test
    fun subscriberHash_isMasked_butUuidAppIdIsKept() {
        val hash = "a".repeat(40)
        val appId = "3ca8257d-1f40-41e0-88bc-ea28dc6495ef"
        assertEquals("hash=<hash> site=$appId", PERedactor.redact("hash=$hash site=$appId"))
    }

    @Test
    fun hexHash_afterUnderscore_isMasked() {
        val hash = "0123456789abcdef".repeat(2)
        assertEquals("sub_<hash>", PERedactor.redact("sub_$hash"))
    }

    @Test
    fun hexHash_insideLongerAlphanumericRun_isUntouched() {
        val line = "x" + "a".repeat(40) + "z"
        assertEquals(line, PERedactor.redact(line))
    }

    @Test
    fun emailAndInternationalPhone_areMasked() {
        assertEquals("<email> <phone>", PERedactor.redact("jane.doe@example.com +91 98765 43210"))
    }

    @Test
    fun email_atEndOfSentence_andMultiLabelDomain_areMasked() {
        assertEquals("Sent to <email>.", PERedactor.redact("Sent to jane@example.com."))
        assertEquals("(<email>)", PERedactor.redact("(a.b+c@mail.example.co.uk)"))
    }

    @Test
    fun plusInsideQueryString_isNotAPhone() {
        val line = "https://x/y?q=a+1234567890&r=s"
        assertEquals(line, PERedactor.redact(line))
        assertEquals("phone <phone>", PERedactor.redact("phone +91 98765 43210"))
    }

    @Test
    fun timestampsAndHttpStatuses_areUntouched() {
        val line = "<-- 404 https://x/y (774ms) version=1790247697000"
        assertEquals(line, PERedactor.redact(line))
    }

    @Test
    fun benignTechnicalText_isUntouched() {
        listOf(
            "https://clients-api.pushengage.com/p/v1/subscriber/add?swv=1.0.1&bv=34&geo=true",
            "https://x/y/sites/3ca8257d-1f40-41e0-88bc-ea28dc6495ef/config?ts=1790247697000&b=a+b",
            "PushEngage SDK 1.0.1 initialised",
            "at 2026-10-27T12:00:00+05:30 and 2026-10-27T06:30:00.000Z",
            "HTTP/1.1 200 OK",
            "<-- 503 Service Unavailable https://x/y (12ms, 0-byte body)",
            "scheduled at 1790247697000 (epoch ms), retry in 3600000",
            "App ID 3ca8257d-1f40-41e0-88bc-ea28dc6495ef is not registered",
        ).forEach { assertEquals(it, PERedactor.redact(it)) }
    }

    @Test
    fun sensitiveJsonFields_areMasked() {
        val json = """{"device_token_hash":"abc","subscription":{"endpoint":"tok"},"site_id":0}"""
        assertEquals(
            """{"device_token_hash":"<redacted>","subscription":{"endpoint":"<redacted>"},"site_id":0}""",
            PERedactor.redact(json)
        )
    }

    @Test
    fun escapedJson_isMasked() {
        assertEquals("""{\"device_token\":\"<redacted>\"}""", PERedactor.redact("""{\"device_token\":\"abc\"}"""))
    }

    @Test
    fun escapedQuoteInsideValue_masksWholeValue() {
        assertEquals("""{"token":"<redacted>","x":1}""", PERedactor.redact("""{"token":"ab\"cd","x":1}"""))
    }

    @Test
    fun additionalSecretFieldNames_areMasked_caseInsensitively() {
        listOf("PartitionKey", "partition_key", "api_key", "apikey", "authorization", "subscriber_id", "Token", "API_KEY", "profile_id", "Profile_ID")
            .forEach { name ->
                assertEquals("""{"$name":"<redacted>"}""", PERedactor.redact("""{"$name" : "secret-value"}"""))
            }
    }

    // ---- personal fields, masked by name (issue #65) ----

    @Test
    fun attributeBodyFromIssue65_phoneWithoutPlus_dobAndLastName_areMasked() {
        val body = """{"email":"qa.test@example.com","phone":"15550001111","dob":"1990-01-01","last_name":"Tester"}"""
        assertEquals(
            """{"email":"<email>","phone":"<redacted>","dob":"<redacted>","last_name":"<redacted>"}""",
            PERedactor.redact(body)
        )
    }

    @Test
    fun identifyBody_firstNameIsMasked() {
        assertEquals(
            """{"first_name":"<redacted>","profile_id":"<redacted>"}""",
            PERedactor.redact("""{"first_name":"QA","profile_id":"user_42"}""")
        )
    }

    @Test
    fun personalFieldNames_areMasked_caseInsensitively_withSpacing() {
        listOf(
            "first_name", "firstName", "last_name", "LastName", "full_name", "fullname",
            "email", "email_address", "phone", "PHONE", "phone_number", "phoneNumber", "mobile",
            "mobile_number", "mobileNumber", "dob", "DOB", "date_of_birth", "dateOfBirth", "birthday", "birth_date",
            "birthdate", "gender",
        ).forEach { name ->
            assertEquals(name, """{"$name":"<redacted>"}""", PERedactor.redact("""{"$name" : "Jane 15550001111"}"""))
        }
    }

    @Test
    fun personalFieldWithNumberValue_isMasked() {
        assertEquals(
            """{"phone":"<redacted>","dob":"<redacted>","mobile":"<redacted>","count":3}""",
            PERedactor.redact("""{"phone":15550001111,"dob":19900101,"mobile": -1.5e3,"count":3}""")
        )
    }

    @Test
    fun personalFieldInEscapedJson_isMasked() {
        assertEquals(
            """{\"phone\":\"<redacted>\",\"dob\":\"<redacted>\",\"plan\":\"gold\"}""",
            PERedactor.redact("""{\"phone\":\"15550001111\",\"dob\":19900101,\"plan\":\"gold\"}""")
        )
    }

    @Test
    fun personalFieldAlreadyMaskedByPattern_keepsItsPlaceholder_otherwiseWholeValueIsMasked() {
        assertEquals("""{"phone":"<phone>"}""", PERedactor.redact("""{"phone":"+15550001111"}"""))
        assertEquals("""{"email":"<email>"}""", PERedactor.redact("""{"email":"jane@example.com"}"""))
        // Not email-shaped, or only partly caught by the patterns: the field name still masks it.
        assertEquals("""{"email":"<redacted>"}""", PERedactor.redact("""{"email":"jane at example"}"""))
        assertEquals("""{"phone":"<redacted>"}""", PERedactor.redact("""{"phone":"+1 555 000 1111 ext 5"}"""))
    }

    @Test
    fun nonPersonalFieldsAndCustomAttributes_stayReadable() {
        listOf(
            // Goal and dynamic-segment names, IAM analytics buttons: product data, not people.
            """{"name":"revenue","count":1,"value":9.99}""",
            """{"segment":[{"name":"vip","duration":7}]}""",
            """{"campaign_id":"c1","impression":1,"click":1,"btn_id":"b1","btn_text":"Shop now","btn_type":"cta"}""",
            // Custom attributes and the location fields.
            """{"plan":"gold","city":"Pune","country":"IN","language":"en","zip":"411001"}""",
            // Only an exact field name masks; null and booleans carry no personal data.
            """{"home_phone_count":2,"phone_verified":true,"phone":null,"dob":false,"device":"mobile"}""",
            // A field name as a value (IAM audience rules) is not a field.
            """{"field":"first_name","operator":"eq","value":"x"}""",
        ).forEach { assertEquals(it, PERedactor.redact(it)) }
    }

    @Test
    fun subscriberIdInUrlPath_isMasked() {
        val base = "https://clients-api.pushengage.com/p/v1"
        assertEquals("PUT $base/subscriber/<id>?swv=1.0.1", PERedactor.redact("PUT $base/subscriber/Zx9_abc-123?swv=1.0.1"))
        assertEquals("GET $base/subscriber/<id>", PERedactor.redact("GET $base/subscriber/Zx9_abc-123"))
        assertEquals("GET $base/subscriber/<id>/attributes", PERedactor.redact("GET $base/subscriber/Zx9_abc-123/attributes"))
        assertEquals("DELETE $base/subscriber/<id>/fields", PERedactor.redact("DELETE $base/subscriber/Zx9_abc-123/fields"))
        assertEquals("GET $base/subscriber/check/<id>", PERedactor.redact("GET $base/subscriber/check/Zx9_abc-123"))
        assertEquals("<-- 404 $base/subscriber/<id> (12ms)", PERedactor.redact("<-- 404 $base/subscriber/Zx9_abc-123 (12ms)"))
    }

    @Test
    fun fixedSubscriberEndpoints_areUntouched() {
        val base = "https://clients-api.pushengage.com/p/v1/subscriber"
        listOf(
            "$base/add?swv=1.0.1", "$base/upgrade", "$base/check", "$base/check?x=1", "$base/check/",
            "$base/updatetriggerstatus", "$base/updatesubscriberstatus", "$base/profile-id/add",
            "$base/segments/add", "$base/segments/remove", "$base/dynamicSegments/add",
            "$base/segments/segmentHashArray",
        ).forEach { assertEquals(it, PERedactor.redact(it)) }
    }

    @Test
    fun authorizationHeader_isMasked() {
        assertEquals("Authorization: <redacted>", PERedactor.redact("Authorization: Bearer abc.def.ghi"))
    }

    @Test
    fun longInput_isTruncated() {
        val out = PERedactor.redact("y".repeat(20_000))
        assertEquals("y".repeat(16_384) + "…(+3616 chars truncated)", out)
    }

    @Test(timeout = 5_000)
    fun pathologicalInputs_redactInLinearTime() {
        val inputs = listOf(
            "x".repeat(50_000),
            "A".repeat(50_000),                       // token-like run with no ':APA91b'
            "a".repeat(25_000) + ":APA91" + "b".repeat(25_000),
            "a.".repeat(25_000) + "@" + "b-".repeat(10_000),  // email-like run
            "a".repeat(25_000) + "@" + "b".repeat(25_000),
            "+1" + " ".repeat(50_000),
            "\"token\"" + " ".repeat(50_000),
            // Just under the input cap, so the patterns themselves see the whole run.
            "x".repeat(16_000),
            "a".repeat(8_000) + ":APA91" + "b".repeat(8_000),
            "a.".repeat(4_000) + "@" + "b-".repeat(4_000),
            "a".repeat(8_000) + "@" + "b".repeat(8_000),
            "@a".repeat(8_000),
            "+1 ".repeat(5_000),
            "\"phone\":\"" + "a".repeat(16_000),       // unterminated personal-field string
            "\"phone\":" + "1".repeat(16_000),
            "\"phone\":\"\\\\\"".repeat(1_500),
            "\\\"dob\\\":\\\"" + "\\".repeat(16_000),
            "\"first_name\"" + " ".repeat(16_000),
        )
        PERedactor.redact("warm up the patterns")
        for (input in inputs) {
            val start = System.nanoTime()
            PERedactor.redact(input)
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("took ${ms}ms for input starting ${input.take(8)}", ms < 500)
        }
    }

    @Test
    fun hashQueryParameters_areMasked_otherParametersKept() {
        assertEquals(
            "https://x/notification/click?device_token_hash=<redacted>&tag=t1&action=",
            PERedactor.redact("https://x/notification/click?device_token_hash=Zx9_abc-123&tag=t1&action=")
        )
        assertEquals("GET /v?tag=t&hash=<redacted> HTTP", PERedactor.redact("GET /v?tag=t&hash=abc HTTP"))
        // Not a query parameter: left to the other patterns.
        assertEquals("hash=abc", PERedactor.redact("hash=abc"))
        // Already masked by the FCM-token pattern: kept as <fcm-token>.
        assertEquals("/y?hash=<fcm-token>", PERedactor.redact("/y?hash=$token"))
    }

    // ---- urlForLog ----

    @Test
    fun urlForLog_dropsQueryFragmentAndUserinfo() {
        val url = "https://user:secret@cdn.example.com:8443/img/a.png?sig=abc&token=t#frag"
        assertEquals("https://cdn.example.com:8443/img/a.png", PERedactor.urlForLog(url, hostOnly = false))
        assertEquals("https://cdn.example.com", PERedactor.urlForLog(url, hostOnly = true))
    }

    @Test
    fun urlForLog_keepsAPlainUrl_andHandlesNoSchemeAndIpv6() {
        assertEquals("https://example.com/path", PERedactor.urlForLog("https://example.com/path", false))
        assertEquals("example.com/landing", PERedactor.urlForLog("example.com/landing?utm=1", false))
        assertEquals("example.com", PERedactor.urlForLog("me@example.com/landing", true))
        assertEquals("http://[::1]", PERedactor.urlForLog("http://[::1]:8080/x", true))
        assertEquals("intent://scan", PERedactor.urlForLog("intent://scan/#Intent;scheme=zxing;end", true))
    }

    @Test
    fun urlForLog_isCapped() {
        val out = PERedactor.urlForLog("https://example.com/" + "a".repeat(500), false)
        assertEquals(PERedactor.MAX_URL + 1, out.length)
        assertTrue(out.endsWith("…"))
    }

    @Test
    fun urlForLog_malformedInput_neverThrows() {
        val inputs = listOf(
            null, "", "?", "#", "://", "@", "[", "]", "[::1", "https://", "https://@", "https://[",
            "a@b@c", ":::", "\u0000", "https://h/\uFFFF?x", " ", "javascript:alert(1)", "\n\r"
        )
        for (input in inputs) {
            PERedactor.urlForLog(input, hostOnly = true)
            PERedactor.urlForLog(input, hostOnly = false)
        }
        assertEquals("", PERedactor.urlForLog(null, true))
        assertEquals("https://", PERedactor.urlForLog("https://user@", true))
    }
}
