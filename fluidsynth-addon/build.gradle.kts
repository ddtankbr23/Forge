plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = rootProject.providers.gradleProperty("RELEASE_STORE_FILE").orNull
val releaseStorePassword = rootProject.providers.gradleProperty("RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = rootProject.providers.gradleProperty("RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = rootProject.providers.gradleProperty("RELEASE_KEY_PASSWORD").orNull
val releaseSigningConfigured = listOf(
    releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "com.lumpforge.addon.fluidsynth"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.lumpforge.addon.fluidsynth"
        minSdk = 30
        targetSdk = 35
        versionCode = 4
        versionName = "1.0.3"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        create("release") {
            if (releaseSigningConfigured) {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }
    buildTypes {
        debug { isDebuggable = false }
        release {
            if (releaseSigningConfigured) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents {
    beforeVariants(selector().withBuildType("debug")) { variantBuilder ->
        variantBuilder.enable = false
    }
}
kotlin {
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}
dependencies {
    implementation("dev.kotlinds:fluidsynth-kmp:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
