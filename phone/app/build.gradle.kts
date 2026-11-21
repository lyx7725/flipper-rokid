import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rokidflipper.phone"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.rokidflipper.phone"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // 只用 Android 自带的蓝牙接口,不引入 protobuf 或 Nordic 库
    // OnBackPressedCallback 需要 activity-ktx
    implementation("androidx.activity:activity-ktx:1.8.2")
    // CXR-L:手机端与眼镜会话(client-l 会带上 cxr-service-bridge / coroutines / gson)
    implementation("com.rokid.cxr:client-l:1.1.2")
}
