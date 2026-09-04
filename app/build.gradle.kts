plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.boostx"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.boostx"
        // 26 is the real floor: the app is built around a foreground service and a
        // notification channel, both of which are Oreo APIs. Below it the first
        // startForegroundService() call is a hard crash, not a degraded experience.
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // ONNX Runtime ships a native library per ABI and they dominate the APK: all four
            // ABIs is ~20 MB, arm64 alone is ~7 MB. Every device that can install this app
            // (minSdk 26, so 2017 onward) is arm64, so the other three would be dead weight.
            //
            // Nothing breaks where the library is missing — an x86_64 emulator, say:
            // NeuralEngine catches the load failure and the chain runs voicing-only. Add an
            // ABI back here if that path ever needs to actually denoise.
            abiFilters += listOf("arm64-v8a")
        }
    }

    androidResources {
        // عربي فقط: يمنع تجميع نصوص AppCompat/Material بعشرات اللغات داخل الحزمة.
        localeFilters += listOf("ar")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    testOptions {
        // The hardware maths is pure, but it reads android.* constants — keep stubbed
        // framework calls returning defaults instead of throwing.
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)

    // Inference runtime for the GTCRN speech-enhancement model in assets/. MIT licensed,
    // which GPL-3.0 can absorb. See app/src/main/assets/MODEL_LICENSE.
    //
    // Stock package, not `onnxruntime-android-qnn`, and the reason is worth recording because
    // the download sizes argue the other way: the QNN artifact is 9 MB against the stock 49.5,
    // since it ships arm64-v8a alone. Installed, it inverts completely. Its Qualcomm libraries
    // decompress to roughly 200 MB — libQnnHtpPrepare.so alone is 83 MB, and a separate Skel
    // library ships for every Hexagon generation from V68 to V81. A measured build came out at
    // 209 MB against 33 MB here.
    //
    // That is an untenable price for a 23.7 K-parameter model, and pruning the unused Skel
    // libraries does not rescue it — HtpPrepare is needed to compile the graph on device and
    // is most of the weight by itself. The Hexagon NPU is still reachable through NNAPI, which
    // costs nothing extra; see Accelerator.NNAPI.
    implementation(libs.onnxruntime.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)


}