package com.pushengage.pushengage.iam.util

import com.pushengage.pushengage.logging.PELog
import com.pushengage.pushengage.logging.PESubsystem

/**
 * Utility class for WebView operations in In-App Messaging
 */
internal object IAMWebViewUtil {

    /**
     * Prepares HTML content for WebView display
     *
     * @param htmlContent Original HTML content
     * @return Prepared HTML content
     */
    @JvmStatic
    fun prepareHtmlContent(htmlContent: String): String {
        if (htmlContent.isEmpty()) {
            PELog.wOnceInDebug(PESubsystem.IAM, "iam-html-empty", null) {
                "An in-app message campaign has no HTML content; a placeholder is shown"
            }
            return "<!DOCTYPE html><html><body><p>No content available</p></body></html>"
        }

        PELog.v(PESubsystem.IAM) { "prepareHtmlContent: Processing HTML content of length ${htmlContent.length}" }
        var prepared = ensureViewportMeta(htmlContent)
        
        // MINIMAL injection only — the SDK renders authored HTML faithfully and
        // must not restyle it. Stylesheet-level rules placed FIRST in the head, so
        // any author style of equal or greater specificity wins (see the injection
        // site below — the position is what makes this true, not the wording):
        //  - transparent page background: required so the message draws its own
        //    card/banner surface over the app
        //  - img max-width safety cap: an image can never exceed the container
        //    width, whatever the author forgot
        // Nothing else: no resets, no container/button/text restyling, no
        // overflow or height overrides.
        val cssFixesForDisplay = """
            <style>
            html, body { background-color: transparent; }
            img { max-width: 100%; }
            </style>
        """.trimIndent()
        
        // Platform-neutral bridge: authored HTML calls
        // PEBridge.handleAction / PEBridge.reportHeight and each platform maps it
        // onto its native bridge. Injected at the START of <head> so it exists
        // before any inline content script runs, including one in the head itself.
        // The legacy Android.* global keeps working.
        // Fresh random nonce per prepared document. Only scripts the SDK injects carry it, so
        // under the policy below they are the only scripts that run (see navigationPolicy).
        val nonce = newScriptNonce()

        val bridgePolyfill = """
            <script nonce="$nonce">
            (function() {
                if (window.PEBridge) return;
                window.PEBridge = {
                    handleAction: function(id) {
                        if (window.Android && typeof window.Android.handleAction === 'function') {
                            window.Android.handleAction(String(id));
                        }
                    },
                    reportHeight: function(height) {
                        if (window.Android && typeof window.Android.onContentHeightMeasured === 'function') {
                            window.Android.onContentHeightMeasured(Math.ceil(Number(height) || 0));
                        }
                    }
                };
            })();
            </script>
        """.trimIndent()

        // Campaign HTML is loaded against a synthetic https origin with JavaScript and the
        // native bridge attached. The content is authored by the backend/dashboard, so the
        // SDK limits what that content can DO beyond rendering: it must not be able to send
        // what a user types off-device, navigate the WebView in place, or pull in other
        // apps/frames. A Content-Security-Policy placed as the very first element of the document
        // (right after the DOCTYPE) governs everything parsed after it and only ever stacks
        // more-restrictively, so authored HTML cannot loosen it. It has to be first: a <meta> CSP
        // only covers content parsed AFTER it, so one placed after the first <head> match left
        // any script written before <head> running with no policy. CSP directives:
        //   default-src 'none'              nothing is allowed unless re-enabled below
        //   connect-src 'none'              no fetch / XMLHttpRequest / sendBeacon / WebSocket
        //   form-action 'none'              no form can submit anywhere (also blocks the
        //                                   form-POST in-place navigation that shouldOverride-
        //                                   UrlLoading never sees)
        //   frame-src <YouTube only>        only the YouTube player, which the dashboard's Video
        //                                   block embeds; every other iframe stays blocked
        //   media-src https:                video files from the Video block, over https only
        //   base-uri 'none'                 no <base> hijacking of relative URLs
        //   script-src 'nonce-…' 'unsafe-inline'
        //                                   only scripts the SDK injects (they carry the per-load
        //                                   nonce) run. Campaign-written <script> and inline
        //                                   handlers such as onclick do not: any WebView that
        //                                   understands nonces ignores 'unsafe-inline' when one
        //                                   is present. Very old WebViews without nonce support
        //                                   fall back to 'unsafe-inline', i.e. today's behaviour.
        //                                   With no campaign script, nothing can read what a user
        //                                   types, so the open https image/media hosts below can
        //                                   no longer carry it out. Buttons still work: the SDK
        //                                   binds their taps itself (see actionBinding).
        //   img-src / style-src / font-src  images, inline styles and fonts over https (and
        //                                   data: for img/font) — campaigns legitimately load
        //                                   assets from CDNs, so these are intentionally open
        // Applied as the last step of prepareHtmlContent, right after the DOCTYPE.
        val navigationPolicy =
            "<meta http-equiv=\"Content-Security-Policy\" content=\"" +
                "default-src 'none'; " +
                "connect-src 'none'; " +
                "form-action 'none'; " +
                "frame-src https://www.youtube.com https://youtube.com https://www.youtube-nocookie.com; " +
                "media-src https:; " +
                "base-uri 'none'; " +
                "script-src 'nonce-$nonce' 'unsafe-inline'; " +
                "img-src https: data:; " +
                "style-src 'unsafe-inline' https:; " +
                "font-src https: data:\">"

        // The policy is NOT part of this head injection: it must precede every authored element,
        // not just follow the first <head> match (see insertPolicyFirst).
        val headInjection = "$bridgePolyfill\n$cssFixesForDisplay"

        // Injected directly after the opening <head>, which is load-bearing twice
        // over and not merely a placement preference.
        //
        // Correctness: the insertion point is found by plain string search, with no
        // idea of HTML structure. Anchoring on "</head>" and taking the first match
        // meant any earlier occurrence of that text won — including inside a CSS or
        // JS comment, a string literal, or body text. A campaign whose stylesheet
        // merely *mentioned* the head-closing tag in a comment had its document
        // split at the comment: the head closed early and the rest of the
        // stylesheet rendered as visible text in the message. The opening tag is a
        // far safer anchor, because content that could contain a stray copy of it
        // has not started yet.
        //
        // Cascade: at equal specificity the later rule wins, so injecting before
        // "</head>" placed these rules AFTER the author's stylesheet and quietly
        // beat it. An author writing the obvious `body { background: ... }` got a
        // transparent message with the host app showing through. First in the head
        // is what actually delivers the "any author style wins" promise above.
        val openHead = Regex("<head\\b[^>]{0,2048}>", RegexOption.IGNORE_CASE).find(prepared)
        prepared = when {
            openHead != null ->
                prepared.substring(0, openHead.range.last + 1) +
                        "\n" + headInjection +
                        prepared.substring(openHead.range.last + 1)
            // No head at all: synthesise one. replaceFirst so a later stray <body>
            // token in the content cannot inject a second copy.
            prepared.contains("<body", ignoreCase = true) ->
                Regex("<body", RegexOption.IGNORE_CASE)
                    .replaceFirst(prepared, "<head>$headInjection</head><body")
            else -> "$headInjection\n$prepared"
        }
        
        // Add a simple script to measure height
        val script = """
            <script nonce="$nonce">
            window.onload = function() {
                if (window.Android && typeof window.Android.onContentHeightMeasured === 'function') {
                    var body = document.body;
                    var height = Math.max(
                        body.scrollHeight,
                        body.offsetHeight,
                        document.documentElement.clientHeight,
                        document.documentElement.scrollHeight,
                        document.documentElement.offsetHeight
                    );
                    window.Android.onContentHeightMeasured(height);
                }
            };
            
            function sendAction(id) {
                if (window.Android && typeof window.Android.handleAction === 'function') {
                    window.Android.handleAction(id);
                }
            }
            $ACTION_BINDING_JS
            </script>
        """.trimIndent()
        
        // Insert the script (replaceFirst — see note above)
        prepared = if (prepared.contains("</body>")) {
            prepared.replaceFirst("</body>", "$script\n</body>")
        } else {
            "$prepared\n$script"
        }
        
        // Ensure we have a DOCTYPE and basic HTML structure
        if (!prepared.trim().startsWith("<!DOCTYPE", ignoreCase = true)) {
            PELog.v(PESubsystem.IAM) { "prepareHtmlContent: Adding DOCTYPE declaration" }
            prepared = "<!DOCTYPE html>\n$prepared"
        }
        
        prepared = insertPolicyFirst(prepared, navigationPolicy)

        PELog.v(PESubsystem.IAM) { "prepareHtmlContent: Prepared HTML content of length ${prepared.length}" }
        return prepared
    }

    /**
     * Binds button taps without running campaign script. Campaign markup marks each button
     * with an inline handler such as `onclick="PEBridge.handleAction('t11B04')"`; under the
     * nonce policy that handler never runs. This SDK-owned script reads the handler TEXT as
     * plain data, extracts the action id, and wires a click listener that calls the bridge.
     * Whatever else the handler text contains is never executed. `data-pe-action-id` is
     * accepted too, for markup that marks actions with an attribute instead. The native gesture
     * gate still applies to every call.
     */
    private const val ACTION_BINDING_JS = """
            (function() {
                var ID = /(?:handleAction|sendAction)\(\s*['"]([^'"]+)['"]\s*\)/;
                function bind() {
                    var els = document.querySelectorAll('[onclick],[data-pe-action-id]');
                    for (var i = 0; i < els.length; i++) {
                        var el = els[i];
                        if (el.getAttribute('data-pe-bound')) continue;
                        var id = el.getAttribute('data-pe-action-id');
                        if (!id) {
                            var m = ID.exec(el.getAttribute('onclick') || '');
                            if (m) id = m[1];
                        }
                        if (!id) continue;
                        el.setAttribute('data-pe-bound', '1');
                        // Blocked by the policy anyway; removing it avoids a CSP report per tap.
                        el.removeAttribute('onclick');
                        (function(actionId) {
                            el.addEventListener('click', function() {
                                if (window.PEBridge) window.PEBridge.handleAction(actionId);
                            });
                        })(id);
                    }
                }
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', bind);
                } else {
                    bind();
                }
            })();"""

    /** 128-bit random value as lowercase hex, valid as a CSP nonce and unguessable per load. */
    private fun newScriptNonce(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /**
     * Places [policy] immediately after a leading DOCTYPE, or at the very start when there is
     * none, so it is the first element the HTML parser sees. A meta CSP only governs content
     * parsed after it, so anything authored earlier (a script before <head>, or before <body>
     * when there is no head) would otherwise run unrestricted. It goes after the DOCTYPE, not
     * before it, because content ahead of a DOCTYPE switches the page into quirks mode.
     */
    private fun insertPolicyFirst(html: String, policy: String): String {
        val lead = html.length - html.trimStart().length
        if (html.startsWith("<!DOCTYPE", lead, ignoreCase = true)) {
            val end = html.indexOf('>', lead)
            if (end >= 0) {
                return html.substring(0, end + 1) + "\n" + policy + "\n" + html.substring(end + 1)
            }
        }
        return policy + "\n" + html
    }

    /**
     * Adds meta viewport tag to HTML content if missing
     *
     * @param htmlContent Original HTML content
     * @return HTML content with viewport meta tag
     */
    @JvmStatic
    fun ensureViewportMeta(htmlContent: String): String {
        if (htmlContent.isEmpty()) {
            return htmlContent
        }

        try {
            // Already has a viewport meta tag? Match a real <meta name="viewport">
            // tag rather than the words "<meta" and "viewport" appearing anywhere
            // independently (which false-matched a bare <meta charset> plus the
            // literal word "viewport" in body text).
            if (VIEWPORT_META.containsMatchIn(htmlContent)) {
                return htmlContent
            }

            val metaTag =
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no\">"

            return when {
                // Existing <head ...> — insert the meta as its first child.
                HEAD_OPEN.find(htmlContent) != null ->
                    insertAfter(htmlContent, HEAD_OPEN, "\n    $metaTag")
                // No head but a <body ...> — wrap a head just before it (no
                // duplicate <body>, unlike the previous <html>-rewrite which
                // produced nested body tags).
                BODY_OPEN.find(htmlContent) != null ->
                    insertBefore(htmlContent, BODY_OPEN, "<head>\n    $metaTag\n</head>\n")
                // Opening <html ...> only — insert a head right after it.
                HTML_OPEN.find(htmlContent) != null ->
                    insertAfter(htmlContent, HTML_OPEN, "\n<head>\n    $metaTag\n</head>")
                // Bare fragment — wrap into a full document.
                else ->
                    "<!DOCTYPE html>\n<html>\n<head>\n    $metaTag\n</head>\n<body>\n$htmlContent\n</body>\n</html>"
            }
        } catch (e: Exception) {
            PELog.d(PESubsystem.IAM, e) { "Could not add the viewport meta tag; the campaign HTML is used as is" }
            return htmlContent
        }
    }

    // The non-'>' runs in these tag patterns are bounded ({0,2048}) rather than
    // unbounded ([^>]*). prepareHtmlContent runs on the UI thread, and an unbounded
    // run made find()/containsMatchIn() O(n^2) on campaign HTML with many tag-like
    // starts in a single '>'-free stretch (a hostile campaign measured seconds of
    // main-thread block -> ANR). A real opening tag is far under 2048 chars, so the
    // bound keeps every match linear without changing what legitimate HTML matches.
    private val VIEWPORT_META =
        Regex("""<meta[^>]{0,2048}name\s*=\s*["']viewport["']""", RegexOption.IGNORE_CASE)
    // \b, so <header ...> is not mistaken for the document head — matching the
    // anchor used by the head injection in prepareHtmlContent. Without it a
    // campaign with no <head> but a <header> element had the viewport meta
    // spliced into its body content.
    private val HEAD_OPEN = Regex("<head\\b[^>]{0,2048}>", RegexOption.IGNORE_CASE)
    private val BODY_OPEN = Regex("<body", RegexOption.IGNORE_CASE)
    private val HTML_OPEN = Regex("<html[^>]{0,2048}>", RegexOption.IGNORE_CASE)

    /** Splices [text] in immediately after the first match of [pattern]. */
    private fun insertAfter(html: String, pattern: Regex, text: String): String {
        val match = pattern.find(html) ?: return html
        val at = match.range.last + 1
        return html.substring(0, at) + text + html.substring(at)
    }

    /** Splices [text] in immediately before the first match of [pattern]. */
    private fun insertBefore(html: String, pattern: Regex, text: String): String {
        val match = pattern.find(html) ?: return html
        val at = match.range.first
        return html.substring(0, at) + text + html.substring(at)
    }

}