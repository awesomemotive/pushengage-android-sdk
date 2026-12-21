package com.pushengage.pushengage.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Golden-file test: docs/android-error-codes.md must match the PEError catalogue.
 * Regenerate with:
 *   ./gradlew :PushEngageSDK:testDebugUnitTest --tests "*PEErrorDocsTest" -DupdateErrorDocs=true
 */
class PEErrorDocsTest {

    /**
     * Set by PushEngageSDK/build.gradle to the absolute path; the fallback assumes the
     * module directory is the working directory, as it is under Gradle.
     */
    private val docsFile = File(System.getProperty("errorDocsFile") ?: "../docs/android-error-codes.md")

    /**
     * Escapes text for a GitHub-flavoured markdown table cell: `|` would end the cell,
     * `<…>` would be swallowed as an HTML tag (`<service>` would vanish), and `\`, `` ` ``,
     * `*`, `_` could start formatting.
     */
    private fun cell(text: String): String = buildString {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '|', '\\', '`', '*', '_' -> append('\\').append(c)
                else -> append(c)
            }
        }
    }

    /** `WARN`, or `WARN (DEBUG in release)` when the release level differs. */
    private fun levelCell(e: PEError): String =
        if (e.releaseLevel == e.level) "${e.level}" else "${e.level} (${e.releaseLevel} in release)"

    private fun render(): String = buildString {
        appendLine("# PushEngage Android SDK — error codes")
        appendLine()
        appendLine("<!-- Generated from PEError.kt by PEErrorDocsTest. Do not edit by hand. -->")
        appendLine()
        appendLine("Every integration error the SDK reports is printed to logcat under the `PushEngage` tag as")
        appendLine("`[PE-nnnn] what happened`, followed by `Fix:` and `Docs:` lines, and delivered to")
        appendLine("`FcmConfigErrorListener` with the same code and text. Each error prints once per app launch")
        appendLine("(2xxx codes once per App ID). `%s` in a message is filled in with the value at the time of the error.")
        appendLine()
        val deviceStates = PEError.values().filter { !it.notifiesListener }.sortedBy { it.code }
        val debugOnly = PEError.values().filter { it.notifiesListener && it.releaseLevel != it.level }.sortedBy { it.code }
        appendLine("Device and network states (${deviceStates.joinToString(", ") { "`${it.codeString}`" }}) are logged but")
        appendLine("never delivered to `FcmConfigErrorListener`: there is nothing to fix in the integration, and")
        appendLine("wrappers that forward the listener would hear them on every launch.")
        appendLine()
        appendLine("\"Level\" is the level in a debuggable build; where a release build differs, it is shown in")
        appendLine("parentheses. Of those, ${debugOnly.joinToString(", ") { "`${it.codeString}`" }} ${if (debugOnly.size == 1) "reaches" else "reach"} `FcmConfigErrorListener` only in a debuggable build.")
        appendLine()
        appendLine("| Code | Level | Area | Message | Fix |")
        appendLine("|---|---|---|---|---|")
        PEError.values().sortedBy { it.code }.forEach { e ->
            appendLine("| <a id=\"${e.codeString}\"></a>`${e.codeString}` | ${levelCell(e)} | ${e.subsystem} | ${cell(e.template)} | ${cell(e.fix)} |")
        }
    }

    @Test
    fun docsMatchCatalogue() {
        val expected = render()
        if (System.getProperty("updateErrorDocs") == "true") {
            docsFile.writeText(expected)
        }
        assertEquals(
            "docs/android-error-codes.md is stale. Regenerate with -DupdateErrorDocs=true (see class KDoc).",
            expected, docsFile.readText().replace("\r\n", "\n")
        )
    }

    @Test
    fun docsHaveOneRowPerCode_withNoRawMarkup() {
        val rows = render().lines().filter { it.startsWith("| <a id=\"PE-") }
        assertEquals(PEError.values().size, rows.size)
        assertEquals(17, rows.size)
        rows.forEach { row ->
            val cells = row.split(Regex("""(?<!\\)\|"""))
            // Leading and trailing pipes give an empty first and last element around the 5 cells.
            assertEquals(row, 7, cells.size)
            val text = cells.drop(4).joinToString("|")
            assertFalse(row, text.contains('<') || text.contains('>'))
        }
        assertTrue(render().contains("| WARN (DEBUG in release) | PERMISSION |"))
    }

    @Test
    fun cell_escapesMarkupAndTableSyntax() {
        assertEquals("a &lt;service&gt; \\| \\_x\\_ &amp;", cell("a <service> | _x_ &"))
    }
}
