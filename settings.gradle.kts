pluginManagement {
    plugins {
        id("com.android.application") version "8.9.1" apply false
        id("org.jetbrains.kotlin.android") version "2.3.20" apply false
        id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
    }
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}
rootProject.name = "TodayWmHook"
