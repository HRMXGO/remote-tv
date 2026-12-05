// Android shell (lane `android`): Compose UI, speech, system surfaces, LocalModel adapters.
// All brain logic comes from :shared (see docs/impl2/SHARED_API.md).
plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}

android {
    namespace = "app.remotetv.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.remotetv.android"
        minSdk = 31            // on-device SpeechRecognizer (Android 12+), Gemini Nano needs 31+ too
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // Phones are arm64; x86_64 keeps the emulator working. Drops ~half of LiteRT's native size.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        // Default fallback model (LiteRT-LM): ungated Apache-2.0 Qwen2.5 1.5B q8. Gemma 3 1B int4 is
        // gated on Hugging Face (needs an account token); its URL can be set in Settings.
        buildConfigField("String", "DEFAULT_MODEL_URL",
            "\"https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        release {
            // R8: shrink, optimize and obfuscate the code, then drop unused resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties",
            "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        // LiteRT-LM and ML Kit GenAI ship Kotlin 2.4 metadata; the repo's compiler is older.
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

dependencies {
    implementation(project(":shared"))

    val composeBom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    // LocalModel chain: 1) Gemini Nano via ML Kit GenAI Prompt API (AICore), 2) LiteRT-LM.
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta5")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.1")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
