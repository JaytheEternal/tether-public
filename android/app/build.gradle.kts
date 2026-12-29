plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jaytheeternal.tether"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jaytheeternal.tether"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "1.1.0"
        // Your Worker's address, prefilled in the app (it can be changed there too). Set it with
        // tetherServer=https://tether.example.com in ~/.gradle/gradle.properties, or leave it empty.
        val server = providers.gradleProperty("tetherServer").getOrElse("").trim().trimEnd('/')
        buildConfigField("String", "DEFAULT_SERVER", "\"$server\"")
        // Native code (ONNX Runtime) only for 64-bit ARM, which every phone from the last several years
        // runs; the 32-bit ARM and x86 copies would add about 55 MB that phones never load.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures { buildConfig = true }

    // Release key: set these four in ~/.gradle/gradle.properties (never in this repo):
    //   tetherKeystore=/full/path/to/tether-release.jks
    //   tetherKeystorePassword=...   tetherKeyAlias=tether   tetherKeyPassword=...
    // Without them, release builds are signed with your debug key, which is fine for your own phone.
    // Updates must be signed with the same key as the installed app, so keep the keystore safe.
    val keystore = providers.gradleProperty("tetherKeystore").orNull
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = providers.gradleProperty("tetherKeystorePassword").get()
                keyAlias = providers.gradleProperty("tetherKeyAlias").getOrElse("tether")
                keyPassword = providers.gradleProperty("tetherKeyPassword").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystore != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    // The Hey Claude models are already compressed; keep them as they are.
    androidResources { noCompress += "onnx" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    // Live link (WebSocket), Hey Claude (on-device models), driving by motion. All free and open source,
    // except Play services location, which is free and already on every phone with Google Play.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
