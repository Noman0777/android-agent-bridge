plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.brantley.agentbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.brantley.agentbridge"
        minSdk = 30
        targetSdk = 35
        versionCode = 7
        versionName = "0.4.3"

        // The voice layer's native libs (sherpa-onnx, ONNX Runtime, Vosk)
        // ship arm64 + armv7 only. The target phone (Galaxy A16) is
        // arm64-v8a. Restricting ABIs also drops the x86 libonnxruntime.so
        // that the static-link sherpa AAR still carries for x86, which
        // would otherwise duplicate onnxruntime-android's copy.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    val keystoreFile = System.getenv("ABRIDGE_KEYSTORE_FILE").orEmpty()
    val keystorePassword = System.getenv("ABRIDGE_KEYSTORE_PASSWORD").orEmpty()
    val hasReleaseKeystore = keystoreFile.isNotBlank() && keystorePassword.isNotBlank()
    if (hasReleaseKeystore) {
        signingConfigs {
            create("ciRelease") {
                storeFile = file(keystoreFile)
                storePassword = keystorePassword
                keyAlias = System.getenv("ABRIDGE_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "abridge"
                keyPassword = System.getenv("ABRIDGE_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: keystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("ciRelease")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // The sherpa static-link AAR and onnxruntime-android both ship
    // libonnxruntime.so. The ndk abiFilters above drop x86 from the APK,
    // but mergeDebugNativeLibs still fails on the duplicate x86 copy
    // before the filter applies — pick the first copy for every ABI.
    packaging {
        jniLibs {
            pickFirsts += "lib/**/libonnxruntime.so"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.car.app)
    implementation(libs.androidx.lifecycle.livedata)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Arya voice layer (v0.4.0) — see V04-DESIGN.md for the library notes.
    implementation(libs.onnxruntime.android)
    // vosk-android transitively pulls net.java.dev.jna:jna as a plain JAR,
    // which duplicates the JNA AAR declared below (checkDebugDuplicateClasses
    // fails on ~140 com.sun.jna classes). Exclude it here and keep only the
    // direct AAR.
    implementation(libs.vosk.android) {
        exclude(group = "net.java.dev.jna", module = "jna")
    }
    implementation(libs.jna)
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.3.aar"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
