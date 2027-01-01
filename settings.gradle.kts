// bms_hud_app —— 极简 Android 手机端(Phase 4),Gradle Kotlin DSL
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // 高德定位 SDK 的 Maven 仓库
        maven { url = uri("https://repo1.maven.org/maven2/") }
    }
}

rootProject.name = "bms_hud_app"
include(":app")
