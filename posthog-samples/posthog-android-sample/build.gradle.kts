plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
    // androidx.appfunctions code generation
    id("com.google.devtools.ksp") version "2.1.21-2.0.2"
    // so we don't upload mappings from our release builds on CI
    if (!PosthogBuildConfig.isCI()) {
        id("com.posthog.android")
    }
}

android {
    namespace = "com.posthog.android.sample"
    // androidx.appfunctions declares minCompileSdk 37; see the AarMetadata note at the bottom
    compileSdk = PosthogBuildConfig.Android.COMPILE_SDK

    defaultConfig {
        applicationId = "com.posthog.android.sample"
        // androidx.appfunctions needs 24
        minSdk = 24
        targetSdk = PosthogBuildConfig.Android.TARGET_SDK
        versionCode = 1
        versionName = "1.0"

        vectorDrawables {
            useSupportLibrary = true
        }

        // Point the sample at a local mock PostHog server when POSTHOG_HOST is set
        // (e.g. http://10.0.2.2:9999 for the emulator). Empty = normal cloud behaviour.
        buildConfigField(
            "String",
            "POSTHOG_HOST",
            "\"${System.getenv("POSTHOG_HOST") ?: ""}\"",
        )

        // Override the sample's project token, e.g. to send to your own test project.
        buildConfigField(
            "String",
            "POSTHOG_PROJECT_TOKEN",
            "\"${System.getenv("POSTHOG_PROJECT_TOKEN") ?: ""}\"",
        )

        // Android binds one AppFunctionService per package, so only one App Functions path is
        // enabled per build: androidx by default, the platform service with -PplatformAppFunctions=true.
        val platformAppFunctions = providers.gradleProperty("platformAppFunctions").orNull.toBoolean()
        resValue("bool", "app_functions_androidx_enabled", (!platformAppFunctions).toString())
        resValue("bool", "app_functions_platform_enabled", platformAppFunctions.toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = PosthogBuildConfig.Build.JAVA_VERSION
        targetCompatibility = PosthogBuildConfig.Build.JAVA_VERSION
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
    packaging {
        jniLibs {
            keepDebugSymbols += "**/libandroidx.graphics.path.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    androidComponents.beforeVariants {
        it.enable = !PosthogBuildConfig.shouldSkipDebugVariant(it.name)
    }

    lint {
        warningsAsErrors = false
        abortOnError = false
        ignoreTestSources = true

        // lint runs only for debug build
        checkReleaseBuilds = false

        baseline = File("lint-baseline.xml")
    }
}

kotlin {
    jvmToolchain(PosthogBuildConfig.Build.JDK_VERSION)
    compilerOptions.postHogConfig(false)
}

dependencies {
    implementation(project(mapOf("path" to ":posthog-android")))
    // Optional Compose survey UI — auto-discovered by the core SDK when present.
    implementation(project(mapOf("path" to ":posthog-android-surveys-compose")))

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation(platform("com.squareup.okhttp3:okhttp-bom:${PosthogBuildConfig.Dependencies.OKHTTP}"))
    implementation("com.squareup.okhttp3:okhttp")
    implementation("androidx.appfunctions:appfunctions:1.0.0")
    ksp("androidx.appfunctions:appfunctions-compiler:1.0.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
}

// androidx.appfunctions declares minAndroidGradlePluginVersion 9.1.0 and minCompileSdk 37; the repo is on 8.9.1 and 36.
// Remove once AGP >= 9.1 and compileSdk >= 37.
tasks.matching { it.name.endsWith("AarMetadata") }.configureEach { enabled = false }
