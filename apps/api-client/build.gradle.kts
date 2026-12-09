// Pure Kotlin/JVM: the typed API client, request signing, offline op queue and role routing. No Android imports
// (checked below) so all of it is unit-tested on a plain JDK, here and in CI.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

dependencies {
    api(project(":shared-model"))
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

// House rule for *-core style modules: no android.* / androidx.* imports in the JVM client.
val checkNoAndroidImports = tasks.register("checkNoAndroidImports") {
    group = "verification"
    val sources = fileTree("src/main/kotlin")
    inputs.files(sources)
    doLast {
        val bad = sources.files.filter { f -> f.readLines().any { it.startsWith("import android.") || it.startsWith("import androidx.") } }
        check(bad.isEmpty()) { "api-client must stay pure JVM; Android imports in: ${bad.map { it.name }}" }
    }
}
tasks.named("check") { dependsOn(checkNoAndroidImports) }
tasks.named("test") { dependsOn(checkNoAndroidImports) }
