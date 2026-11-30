plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.starlit.vrun.xposed"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.starlit.vrun.xposed"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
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
    // libxposed 现代模块 API。Maven Central 上没有 100 这个 artifact 版本，
    // 最早可用的版本是 101.0.0（对应 libxposed API 101）。
    compileOnly("io.github.libxposed:api:101.0.0")
    compileOnly("androidx.annotation:annotation:1.7.1")
}
