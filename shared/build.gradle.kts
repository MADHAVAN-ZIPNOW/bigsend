// Shared protocol code: chunking, hashing, J-PAKE, HKDF, ChaCha20-Poly1305, resume, transfer protocol, compression interface.
// Pure Kotlin on the JVM, so the same classes run in the Android app and in the Windows desktop app.
// (Android and desktop both run on the JVM, so a Kotlin/JVM library is the simplest shared module. Turning it into Kotlin
//  Multiplatform commonMain only matters for iOS, which is the Phase 9B decision.)
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    api("org.bouncycastle:bcprov-jdk18on:1.80")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    // zstd: the Android app brings its own aar with Android natives, the desktop app brings the plain jar with Windows natives.
    compileOnly("com.github.luben:zstd-jni:1.5.6-9")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.github.luben:zstd-jni:1.5.6-9")
}

tasks.test {
    maxHeapSize = "2g"
    // The 2 GB fault test is opt-in (BIGSEND_BIG=1); pass the variable through to the test JVM.
    environment("BIGSEND_BIG", System.getenv("BIGSEND_BIG") ?: "0")
}
