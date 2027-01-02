// 模块级 build 脚本:极简配置,零第三方依赖(纯 Android SDK)
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bmshud.app"
    compileSdk = 34

    // 固定签名: 高德 KEY 绑定 SHA1, 必须每次编译用同一把钥匙(云编译不能每次新生成)
    signingConfigs {
        create("fixed") {
            storeFile = file("../keystore/release.jks")
            storePassword = "bmshud2027"
            keyAlias = "bmshud"
            keyPassword = "bmshud2027"
        }
    }

    defaultConfig {
        applicationId = "com.bmshud.app"
        minSdk = 28
        targetSdk = 34
        versionCode = 12
        versionName = "0.10.1"

        // 只打包 arm64 库: 真机全是 arm64(小米15), 砍掉 v7a/x86 可省约 1/3 体积
        // (APK 140MB 主要是高德地图引擎的 .so, 模拟器/x86 设备用不到)
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        // 高德定位 KEY: 从 local.properties 或环境变量读, 不硬编码进仓库
        // (自用项目也可以直接把 KEY 写在这里)
        val amapKey = (project.findProperty("AMAP_KEY") as String?)
            ?: System.getenv("AMAP_KEY") ?: ""
        manifestPlaceholders["AMAP_KEY"] = amapKey
        buildConfigField("String", "AMAP_KEY", "\"$amapKey\"")

        // 高德 Web 服务 KEY(v0.8 静态地图底图用, 与上面的定位 KEY 是两种类型):
        // 读 gradle property 或环境变量, CI 由 build-apk.yml 注入 secret; 空串时
        // MapBitmapComposer 跳过静态图级直接走瓦片降级链
        val amapWebKey = (project.findProperty("AMAP_WEB_KEY") as String?)
            ?: System.getenv("AMAP_WEB_KEY") ?: ""
        buildConfigField("String", "AMAP_WEB_KEY", "\"$amapWebKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            signingConfig = signingConfigs.getByName("fixed")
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
    // 高德定位不再单独引入: navi-3dmap 内嵌完整定位库(单独引入会 Duplicate class)
    // 高德导航 SDK(自建导航: 算路+实时转向回调)。纯 navi 包 Maven Central 只有
    // 1.9.x 老版, 用 navi-3dmap 绑定包(含3D地图, APK 增量~25MB, 自用可接受)
    implementation("com.amap.api:navi-3dmap:9.5.0_3dmap9.5.0")
    // 搜索也不再单独引入: navi-3dmap 内嵌完整搜索库(PoiSearch 同类名)
}
