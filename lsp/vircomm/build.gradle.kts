plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.androidshare.vircomm"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.androidshare.vircomm"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    // Xposed API 只在编译期可见，运行时由 LSPosed 注入，绝不能打进 APK
    compileOnly(project(":lsp:xposed-api-stub"))
}
