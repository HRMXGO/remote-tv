import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library") apply false
}

val ktor = "3.2.3"
val coroutines = "1.10.2"
val serialization = "1.9.0"

// Android target needs the Android SDK (ANDROID_HOME or local.properties sdk.dir).
val sdkDir: String? = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    ?: rootProject.file("local.properties").takeIf { it.exists() }?.readLines()
        ?.firstOrNull { it.startsWith("sdk.dir=") }?.substringAfter("sdk.dir=")
val withAndroid = (findProperty("remotetv.android")?.toString() ?: "true").toBoolean() && sdkDir != null
if (withAndroid) apply(plugin = "com.android.library")

kotlin {
    jvmToolchain(17)
    jvm()
    if (withAndroid) {
        androidTarget()
    }
    val xcf = XCFramework("Shared")
    listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach {
        it.binaries.framework {
            baseName = "Shared"
            isStatic = true
            xcf.add(this)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutines")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:$serialization")
            implementation("io.ktor:ktor-client-core:$ktor")
            implementation("io.ktor:ktor-client-websockets:$ktor")
            implementation("io.ktor:ktor-network:$ktor")
            implementation("io.ktor:ktor-network-tls:$ktor")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutines")
        }
        jvmMain.dependencies {
            implementation("io.ktor:ktor-client-okhttp:$ktor")
        }
        if (withAndroid) {
            androidMain.dependencies {
                implementation("io.ktor:ktor-client-okhttp:$ktor")
            }
        }
        iosMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:$ktor")
        }
    }
}

if (withAndroid) {
    extensions.configure<com.android.build.gradle.LibraryExtension>("android") {
        namespace = "app.remotetv.shared"
        compileSdk = 36
        defaultConfig { minSdk = 26 }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
    }
}

tasks.withType<Test>().configureEach {
    // Python oracle (simulator, mock executor, eval set) lives in ../../hub
    systemProperty("remotetv.repo", rootProject.projectDir.parentFile.absolutePath)
    testLogging { events("failed"); showStandardStreams = false; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
