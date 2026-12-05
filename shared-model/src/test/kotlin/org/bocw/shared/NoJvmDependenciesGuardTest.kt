package org.bocw.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Keeps shared-model Kotlin-Multiplatform-ready: main sources may not touch the JDK. (The Gradle task
 * `verifyNoExtraDependencies` separately guards the dependency list.)
 */
class NoJvmDependenciesGuardTest {
    private val mainRoot = File("src/main/kotlin")

    private val forbidden = listOf(
        Regex("""^\s*import\s+(java|javax|android|androidx|org\.springframework|com\.fasterxml|jakarta)\."""),
        Regex("""\bjava\.(util|time|text|io|nio|math|security|lang)\."""),
        Regex("""\bSystem\.(currentTimeMillis|nanoTime|getenv|getProperty)\b"""),
        Regex("""\bString\.format\b|"\.format\("""),
        Regex("""import\s+kotlin\.io\.path\."""),
        Regex("""\b(Thread|synchronized|ConcurrentHashMap|AtomicInteger|AtomicLong)\b"""),
    )

    @Test
    fun mainSourcesExist() {
        assertTrue(mainRoot.isDirectory, "run from the shared-model project directory: ${mainRoot.absolutePath}")
        assertTrue(mainRoot.walkTopDown().count { it.extension == "kt" } > 10)
    }

    @Test
    fun noJvmOnlyApisInMainSources() {
        val offences = mutableListOf<String>()
        mainRoot.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { i, line ->
                val code = line.substringBefore("//")
                if (forbidden.any { it.containsMatchIn(code) } && !line.trimStart().startsWith("*") && !line.trimStart().startsWith("/*")) {
                    offences += "${file.relativeTo(mainRoot)}:${i + 1}: ${line.trim()}"
                }
            }
        }
        if (offences.isNotEmpty()) fail("JVM-only API in shared-model main sources:\n" + offences.joinToString("\n"))
    }

    @Test
    fun onlyKotlinStdlibImportsOutsideOwnPackage() {
        val offences = mutableListOf<String>()
        mainRoot.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            file.readLines().filter { it.startsWith("import ") }.forEach { line ->
                val target = line.removePrefix("import ").trim()
                if (!target.startsWith("org.bocw.shared.") && !target.startsWith("kotlin.")) offences += "${file.name}: $target"
            }
        }
        if (offences.isNotEmpty()) fail("Only kotlin.* and org.bocw.shared.* imports allowed:\n" + offences.joinToString("\n"))
    }
}
