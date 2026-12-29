package com.androidshare.home.net

import com.androidshare.auth.Pairing
import com.androidshare.home.AppSettings
import com.androidshare.pair.PairStore

/**
 * 软 AP 的名字与口令：**由当前活动设备的 pairKey + 时间场次派生**，两端各算一次即一致。
 *
 * ## 为什么是"派生"而不是"传参"
 *
 * 曾经想的是"确认连接时把 SSID 和口令通过蓝牙告诉对方"。问题在于这条蓝牙链路
 * 一问一答之后就断了，而开热点要 5–15 秒——中途任何一步超时、重连、App 被切到后台，
 * 参数就丢了，发起方还得重扫一遍再发一次，失败面比收益大得多。
 *
 * pairKey 在配对那一刻两端就已经一致，派生是纯计算，不会丢也不会不同步。
 * 于是"确认连接"只需决定**要不要连**，而"连哪个热点"永远有确定答案。
 *
 * ## 为什么要带场次（时间桶）
 *
 * 只用 pairKey 派生的话，名字口令一辈子不变——同一对设备永远是 `AS-6a81e9`，
 * 口令也一字不动，"每次连接都不同"无从谈起。加上一个 30 分钟的场次号（见
 * [Pairing.AP_ROTATE_MS]），两端各自按本机时钟算，就能在没有任何先验通道的前提下
 * 同步换名字和口令。
 *
 * 边界会有误差：两端时钟差几分钟、或正好跨过整点，就会一个在上一场、一个在下一场。
 * 所以 [candidates] 给出"当前、上一场、下一场"三个候选，连接侧依次试，试上哪个算哪个。
 *
 * ## 为什么不用固定的 "AndroidShare"
 *
 * 固定的名字人人认得出来是同一套软件，邻居天天看到同一串也就记住了。派生出来的
 * 名字每对设备、每个场次都不同（`AS-3f9a2c`），搜到也只是一串看不懂的字符。
 *
 * ## 未配对时的兜底
 *
 * 没有活动设备就退回固定值，让"还没配对就连"这种错误发生在该发生的地方（连接
 * 会失败），而不是让服务崩掉。真正建通道的前提本来就是"先配对"。
 */
object ApIdentity {

    /** 没有配对记录时的兜底名字，与旧版本保持一致。 */
    const val FALLBACK_SSID: String = AppSettings.AP_SSID

    /** 一个具体场次的凭据：名字 + 口令 + 它是哪一场。 */
    data class Cred(val ssid: String, val pass: String, val session: Long)

    /** 当前场次号。 */
    fun session(now: Long = System.currentTimeMillis()): Long = Pairing.apSession(now)

    /** 本场次该用的热点名。有活动设备就派生，没有就兜底。 */
    fun ssid(store: PairStore, session: Long = session()): String =
        store.pairKey()?.let { Pairing.softApSsid(it, session) } ?: FALLBACK_SSID

    /**
     * 本场次该用的热点口令。有活动设备就用派生的 32 位十六进制串（WPA2 允许 8–63），
     * 没有就用设置里那份。
     */
    fun passphrase(store: PairStore, fallback: String, session: Long = session()): String =
        store.pairKey()?.let { Pairing.softApPassphrase(it, session) } ?: fallback

    /**
     * 连接侧要试的凭据列表，顺序即优先级：当前场次 → 上一场 → 下一场。
     *
     * 上一场对应"手机还停在旧热点上（看护循环跨场次重建热点时，正在通话/投屏会被推迟）"，
     * 下一场对应"手机时钟比平板快、先跨过了整点"。三种都可能，一起试最省事。
     */
    fun candidates(
        store: PairStore,
        fallbackSsid: String,
        fallbackPass: String,
        now: Long = System.currentTimeMillis(),
    ): List<Cred> {
        val key = store.pairKey() ?: return listOf(Cred(fallbackSsid, fallbackPass, 0))
        val base = Pairing.apSession(now)
        return listOf(base, base - 1, base + 1).distinct().map { s ->
            Cred(Pairing.softApSsid(key, s), Pairing.softApPassphrase(key, s), s)
        }
    }
}
