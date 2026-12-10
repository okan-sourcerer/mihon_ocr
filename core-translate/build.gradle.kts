plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)
}

android {
    namespace = "eu.kanade.tachiyomi.core.translate"

    buildFeatures {
        // Needed for BuildConfig.DEBUG, used to gate diagnostic logging.
        buildConfig = true
    }

    defaultConfig {
        externalNativeBuild {
            cmake {
                abiFilters("arm64-v8a", "x86_64")
                // An unoptimized llama.cpp is unusably slow in debug builds.
                arguments("-DCMAKE_BUILD_TYPE=Release")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
        )
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)

    implementation(libs.text.recognition.chinese)
    implementation(libs.text.recognition.japanese)
    implementation(libs.text.recognition.korean)
    implementation(libs.translate)

    // OPUS-MT real provider (Session 2 — inference)
    implementation(libs.onnxruntime.android)
    // SentencePiece Unigram tokenization is implemented in pure Kotlin
    // (see OpusTokenizer). DJL's sentencepiece JAR only ships x86_64 native
    // binaries and fails to load its JNI on Android — see git history.
    // Model download
    implementation(libs.okhttp.core)

    testImplementation(libs.bundles.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}
