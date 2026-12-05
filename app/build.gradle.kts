plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.bigsend.app"
    // Fault-harness tests move 8-32 MB chunks; give the unit-test JVM room for the sender window.
    testOptions { unitTests.all { it.maxHeapSize = "2g" } }
    compileSdk = 35

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "com.bigsend.app"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("appVersionCode") as String).toInt()
        versionName = project.findProperty("appVersionName") as String
        buildConfigField("String", "UPDATE_URL", "\"${project.findProperty("updateUrl") ?: ""}\"")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signing config is added in phase 10.
        }
    }
    // One APK per CPU (arm64-v8a is what nearly every current phone needs) plus a universal one for convenience.
    splits {
        abi {
            isEnable = true
            reset()
            // armeabi-v7a (old 32-bit phones) is built on request: gradlew assembleRelease -PwithV7=true (see docs/PHASES.md for size and effort).
            if (project.findProperty("withV7") == "true") include("armeabi-v7a", "arm64-v8a", "x86_64") else include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources {
            // BouncyCastle ships multi-release and signature metadata that collide when merged.
            excludes += setOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/MANIFEST.MF", "META-INF/AL2.0", "META-INF/LGPL2.1")
        }
    }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.9")
    implementation("androidx.datastore:datastore-preferences:1.1.4")
    implementation(project(":shared"))
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // Phase 3: PAKE (BouncyCastle EC J-PAKE), QR (ZXing core), camera (CameraX)
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("com.google.zxing:core:3.5.3")
    // zstd for general data: the Android build carries its own native libraries; unit tests on a PC use the plain jar
    implementation("com.github.luben:zstd-jni:1.5.6-9@aar")
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.github.luben:zstd-jni:1.5.6-9")
    testImplementation("org.json:json:20240303")
}
