plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

android {
    namespace = "com.comefollowreed"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.comefollowreed"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Sign with debug keystore for local testing.
            // Replace with a real keystore before publishing to Play Store.
            signingConfig = signingConfigs.getByName("debug")

            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        // Used to gate verbose diagnostic logging (MlKitTts) out of release builds.
        buildConfig = true
    }
    androidResources {
        // The bundled Kokoro model is already compressed ONNX; don't let AAPT2 try to re-process it.
        noCompress += listOf("onnx", "bin")
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true // sherpa-onnx loads its native libs from the APK
        }
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.jsoup)
    // sherpa-onnx is vendored: Tts.kt in src/main/java/com/k2fsa/sherpa/onnx
    // plus prebuilt native libs in src/main/jniLibs (v2.0.3 GitHub release).
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation("com.google.mlkit:genai-text-to-speech:1.0.0-alpha2")

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
