plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

/**
 * 接收侧（平板/PC 替身）。同样降成 library，由 app/home 统一打包。
 * ReceiverActivity 保留为全屏投屏视图，入口从主界面的「投屏」卡片进。
 */
android {
    namespace = "com.androidshare.recv"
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
