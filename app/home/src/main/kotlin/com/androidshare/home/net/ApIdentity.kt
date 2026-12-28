package com.androidshare.home.net

import com.androidshare.auth.Pairing
import com.androidshare.home.AppSettings
import com.androidshare.pair.PairStore

/**
 * 软 AP 的名字与口令：**由当前活动设备的 pairKey 派生**，两端各算一次即一致。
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
 * ## 为什么不用固定的 "AndroidShare"
 *
 * 固定的名字人人认得出来是同一套软件，邻居天天看到同一串也就记住了。派生出来的
 * 名字每对设备不同（`AS-3f9a2c`），换个对端就换一个，搜到也只是一串看不懂的字符。
 *
 * ## 未配对时的兜底
 *
 * 没有活动设备就退回固定值，让"还没配对就连"这种错误发生在该发生的地方（连接
 * 会失败），而不是让服务崩掉。真正建通道的前提本来就是"先配对"。
 */
object ApIdentity {

    /** 没有配对记录时的兜底名字，与旧版本保持一致。 */
    const val FALLBACK_SSID: String = AppSettings.AP_SSID

    /** 热点名。有活动设备就派生，没有就兜底。 */
    fun ssid(store: PairStore): String =
        store.pairKey()?.let { Pairing.apSsid(it) } ?: FALLBACK_SSID

    /**
     * 热点口令。有活动设备就用派生的 32 位十六进制串（WPA2 允许 8–63），
     * 没有就用设置里那份。
     */
    fun passphrase(store: PairStore, fallback: String): String =
        store.pairKey()?.let { Pairing.apPassphrase(it) } ?: fallback
}
