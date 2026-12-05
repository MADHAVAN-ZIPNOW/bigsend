// BigSend for Windows (also runs on macOS/Linux): Compose Multiplatform Desktop on the shared protocol module.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.github.luben:zstd-jni:1.5.6-9")      // plain jar: includes the Windows/macOS/Linux natives
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":shared"))
}

tasks.test { maxHeapSize = "1g" }

compose.desktop {
    application {
        mainClass = "com.bigsend.desktop.MainKt"
        jvmArgs += listOf("-Xmx1g")
        nativeDistributions {
            // Windows installer is built in Phase 10 (needs the WiX toolset): gradlew :desktopApp:packageMsi
            targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi, org.jetbrains.compose.desktop.application.dsl.TargetFormat.Exe)
            packageName = "BigSend"
            packageVersion = "0.5.0"
            description = "Send very large files reliably, in original quality."
            vendor = "BigSend"
            windows { menuGroup = "BigSend"; perUserInstall = true; shortcut = true }
        }
    }
}
