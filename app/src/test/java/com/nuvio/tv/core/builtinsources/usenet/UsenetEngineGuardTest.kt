package com.nuvio.tv.core.builtinsources.usenet

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 163 U1: zero-resource gates read from the source (F4). Z9 (addon NZB-only rows dropped) is
 * `data/mapper/UnplayableStreamRowsTest`.
 */
class UsenetEngineGuardTest {

    private val main = File("src/main/java/com/nuvio/tv")

    private fun sources(dir: File = main): Sequence<File> {
        assertTrue("sources not found at ${dir.absolutePath}", dir.isDirectory)
        return dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
    }

    private fun code(file: File): String =
        file.readLines().filterNot { it.trimStart().let { line -> line.startsWith("//") || line.startsWith("*") || line.startsWith("/*") } }
            .joinToString("\n")

    @Test
    fun `Z2 the engine is exec'd at one site, in the launcher, and never loaded`() {
        val builtIn = File(main, "core/builtinsources")
        val execs = sources(builtIn).flatMap { file -> Regex("""\bProcessBuilder\(""").findAll(code(file)).map { file.name } }.toList()
        assertEquals(listOf("UsenetEngine.kt"), execs)
        val namers = sources().filter { "libnuvio_usenet" in code(it) || "nuvio_usenet\"" in code(it) }.map { it.name }.toList()
        assertEquals(listOf("UsenetEngine.kt"), namers)
        // Any load whose argument names the engine, literal or built (KE loads no library by a computed name).
        val loads = Regex("""(loadLibrary|System\.load)\s*\([^)]*usenet""", RegexOption.IGNORE_CASE)
        assertTrue(sources().none { loads.containsMatchIn(code(it)) })
        assertTrue(sources(builtIn).none { "Runtime.getRuntime().exec" in code(it) })
    }

    @Test
    fun `Z3 Application onCreate reaches no built-in source class`() {
        val app = File(main, "NuvioApplication.kt")
        assertTrue(app.isFile)
        assertTrue(code(app).lines().none { "core.builtinsources" in it || Regex("""\b(BuiltInSource\w*|Usenet\w*)\b""").containsMatchIn(it) })
    }

    @Test
    fun `Z8 the Usenet code schedules nothing`() {
        val banned = Regex("""\b(WorkManager|WorkRequest|JobScheduler|JobInfo|AlarmManager|PeriodicWork\w*|OneTimeWork\w*)\b""")
        listOf("core/builtinsources", "ui/screens/settings/usenet").forEach { dir ->
            sources(File(main, dir)).forEach { file -> assertTrue(file.name, !banned.containsMatchIn(code(file))) }
        }
    }

    @Test
    fun `Z10 the player reaches Usenet only through its UsenetPlayback interface`() {
        // U3c: the player opens releases through core/player's UsenetPlayback, bound from the built-in package; no player
        // file names that package. U5 adds its HUD hook, a listener only for engine session URLs.
        listOf("core/player", "ui/screens/player").forEach { dir ->
            sources(File(main, dir)).forEach { file ->
                assertTrue(file.path, "com.nuvio.tv.core.builtinsources" !in code(file))
            }
        }
    }
}
