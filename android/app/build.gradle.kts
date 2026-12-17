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
        versionCode = 2
        versionName = "0.2.0"
        // Your Worker's address, prefilled in the app (it can be changed there too). Set it with
        // tetherServer=https://tether.example.com in ~/.gradle/gradle.properties, or leave it empty.
        val server = providers.gradleProperty("tetherServer").getOrElse("").trim().trimEnd('/')
        buildConfigField("String", "DEFAULT_SERVER", "\"$server\"")
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with your debug key, which is fine for sideloading onto your own phone. Updates must be
            // signed with the same key, so keep ~/.android/debug.keystore (or set up a release key).
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
}
