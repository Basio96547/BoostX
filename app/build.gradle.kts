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
            // This build targets two real devices only — Galaxy S21 (`lahaina`) and Galaxy
            // S25 Ultra (`sun`), both arm64 — see HardwareProfile.FLAGSHIP_BOARDS. Every device
            // that can install this app (minSdk 26, so 2017 onward) is arm64 regardless.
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

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)


}