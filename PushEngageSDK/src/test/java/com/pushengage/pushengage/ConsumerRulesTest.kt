package com.pushengage.pushengage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Checks the keep rules the SDK ships to host apps: consumer-rules.pro for R8, and
 * res/raw/pushengage_firebase_keep.xml for the resource shrinker.
 *
 * R8 and the resource shrinker only run in a host app's minified build, so these tests
 * can't run them. They check that the rules are shipped and name what they must keep.
 */
class ConsumerRulesTest {

    private val rules: String by lazy {
        // Set by PushEngageSDK/build.gradle, which also re-runs the tests when the file changes.
        File(System.getProperty("consumerRulesFile") ?: "consumer-rules.pro").readText()
    }

    @Test
    fun roomDatabaseConstructorsAreKept() {
        // Without it, R8 in Android Gradle plugin 9 removed the constructor of
        // androidx.work.impl.WorkDatabase_Impl and the host app crashed at launch.
        val rule = Regex(
            """^-keep class \* extends androidx\.room\.RoomDatabase \{\s*<init>\(\);\s*}""",
            RegexOption.MULTILINE
        )
        assertTrue(
            "consumer-rules.pro must keep the no-argument constructor of every RoomDatabase",
            rule.containsMatchIn(rules)
        )
    }

    @Test
    fun roomCreatesBothDatabasesThroughTheirNoArgumentConstructor() {
        // Room builds "<database class name>_Impl" by name and calls this constructor,
        // which is the member the rule above keeps.
        listOf(
            "androidx.work.impl.WorkDatabase_Impl",
            "com.pushengage.pushengage.Database.PERoomDatabase_Impl"
        ).forEach { name ->
            assertNotNull(name, Class.forName(name).getDeclaredConstructor())
        }
    }

    @Test
    fun firebaseSettingsAreKeptFromTheResourceShrinker() {
        // Without it, the resource shrinker in Android Gradle plugin 9 removed
        // google_app_id, so Firebase did not start and the app got no push token.
        val file = File(
            System.getProperty("firebaseKeepFile") ?: "src/main/res/raw/pushengage_firebase_keep.xml"
        )
        val root = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(file)
            .documentElement
        assertEquals("resources", root.tagName)
        val kept = root.getAttributeNS("http://schemas.android.com/tools", "keep")
            .split(',')
            .map { it.trim() }
        listOf("@string/google_app_id", "@string/gcm_defaultSenderId", "@string/google_api_key", "@string/project_id")
            .forEach { name -> assertTrue("$name must be in tools:keep", name in kept) }
    }
}
