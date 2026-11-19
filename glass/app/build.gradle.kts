plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rokidflipper.glass"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rokidflipper.glass"
        // CXR-S(cxr-service-bridge)的 AAR 声明 minSdkVersion=28,所以这里不能再是 24
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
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
}

dependencies {
    // 眼镜端 CXR-S SDK
    implementation("com.rokid.cxr:cxr-service-bridge:1.7.3")
}
