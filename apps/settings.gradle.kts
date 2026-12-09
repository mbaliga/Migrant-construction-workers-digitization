// Android apps: their own Gradle build so Android tooling never touches the Spring build at the repo root.
// Run from the repo root with `./gradlew -p apps <tasks>`.
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ankita-apps"

// Pure JVM modules: always built (unit tests run anywhere with a JDK 17).
include(":shared-model", ":api-client")

// Android modules need an Android SDK. GitHub runners set ANDROID_HOME; a developer machine has local.properties.
// Without an SDK (e.g. a JVM-only sandbox) they are left out so `:api-client:test` still runs; force with
// -Papps.android=true (configuration still works without an SDK; compile/lint/assemble tasks then fail with
// AGP's "SDK location not found").
val localProps = file("local.properties")
val hasSdk = System.getenv("ANDROID_HOME") != null || System.getenv("ANDROID_SDK_ROOT") != null ||
    (localProps.exists() && localProps.readText().contains("sdk.dir"))
val forced = providers.gradleProperty("apps.android").orNull
if (forced?.toBoolean() ?: hasSdk) {
    include(":core-android", ":worker", ":field")
} else {
    logger.lifecycle("apps: no Android SDK found; building JVM modules only (:shared-model, :api-client)")
}
