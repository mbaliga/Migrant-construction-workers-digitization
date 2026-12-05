// Pure Kotlin, Multiplatform-ready: main source set may depend on kotlin-stdlib ONLY and may not use java.*.
//
// KMP migration path (see docs/DECISIONS.md): swap `kotlin.jvm` for `kotlin.multiplatform`, add
// `jvm()` + `androidTarget()` targets, move src/main/kotlin -> src/commonMain/kotlin and src/test/kotlin ->
// src/commonTest/kotlin. No source change is needed because main uses only common stdlib APIs; the guard tests
// below keep it that way.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(libs.kotlin.stdlib)

    testImplementation(libs.kotlin.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// CI guard: the runtime classpath may contain kotlin-stdlib (and its own annotations jar) and nothing else.
val verifyNoExtraDependencies = tasks.register("verifyNoExtraDependencies") {
    group = "verification"
    description = "Fails if shared-model main depends on anything other than kotlin-stdlib."
    val runtime = configurations.named("runtimeClasspath")
    inputs.files(runtime)
    doLast {
        val unexpected = runtime.get().files.map { it.name }
            .filterNot { it.startsWith("kotlin-stdlib") || it.startsWith("annotations-") }
        check(unexpected.isEmpty()) { "shared-model must depend only on kotlin-stdlib, found: $unexpected" }
    }
}
tasks.named("check") { dependsOn(verifyNoExtraDependencies) }
tasks.named<Test>("test") { dependsOn(verifyNoExtraDependencies) }
