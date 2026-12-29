plugins {
    id("java-library")
}

/**
 * Xposed / LSPosed API 的编译期桩。
 *
 * 为什么手写而不是拉 Maven：`de.robv.android.xposed:api` 原本在 jcenter，早就下线了，
 * LSPosed 新版又把 API 挪到了自己的仓库。手写一份只有签名的桩，`compileOnly` 引进来，
 * 既不进 APK，也不依赖任何网络仓库——运行时由 LSPosed 注入真实实现，
 * 因为类名和方法签名完全一致，编译期引用会被解析到框架里的那份。
 *
 * 只写实际用到的成员，用到新的再加，避免抄一整个 Xposed API 进来。
 */
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
