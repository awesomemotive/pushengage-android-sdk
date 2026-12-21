package com.pushengage.pushengage.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every SDK log line must go through [PELog] (levels, redaction, host handler, ring buffer).
 * Fails if a reference to the deleted legacy logger (a call or an import) creeps back into
 * the SDK sources, or if SDK code calls or imports `android.util.Log` outside `logging/`.
 * Scans all of `src/main/java`, not only the SDK package.
 * Comments and javadoc (line and block) are ignored. Reads the sources relative to the
 * module directory, the working directory of the unit-test task.
 */
class LoggingUsageTest {

    private val sourceRoot = File("src/main/java")

    /** The deleted legacy logger's class name, split so a text search of the sources finds nothing. */
    private val legacyLogger = "PE" + "Logger"

    /** The files allowed to call android.util.Log. */
    private val logImplementations = listOf(
        "com/pushengage/pushengage/logging/",
    )

    private fun outsideLogging() = sources()
        .filterNot { (path, _) -> logImplementations.any { path == it || path.startsWith(it) } }

    private fun sources(): Sequence<Pair<String, File>> = sourceRoot.walkTopDown()
        .filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
        .map { it.relativeTo(sourceRoot).invariantSeparatorsPath to it }

    @Test
    fun noLegacyLoggerReferences() {
        assertTrue("source root not found from ${File("").absolutePath}", sourceRoot.isDirectory)
        val offenders = sources()
            .flatMap { (path, file) ->
                SourceScanner.codeLines(file.readText()).mapIndexedNotNull { i, code ->
                    if (code.contains(legacyLogger)) "$path:${i + 1}: ${code.trim()}" else null
                }.asSequence()
            }
            .toList()
        assertTrue("Use PELog, not $legacyLogger:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun noDirectAndroidLogCallsOutsideLogging() {
        val offenders = outsideLogging()
            .flatMap { (path, file) ->
                SourceScanner.codeLines(file.readText()).mapIndexedNotNull { i, code ->
                    if (SourceScanner.directLogCall.containsMatchIn(code)) "$path:${i + 1}: ${code.trim()}" else null
                }.asSequence()
            }
            .toList()
        assertTrue(
            "Log through PELog, not android.util.Log (levels, redaction, host handler):\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun noAndroidLogImportsOutsideLogging() {
        // An import is how a direct call starts (and an unused one invites the next).
        val offenders = outsideLogging()
            .flatMap { (path, file) ->
                SourceScanner.codeLines(file.readText()).mapIndexedNotNull { i, code ->
                    if (SourceScanner.androidLogImport.containsMatchIn(code)) "$path:${i + 1}: ${code.trim()}" else null
                }.asSequence()
            }
            .toList()
        assertTrue("Import PELog, not android.util.Log:\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun androidLogImport_matchesEveryForm_notOtherClasses() {
        val re = SourceScanner.androidLogImport
        listOf(
            "import android.util.Log;", "import android.util.Log", "import android.util.Log as AndroidLog",
            "import static android.util.Log.d;", "import static android.util.Log.*;", "import android.util.Log.d",
            "  import   android.util.Log ;"
        ).forEach { assertTrue(it, re.containsMatchIn(it)) }
        listOf("import android.util.LogPrinter;", "import android.util.Log2", "import com.pushengage.pushengage.logging.PELog")
            .forEach { assertTrue(it, !re.containsMatchIn(it)) }
    }

    @Test
    fun scannerSeesTheSdkSources() {
        // Guards against the scan silently passing on an empty or wrong directory.
        val files = sources().map { it.second.name }.toSet()
        assertTrue(files.toString(), "PushEngage.java" in files && "PEFirebaseMessagingService.kt" in files)
    }

    // ---- the scanner itself ----

    @Test
    fun codeLines_dropsLineAndBlockComments_keepsLineNumbers() {
        val src = """
            import com.pushengage.pushengage.helper.OldLogger;
            // OldLogger.debug("line comment")
            /** Javadoc mentioning OldLogger.error(...)
             * OldLogger.debug(...) on a continuation line
             */
            int a = 1; /* OldLogger inline */ OldLogger.debug("after a block comment");
            /* opens
               OldLogger.debug("inside")
            closes */ OldLogger.error("after a multi-line block");
            String url = "https://example.com"; OldLogger.debug("after a string with //");
            String s = "/* not a comment */"; OldLogger.debug("after a string with /*");
            char c = '"'; OldLogger.debug("after a quote char");
        """.trimIndent()
        val lines = SourceScanner.codeLines(src)
        assertEquals(src.lines().size, lines.size)
        val hits = lines.withIndex().filter { it.value.contains("OldLogger") }.map { it.index + 1 }
        assertEquals(listOf(1, 6, 9, 10, 11, 12), hits)
        assertTrue(lines[5], lines[5].contains("OldLogger.debug(\"after a block comment\")") && !lines[5].contains("inline"))
    }

    @Test
    fun codeLines_handlesKotlinRawStringsAndEscapes() {
        val q = "\"\"\""
        val src = "val a = $q // not a comment $q; OldLogger.d()\n" +
            "val b = \"escaped \\\" // still a string\"; OldLogger.e()\n" +
            "val c = 1 // OldLogger.v()"
        val lines = SourceScanner.codeLines(src)
        assertTrue(lines[0], lines[0].endsWith("OldLogger.d()"))
        assertTrue(lines[1], lines[1].endsWith("OldLogger.e()"))
        assertTrue(lines[2], !lines[2].contains("OldLogger"))
    }

    @Test
    fun directLogCall_matchesAndroidLog_notPELog() {
        val re = SourceScanner.directLogCall
        listOf("Log.d(TAG, \"x\")", "android.util.Log.e(TAG, \"x\", e)", "  Log.println(Log.INFO, TAG, m)", "Log.wtf(TAG, m)")
            .forEach { assertTrue(it, re.containsMatchIn(it)) }
        listOf("PELog.d(PESubsystem.INIT, \"x\")", "Log.isLoggable(TAG, Log.DEBUG)", "Log.getStackTraceString(t)", "myLog.d(x)")
            .forEach { assertTrue(it, !re.containsMatchIn(it)) }
    }
}

/**
 * Strips comments from Java/Kotlin source, keeping string literals and line breaks, so each
 * returned line is the code of the same source line. Handles `//`, `/* */` (also javadoc,
 * across lines), `"…"` with escapes, Kotlin `"""…"""` and char literals. Kotlin does not
 * track template nesting (`"${"x"}"`; a quote inside one flips the string state twice) or Kotlin's nested block comments.
 */
internal object SourceScanner {
    /** `import [static] android.util.Log…` in any form (plain, alias, member, wildcard). */
    val androidLogImport = Regex("""^\s*import\s+(?:static\s+)?android\.util\.Log(?![\w])""")

    /** `Log.v/d/i/w/e/wtf/println(` or `android.util.Log.…(`, not `PELog.d(` or `x.Log.d(`. */
    val directLogCall = Regex("""(?<![\w.])(?:android\.util\.)?Log\.(?:v|d|i|w|e|wtf|println)\(""")

    fun codeLines(text: String): List<String> {
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        fun at(k: Int) = if (k < n) text[k] else '\u0000'
        while (i < n) {
            val c = text[i]
            when {
                c == '/' && at(i + 1) == '/' -> {
                    while (i < n && text[i] != '\n') i++
                }
                c == '/' && at(i + 1) == '*' -> {
                    i += 2
                    while (i < n && !(text[i] == '*' && at(i + 1) == '/')) {
                        if (text[i] == '\n') out.append('\n')
                        i++
                    }
                    i = minOf(n, i + 2)
                    out.append(' ')
                }
                c == '"' && at(i + 1) == '"' && at(i + 2) == '"' -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n && !(text[i] == '"' && at(i + 1) == '"' && at(i + 2) == '"')) out.append(text[i++])
                    if (i < n) { out.append("\"\"\""); i += 3 }
                }
                c == '"' || c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < n && text[i] != c && text[i] != '\n') {
                        if (text[i] == '\\' && i + 1 < n) out.append(text[i++])
                        out.append(text[i++])
                    }
                    if (i < n && text[i] == c) out.append(text[i++])
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString().split('\n')
    }
}
