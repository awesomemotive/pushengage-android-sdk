package com.pushengage.pushengage.logging

/**
 * Masks values that must never reach logcat or a host log handler: FCM tokens (plain,
 * URL-encoded and legacy bare form), subscriber hashes and IDs in `/subscriber/<id>` paths, emails, international phone numbers,
 * credential headers, token-bearing JSON fields (plain or escaped; `profile_id` too, the
 * host's own user ID), personal JSON fields by name (phone, dob, names, gender: see
 * [PERSONAL_FIELDS]) and hash query parameters. App IDs (UUIDs) are kept because error messages need them. Deliberately conservative:
 * a plain run of digits (timestamps, HTTP statuses) is left alone.
 *
 * Runs on the caller's thread, often the main thread, so every pattern is
 * linear-time: each one is anchored by a lookbehind so a match can only start at
 * the beginning of a run, and its repeats are possessive so a failed match never
 * backtracks through the run. Input is also capped at [MAX_INPUT] characters.
 */
internal object PERedactor {
    /** Longest input redacted; the rest is dropped and replaced by a count. */
    const val MAX_INPUT = 16_384

    private val fcmToken = Regex("""(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{10,}+(?::|%3[Aa])APA91b[A-Za-z0-9_-]+""")
    private val legacyFcmToken = Regex("""\bAPA91b[A-Za-z0-9_-]{20,}+""")
    private val hexHash = Regex("""(?<![A-Za-z0-9])[a-fA-F0-9]{32,}+(?![A-Za-z0-9])""")

    // The domain is "(label.)+ tld" with a backtracking outer repeat so a trailing
    // sentence dot is not swallowed; each label is possessive, so backtracking is
    // one step per label, not per character.
    private val email = Regex("""(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]++@(?:[A-Za-z0-9-]++\.)+[A-Za-z]{2,}+""")

    // A '+' after a letter, digit, '=' or '&' is a query-string space or a
    // timezone offset (2026-10-27T12:00:00+05:30), not the start of a phone number.
    private val intlPhone = Regex("""(?<![A-Za-z0-9=&])\+\d[\d\s().-]{7,}\d""")
    private val credentialHeader = Regex("""(?i)\b(authorization|x-api-key|api[_-]?key)\s*+:\s*+\S.*""")

    private const val SECRET_FIELDS =
        "device_token_hash|device_token|subscriber_hash|subscriber_id|profile_id|endpoint|token|hash|" +
            "partitionkey|partition_key|api_key|apikey|authorization"

    /** `"name": "value"`; the value may contain escaped quotes (`\"`). */
    private val jsonSecret = Regex("""(?i)"($SECRET_FIELDS)"\s*+:\s*+"(?:[^"\\]|\\.)*+"""")

    /**
     * The same field inside a JSON string that was itself serialised into JSON:
     * `{\"name\":\"value\"}`. The value ends at the first `\"` that is not part of
     * a doubly-escaped quote (`\\\"`).
     */
    private val escapedJsonSecret =
        Regex("""(?i)\\"($SECRET_FIELDS)\\"\s*+:\s*+\\"(?:[^"\\]|\\\\\\"|\\[^"])*+\\"""")

    /**
     * Personal subscriber fields, masked by name because their values have no shape a
     * pattern can trust: a phone without `+` is a plain run of digits, a date of birth
     * looks like any date, a name like any word. The list is the SDK's own personal set
     * (`identify()` / `logout()` defaults: first_name, last_name, email, phone, gender,
     * dob) plus the common spellings apps use for them as custom attributes; matched as
     * the whole key, ignoring case.
     *
     * Deliberately not every attribute value: custom attributes (plan, tier, city, …) and
     * other keys stay readable, because seeing what was sent is the point of VERBOSE. Bare
     * `name` is not in the list either: the SDK sends it for goal names, dynamic-segment
     * names and error logs, which are product data and needed to debug those calls.
     */
    private const val PERSONAL_FIELDS =
        "first_?name|last_?name|full_?name|email(?:_address)?+|phone(?:_?number)?+|mobile(?:_?number)?+|" +
            "dob|date_?of_?birth|birth_?date|birthday|gender"

    /**
     * A value already replaced whole by [email] or [intlPhone] keeps its more telling
     * placeholder; anything else (a string or a number) is masked whole. `null` and
     * booleans are left: they carry nothing personal.
     */
    private val jsonPersonal = Regex(
        """(?i)"($PERSONAL_FIELDS)"\s*+:\s*+(?!"<(?:email|phone)>")(?:"(?:[^"\\]|\\.)*+"|-?+\d[\d.eE+-]*+)"""
    )
    private val escapedJsonPersonal = Regex(
        """(?i)\\"($PERSONAL_FIELDS)\\"\s*+:\s*+(?!\\"<(?:email|phone)>\\")""" +
            """(?:\\"(?:[^"\\]|\\\\\\"|\\[^"])*+\\"|-?+\d[\d.eE+-]*+)"""
    )

    /**
     * `/subscriber/<id>` and `/subscriber/check/<id>`, followed by anything
     * (`/attributes`, `?swv=`). The fixed endpoints under `/subscriber/`
     * (RestClient.ApiInterface) are excluded by name.
     */
    private val subscriberPath = Regex(
        """/subscriber/(check/)?+(?!(?:add|upgrade|check|updatetriggerstatus|updatesubscriberstatus|""" +
            """profile-id|segments|dynamicSegments)(?:[/?#\s"']|$))[^/?#\s"']++"""
    )

    /**
     * The hash-carrying query parameters (`notification/click`, `notification/view`
     * send `?device_token_hash=<hash>`): the hash need not be hex, so [hexHash] alone
     * does not catch it, and URL lines are printed at DEBUG. A value already masked by
     * an earlier pattern (`<…>`) is left as it is.
     */
    private val querySecret =
        Regex("""(?i)([?&](?:device_token_hash|device_hash|subscriber_hash|subscriber_id|hash)=)(?!<)[^&#\s"']++""")

    /** Longest URL [urlForLog] returns. */
    const val MAX_URL = 200

    /**
     * A campaign- or payload-supplied URL made safe to log: the query and fragment (where
     * links carry tokens and signed-CDN credentials) and any `user:password@` are dropped,
     * and the result is capped at [MAX_URL] characters. With [hostOnly], only
     * `scheme://host` is kept (no port, no path). Plain string handling, no
     * android.net.Uri, so it behaves the same on every API level. Never throws: `null` gives
     * "", and input it cannot take apart gives "<url>".
     */
    @JvmStatic
    fun urlForLog(url: String?, hostOnly: Boolean): String {
        if (url == null) return ""
        return try {
            val noQuery = url.substringBefore('?').substringBefore('#').trim()
            val schemeEnd = noQuery.indexOf("://")
            val scheme = if (schemeEnd > 0) noQuery.substring(0, schemeEnd) + "://" else ""
            val rest = if (schemeEnd > 0) noQuery.substring(schemeEnd + 3) else noQuery
            val authorityEnd = rest.indexOf('/').let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd).substringAfterLast('@')
            val out = if (hostOnly) {
                val host = if (authority.startsWith("[")) {
                    authority.substringBefore(']') + (if (authority.contains(']')) "]" else "")
                } else {
                    authority.substringBefore(':')
                }
                scheme + host
            } else {
                scheme + authority + rest.substring(authorityEnd)
            }
            if (out.length > MAX_URL) out.take(MAX_URL) + "…" else out
        } catch (_: Throwable) {
            "<url>"
        }
    }

    @JvmStatic
    fun redact(text: String): String {
        var out = if (text.length > MAX_INPUT) text.substring(0, MAX_INPUT) else text
        out = subscriberPath.replace(out) { "/subscriber/${it.groupValues[1]}<id>" }
        out = fcmToken.replace(out, "<fcm-token>")
        out = legacyFcmToken.replace(out, "<fcm-token>")
        out = querySecret.replace(out) { "${it.groupValues[1]}<redacted>" }
        out = jsonSecret.replace(out) { "\"${it.groupValues[1]}\":\"<redacted>\"" }
        out = escapedJsonSecret.replace(out) { "\\\"${it.groupValues[1]}\\\":\\\"<redacted>\\\"" }
        out = credentialHeader.replace(out) { "${it.groupValues[1]}: <redacted>" }
        out = hexHash.replace(out, "<hash>")
        out = email.replace(out, "<email>")
        out = intlPhone.replace(out, "<phone>")
        // After the patterns, so "email":"<email>" and "phone":"<phone>" keep their placeholders.
        out = jsonPersonal.replace(out) { "\"${it.groupValues[1]}\":\"<redacted>\"" }
        out = escapedJsonPersonal.replace(out) { "\\\"${it.groupValues[1]}\\\":\\\"<redacted>\\\"" }
        if (text.length > MAX_INPUT) out += "…(+${text.length - MAX_INPUT} chars truncated)"
        return out
    }
}
