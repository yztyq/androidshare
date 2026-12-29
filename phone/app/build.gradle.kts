plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

/**
 * 采集侧（手机）。原来是 application，现在降成 library 由 app/home 统一打包：
 * 用户装的应该是"安卓互联"这一个应用，而不是手机一个包、平板一个包。
 *
 * 注意 `applicationId` 跟着一起删了 —— library 不要它，包名统一由 app/home 定。
 * 权限声明留着，库的 manifest 会被 merge 进最终 APK。
 */
android {
    namespace = "com.androidshare.capture"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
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
    implementation(project(":core:kotlin"))
    implementation(libs.androidx.core.ktx)
}
