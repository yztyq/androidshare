plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

/**
 * 「安卓互联」的正式应用壳。
 *
 * 采集（phone/app）和接收（app/display-recv）都降成了 library，由这里打包成一个 APK：
 * 用户装的应该是同一个应用，换台设备换个角色，而不是手机一个包、平板一个包。
 */
android {
    namespace = "com.androidshare"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.androidshare"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "v0.1.2"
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
    implementation(project(":phone:app"))
    implementation(project(":app:display-recv"))
    implementation(libs.androidx.core.ktx)
}
