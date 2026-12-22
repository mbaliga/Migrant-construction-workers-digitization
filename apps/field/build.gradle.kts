// Field app (docs/APPS_PLAN.md §3): one app for field techs and admins; GET /v1/me/profile decides the rooms.
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing comes from the CI workflow (keystore decoded from secrets) or a local keystore.properties.
// With neither, release builds are unsigned (CI smoke builds).
val signingProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    System.getenv("ANDROID_KEYSTORE_PATH")?.let { setProperty("storeFile", it) }
    System.getenv("ANDROID_KEYSTORE_PASSWORD")?.let { setProperty("storePassword", it) }
    System.getenv("ANDROID_KEY_ALIAS")?.let { setProperty("keyAlias", it) }
    System.getenv("ANDROID_KEY_PASSWORD")?.let { setProperty("keyPassword", it) }
}
val hasSigning = listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all { !signingProps.getProperty(it).isNullOrBlank() }

// -Pbeta=true makes a RELEASE bundle for the beta server (Play internal testing): notice bar, office sign-in with a password.
val betaRelease = providers.gradleProperty("beta").orNull == "true"

android {
    namespace = "support.ankita.field"
    compileSdk = 36

    defaultConfig {
        applicationId = "support.ankita.field"
        minSdk = 26
        targetSdk = 36
        versionCode = (providers.gradleProperty("versionCode").orNull ?: System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = providers.gradleProperty("versionName").orNull ?: "0.1.0"
        // Only the three app languages; drops other locales pulled in by libraries (smaller APK).
        @Suppress("DEPRECATION")
        resourceConfigurations += listOf("en", "te", "hi")
        // AppAuth's redirect activity (admin OIDC sign-in, Authorization Code + PKCE).
        manifestPlaceholders["appAuthRedirectScheme"] = "support.ankita.field"
        buildConfigField("String", "OIDC_ISSUER", "\"${providers.gradleProperty("oidcIssuer").orNull ?: ""}\"")
        buildConfigField("String", "OIDC_CLIENT_ID", "\"${providers.gradleProperty("oidcClientId").orNull ?: "ankita-field"}\"")
        buildConfigField("String", "OIDC_REDIRECT_URI", "\"support.ankita.field:/oauth2redirect\"")
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8080\"")
            buildConfigField("boolean", "BETA", "false")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("String", "API_BASE_URL", "\"https://api.ankita.support\"")
            buildConfigField("boolean", "BETA", betaRelease.toString())
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
        // Installable without Play: same code as release, its own app id, signed with a throwaway debug key (docs/BETA_DEPLOY.md).
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta"
            matchingFallbacks += "release"
            buildConfigField("boolean", "BETA", "true")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/previous-compilation-data.bin", "DebugProbesKt.bin")
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
        // Field app strings are English-only for now (te/hi for techs: docs/TODO-PRODUCTION.md); the merged
        // :core-android strings carry te/hi, which would otherwise flag every field string.
        disable += "MissingTranslation"
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core-android"))
    implementation(libs.androidx.navigation.compose)
    implementation(libs.appauth)
}
