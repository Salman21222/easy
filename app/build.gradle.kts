plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.salmanstudio.igquickcopy"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.salmanstudio.igquickcopy"
        minSdk = 24
        targetSdk = 34
        versionCode = 11
        versionName = "1.10"
    }

    signingConfigs {
        create("fixed") {
            storeFile = file("igquickcopy-fixed.jks")
            storePassword = "salman_igqc_fixed_key"
            keyAlias = "igquickcopy"
            keyPassword = "salman_igqc_fixed_key"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            signingConfig = signingConfigs.getByName("fixed")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation("androidx.appcompat:appcompat:1.7.0")
}
