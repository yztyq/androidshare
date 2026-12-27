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
    }
}

rootProject.name = "androidshare"

// 目前只有投屏这一块是 Kotlin 模块；HAL / transport / phone-app 后续按需加进来
include(":core:kotlin")
