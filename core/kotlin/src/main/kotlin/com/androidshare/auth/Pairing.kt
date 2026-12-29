package com.androidshare.auth

import java.util.concurrent.ConcurrentHashMap

/**
 * 配对密钥的统一入口。
 *
 * 当前 PSK 由热点口令派生——两端本来就知道这个口令，不需要额外配对交互。
 * 将来换成随机口令或配对码时，只改这里的口令来源，[Auth] 与连接层都不用动。
 *
 * 口令跟随设置里的 `apPassphrase`：改了它，认证密钥跟着变，两端要么都改、
 * 要么就验不过。这是这一层唯一有实际约束力的地方。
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

    @Volatile
    private var active: String = DEFAULT_PASSPHRASE

    /**
     * 配对得到的设备间密钥。一旦配对过，它就优先于口令派生的 PSK——
     * 这样"改热点口令"不再等于"换认证密钥"，两台设备之间的关系由配对决定。
     */
    @Volatile
    private var pairedKey: ByteArray? = null

    private val cache = ConcurrentHashMap<String, ByteArray>()

    /** 当前生效的口令。 */
    fun passphrase(): String = active

    /** 是否有配对密钥在用。 */
    fun isPaired(): Boolean = pairedKey != null

    /**
     * 设置配对密钥（配对成功或启动时从 [com.androidshare.pair.PairStore] 读出来）。
     * 传 null 表示未配对，退回口令派生。
     *
     * 注意：已经建立的连接不会自动换 key，要重连一次才用上新密钥。
     */
    fun usePairKey(key: ByteArray?) {
        pairedKey = key
    }

    /**
     * 切换口令。空值回落到默认，避免设置里被清空后两端算不出同一个 PSK。
     *
     * 切换后旧口令的缓存不删：同进程里可能有连接还在用旧 key 收尾。
     */
    fun use(passphrase: String) {
        val p = passphrase.ifBlank { DEFAULT_PASSPHRASE }
        if (p == active) return
        active = p
        prewarm(p)
    }

    fun psk(passphrase: String = active): ByteArray {
        pairedKey?.let { return it }
        return cache.computeIfAbsent(passphrase) { Auth.derivePsk(it) }
    }

    /**
     * 配对之后软 AP 的口令，由配对密钥派生。
     *
     * 为什么需要它：通道是"配对完成才开"，而热点口令原本是两端各存一份的设置项，
     * 只要有一边改过（哪怕只是测试时改错一个字），平板就永远连不上热点，
     * 表现出来的却是"点了卡片没反应"。同一份 pairKey 派生出同一个口令，
     * 配对成功即同步，人不用记也不用填。
     *
     * 输出是 32 个可打印 ASCII 字符（WPA2 允许 8–63），十六进制所以没有转义问题。
     */
    fun apPassphrase(key: ByteArray): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").apply {
            update(key)
            update("androidshare/softap/v1".toByteArray())
        }.digest()
        val sb = StringBuilder("AS")
        for (i in 0 until 15) sb.append("%02x".format(d[i]))
        return sb.toString()
    }

    /**
     * 配对之后软 AP 的 SSID，同样由配对密钥派生，形如 `AS-3f9a2c`。
     *
     * 为什么连名字也要派生：固定的 "AndroidShare" 会让周围所有人都认得"这是同一套
     * 软件"，日积月累还能被认成"某人的设备"。派生出来的名字每对设备各不相同、
     * 换个对端就换一个，别人看到只是一串看不懂的随机串。
     *
     * 这也顺手解决了隐藏 SSID 的死结：隐藏 AP 在 Android 客户端侧连不上——把
     * WifiConfigStore 里的 hiddenSSID 改成 true 后一开 Wi-Fi 就被 framework 覆盖回
     * false，走不通。改成"可见但名字不认识、口令靠 pairKey 派生"，既省掉隐藏的
     * 麻烦，也达到"别人搜到也用不了、也认不出"的目的。
     *
     * 取 3 字节（6 位十六进制）而不用更长：SSID 太短会撞车，太长在对方系统里
     * 显示被截断；6 位仍有 1600 万种，邻居撞上同一串的概率可以忽略。
     */
    fun apSsid(key: ByteArray): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").apply {
            update(key)
            update("androidshare/ssid/v1".toByteArray())
        }.digest()
        val sb = StringBuilder("AS-")
        for (i in 0 until 3) sb.append("%02x".format(d[i]))
        return sb.toString()
    }

    /**
     * 软 AP 凭据的轮换周期：每 30 分钟一个"场次"。
     *
     * 为什么是时间桶而不是"每次连接时随机生成再传给对端"：两端之间除了这条配对密钥
     * 没有任何先验通道，热点一旦换了名字口令，平板得靠**某种两端都能独立算出**的规则
     * 才知道新值。时间桶正是这种规则——不传参、不会丢、离线重连也算得出来。
     *
     * 30 分钟：太短会让长时间投屏中途被踢一次（热点重建），太长则"每次连接都不同"
     * 退化成"每天都一样"。半小时是两者之间的折中。
     */
    const val AP_ROTATE_MS: Long = 30L * 60 * 1000

    /**
     * 当前场次号。两端时钟只要在同一个 30 分钟窗口里，算出来就相同。
     *
     * 边界附近（比如两端差了几分钟、刚好跨过整点）会算出相邻的两个号，
     * 所以连接侧要按"当前、上一场、下一场"三个候选依次试，见 ApIdentity.candidates。
     */
    fun apSession(nowMs: Long): Long = nowMs / AP_ROTATE_MS

    /** 带场次的软 AP 口令。场次参与摘要，所以每 30 分钟换一个。 */
    fun softApPassphrase(key: ByteArray, session: Long): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").apply {
            update(key)
            update("androidshare/softap/v2/$session".toByteArray())
        }.digest()
        val sb = StringBuilder("AS")
        for (i in 0 until 15) sb.append("%02x".format(d[i]))
        return sb.toString()
    }

    /**
     * 带场次的软 AP 名字，形如 `AS3f9a2c`：名字和口令一起换，光换口令挡不住"认得出是同一台"。
     *
     * **SSID 里不能出现连字符**（原来是 `"AS-" + hex`）。手机侧靠
     * `cmd wifi start-softap <ssid> wpa2 <pwd> -b 2` 起热点，那个 argparse 会把
     * `-3f9a2c` 当成未知选项，整条命令失败、错误只写 stderr、stdout 是空串；
     * 上层读到空串就当成功，把 `apSsidInUse` 写成这个名字，看护循环再也不会重建，
     * 界面就永远停在"等待对方连接"（实测把名字换成 ASF8076F 立刻正常，wlan2 拿到 IP）。
     */
    fun softApSsid(key: ByteArray, session: Long): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").apply {
            update(key)
            update("androidshare/ssid/v2/$session".toByteArray())
        }.digest()
        val sb = StringBuilder("AS")
        for (i in 0 until 3) sb.append("%02x".format(d[i]))
        return sb.toString()
    }

    /**
     * 预热。
     *
     * 手机侧是在 onStartCommand 的主线程上构造 [com.androidshare.transport.CshrLink]
     * 的，第一次点"投屏"会连带在主线程算一遍 PBKDF2，卡上一下。界面起来后先用
     * 后台线程算好，真正连接时就是缓存命中。
     *
     * 预热失败不报错：真连接时会重算，错误在连接线程上暴露，比在这里吞掉更清楚。
     */
    fun prewarm(passphrase: String = active) {
        if (cache.containsKey(passphrase)) return
        Thread({
            try {
                psk(passphrase)
            } catch (_: Throwable) {
            }
        }, "as-psk-prewarm").apply { isDaemon = true }.start()
    }
}
