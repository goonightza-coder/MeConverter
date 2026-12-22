import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ksPath: String? = System.getenv("KEYSTORE_FILE")
val hasKs = ksPath != null && file(ksPath).exists()
// -PrelTest: emulator test of the optimised release build (R8 on), so what is tested is what ships.
val relTest = project.hasProperty("relTest")

android {
    namespace = "com.goonightza.meconverter"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.goonightza.meconverter"
        minSdk = 29
        targetSdk = 36
        versionCode = 26
        versionName = "3.13"
        // FFmpeg (Opus, dav1d, libvmaf) is built for 64-bit ARM only: every phone from the last years.
        ndk { abiFilters += listOf("arm64-v8a") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("release") {
            if (hasKs) {
                storeFile = file(ksPath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (relTest) { proguardFile("proguard-test.pro"); testProguardFiles("proguard-test.pro") }
            signingConfig = if (hasKs) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    if (relTest) testBuildType = "release"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    // libffmpeg.so is the FFmpeg program, run as a separate process. It must be unpacked to the app's library folder
    // (the only place Android lets an app run its own program from), so the old packaging is used.
    packaging { jniLibs { useLegacyPackaging = true } }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    val m3 = "1.5.1"
    implementation("androidx.media3:media3-transformer:$m3"); implementation("androidx.media3:media3-effect:$m3"); implementation("androidx.media3:media3-common:$m3")
    // before/after player (two videos in step, split line, zoom)
    implementation("androidx.media3:media3-exoplayer:$m3"); implementation("androidx.media3:media3-ui:$m3")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    androidTestImplementation(bom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    if (relTest) "releaseImplementation"("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}
