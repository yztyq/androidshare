package com.androidshare.auth

import java.util.concurrent.ConcurrentHashMap

/**
 * 配对密钥的统一入口。
 *
 * 当前 PSK 由热点口令派生——两端本来就知道这个口令，不需要额外配对交互。
 * 将来换成随机口令或配对码时，只改这里的口令来源，[Auth] 与连接层都不用动。
 *
 * PBKDF2 迭代 12 万次在手机上约几十毫秒，重连频繁时反复算会拖慢握手，
 * 所以按口令缓存。缓存值是共享数组，调用方**只读不改**。
 */
object Pairing {

    /**
     * 默认口令，与软 AP 的默认口令保持一致。
     *
     * 注意：这一串在公开仓库里，所以它只保证"能算出一致的 PSK"，
     * 不构成安全边界。真正的门槛要等随机口令上线。
     */
    const val DEFAULT_PASSPHRASE = "AndroidShare#2026"

    private val cache = ConcurrentHashMap<String, ByteArray>()

    fun psk(passphrase: String = DEFAULT_PASSPHRASE): ByteArray =
        cache.computeIfAbsent(passphrase) { Auth.derivePsk(it) }

    /**
     * 预热。
     *
     * 手机侧是在 onStartCommand 的主线程上构造 [com.androidshare.transport.CshrLink]
     * 的，第一次点"投屏"会连带在主线程算一遍 PBKDF2，卡上一下。界面起来后先用
     * 后台线程算好，真正连接时就是缓存命中。
     *
     * 预热失败不报错：真连接时会重算，错误在连接线程上暴露，比在这里吞掉更清楚。
     */
    fun prewarm(passphrase: String = DEFAULT_PASSPHRASE) {
        if (cache.containsKey(passphrase)) return
        Thread({
            try {
                psk(passphrase)
            } catch (_: Throwable) {
            }
        }, "as-psk-prewarm").apply { isDaemon = true }.start()
    }
}
