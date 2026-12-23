plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "io.dsh.todaywmhook"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.dsh.todaywmhook"
        minSdk = 26
        targetSdk = 36
        // 版本号约定（2026-12-23 定）：versionName 用三段补丁号小步递增，如 5.7.1 / 5.7.2 / 5.7.3；
        // 大版本只在不兼容改动时升。versionCode 每次发版仍必须 +1（Android 靠它判断升级）
        versionCode = 50
        versionName = "5.7.17"
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}
dependencies {
    // libxposed 现代 API（LSPosed 2.x 实现 API 102），仅编译期，运行时由框架提供
    compileOnly("io.github.libxposed:api:102.0.0")
    // 模块 App 侧与框架通信（激活状态/作用域/远程配置），需打包进 APK
    implementation("io.github.libxposed:service:102.0.0")
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.0")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.0")
    implementation("androidx.activity:activity-compose:1.9.3")
}

// miuix 0.9.0 的 AAR 元数据要求 compileSdk 37，本环境只有 36，跳过元数据检查
tasks.configureEach {
    if (name.startsWith("check") && name.endsWith("AarMetadata")) {
        enabled = false
    }
}

// 关闭 release lint vital（离线环境跑不了 lint）
android {
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
