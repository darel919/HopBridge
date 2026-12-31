import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

tasks.withType<Test>().configureEach {
    providers.gradleProperty("hopbridgePacFixture").orNull?.let { outputPath ->
        systemProperty("hopbridge.pacFixture", outputPath)
    }
}

val releaseVersionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull() ?: 1
val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull ?: "0.1.0"
val manifestPublicKey = providers.environmentVariable("UPDATE_MANIFEST_PUBLIC_KEY_X509_B64").orNull.orEmpty()
val releaseSignerFingerprint = providers.environmentVariable("ANDROID_SIGNER_CERT_SHA256").orNull.orEmpty()
val releaseStorePath = providers.environmentVariable("ANDROID_SIGNING_STORE_FILE").orNull
val releaseStorePassword = providers.environmentVariable("ANDROID_SIGNING_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_SIGNING_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_SIGNING_KEY_PASSWORD").orNull

android {
    namespace = "com.github.darel919.hopbridge"
    compileSdk = 36
    compileSdkMinor = 1
    testBuildType = providers.gradleProperty("hopbridgeInstrumentedTestBuildType").orNull ?: "debug"

    defaultConfig {
        applicationId = "com.github.darel919.hopbridge"
        minSdk = 31
        targetSdk = 31
        versionCode = releaseVersionCode
        versionName = releaseVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "UPDATE_MANIFEST_PUBLIC_KEY_X509_B64", "\"${manifestPublicKey}\"")
        buildConfigField("String", "ANDROID_SIGNER_CERT_SHA256", "\"${releaseSignerFingerprint}\"")
    }

    lint {
        warning += "ExpiredTargetSdkVersion"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    signingConfigs {
        create("release") {
            if (releaseStorePath != null && releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            testProguardFiles("proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.work.runtime)
    implementation(libs.zxing.core)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst {
        check(releaseStorePath != null && releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
            "Release signing secrets are not configured. Use the protected android-release Actions environment."
        }
        check(manifestPublicKey.isNotBlank() && releaseSignerFingerprint.isNotBlank()) {
            "Release verification keys are not configured. Provision the public manifest key and signer fingerprint."
        }
    }
}
