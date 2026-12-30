plugins {
    alias(libs.plugins.android.application)
}

/**
 * 原生界面注入模块：把系统自带拨号器 / 短信应用的呼出与发送改走安卓互联通道。
 *
 * 这是独立 APK，不是「第二个软件」：它没有界面、没有入口，只在 LSPosed 里
 * 勾选作用域后往 com.android.contacts、com.android.mms 两个进程里注入几十行 hook。
 * 之所以不能塞进主 APK：模块的作用域进程需要 LSPosed 单独加载本包，
 * 与主 APK 的 priv-app 身份、ClassLoader 混在一起会互相干扰。
 */
android {
    namespace = "com.androidshare.nativedial"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.androidshare.nativedial"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "v0.1.2"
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
    // Xposed API 只在编译期可见，运行时由 LSPosed 注入；打进 APK 会与框架类冲突
    compileOnly(project(":lsp:xposed-api-stub"))
}
