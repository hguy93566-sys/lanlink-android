plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.supermanh.lanlink"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.supermanh.lanlink"
        minSdk = 24
        targetSdk = 34
        versionCode = 24
        versionName = "2.2-Turbo"
    }

    signingConfigs {
        create("release") {
            storeFile = file("lanlink-release.jks")
            storePassword = "lanlink2026password"
            keyAlias = "lanlink"
            keyPassword = "lanlink2026password"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}
