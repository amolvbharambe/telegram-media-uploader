plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.telegram.uploader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.telegram.uploader"
        minSdk = 26
        targetSdk = 35
        versionCode = 32
        versionName = "1.14.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // Two APK flavors sharing com.telegram.uploader for seamless in-place upgrades:
    // - full: All 4 modes (Native MTProto / TDLib arm64-v8a default + Bot 48 MB + Mac Relay + Local Bot API)
    // - lite: Pure Kotlin/Java (0 native .so libs, 3 modes only, no Native MTProto)
    flavorDimensions += "variant"
    productFlavors {
        create("full") {
            dimension = "variant"
            buildConfigField("boolean", "HAS_MTPROTO", "true")
            buildConfigField("String", "DEFAULT_TRANSPORT", "\"native_mtproto\"")
            buildConfigField("String", "FLAVOR_LABEL", "\"Full (arm64-v8a + TDLib)\"")
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("lite") {
            dimension = "variant"
            buildConfigField("boolean", "HAS_MTPROTO", "false")
            buildConfigField("String", "DEFAULT_TRANSPORT", "\"bot_public\"")
            buildConfigField("String", "FLAVOR_LABEL", "\"Lite (No Native MTProto)\"")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // Non-debuggable personal sideload build signed with local debug keystore for seamless in-place upgrades
        create("personal") {
            initWith(getByName("release"))
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Keep native libs uncompressed & 16 KB page-aligned for Android 15-17 (OP15)
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // WorkManager for robust background uploads and auto-resume
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // OkHttp for streaming resumable multipart uploads
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Storage access framework
    implementation("androidx.documentfile:documentfile:1.0.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
