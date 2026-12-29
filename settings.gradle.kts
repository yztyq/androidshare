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

// 设备自环演示：不需要手机、不需要传输层，本机验证「编码→分片→重组→解码→上屏」
include(":app:display-demo")

// 平板侧接收端：监听 TCP，收手机采集端发来的流并出画面
include(":app:display-recv")

// 手机侧采集端：MediaProjection → VirtualDisplay → 硬编 → 分片 → 发送
include(":phone:app")

// 正式应用壳：一个 APK 两副面孔，采集与接收都作为 library 被它打包
include(":app:home")

// LSPosed 侧：Xposed API 编译期桩 + 把 OPPO vircomm 数据面桥到 AndroidShare TCP 的模块
include(":lsp:xposed-api-stub")
include(":lsp:vircomm")

// LSPosed 侧：把自带拨号器 / 短信应用的呼出改投到安卓互联通道
include(":lsp:nativedial")
