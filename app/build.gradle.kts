// 模块级 build 脚本:极简配置,零第三方依赖(纯 Android SDK)
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bmshud.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bmshud.app"
        minSdk = 28
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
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

// 不引任何第三方库:BLE/定位/通知全部走 Android SDK 原生 API
dependencies {
}
