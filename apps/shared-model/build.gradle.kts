// The repo's shared-model (validation identical to the server), compiled from its sources with this build's
// Kotlin 2.1.0 and JDK 17 target. A source-set reference instead of includeBuild(".."): including the root build
// would put the Spring Boot and Kotlin 2.2 plugins on the classpath of the Android configuration.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
    sourceSets["main"].kotlin.srcDir(rootDir.resolve("../shared-model/src/main/kotlin"))
}
