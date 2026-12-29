plugins {
    // 三个插件都必须在根声明一次并 apply false，否则子模块里带版本的 alias
    // 会撞上「已在 classpath 但版本未知」——application 和 library 是同一份 AGP。
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
}
