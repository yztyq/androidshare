package com.androidshare.home

import android.content.Context
import android.content.pm.PackageManager

/**
 * 主界面的设置项：本机扮演什么角色、对方地址、端口。
 *
 * 用 SharedPreferences 而不是文件，是因为这几个值每次启动都要读，
 * 而且没有多进程写入的并发问题。
 */
class AppSettings(ctx: Context) {

    /** 判角色要用它（telephony 特性只能在 Context 上查），存一份应用级引用，不持有 Activity。 */
    private val ctx: Context = ctx.applicationContext

    private val sp = ctx.getSharedPreferences("androidshare", Context.MODE_PRIVATE)

    /** send = 本机采集屏幕发给对方；recv = 本机监听等对方连进来。 */
    var role: String
        get() = sp.getString(KEY_ROLE, ROLE_SEND) ?: ROLE_SEND
        set(v) = sp.edit().putString(KEY_ROLE, v).apply()

    /** 仅发送端用：接收端 IP。 */
    var host: String
        get() = sp.getString(KEY_HOST, "") ?: ""
        set(v) = sp.edit().putString(KEY_HOST, v.trim()).apply()

    var port: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(v) = sp.edit().putInt(KEY_PORT, v).apply()

    /**
     * 网络共享时允许接入的客户端 MAC。空串表示不限制。
     *
     * 软 AP 的 SSID 一定是可见的——系统 SoftApConfiguration 支持 hidden，
     * 但 cmd wifi 命令行不暴露这个参数，hostapd_cli 的控制面又被 WifiService
     * 封着（实测 PING command timed out）。所以改用白名单在不隐藏 SSID 的
     * 前提下达到同样的效果：别人能看见、能试着连，但转发层直接丢掉。
     */
    var clientMac: String
        get() = sp.getString(KEY_CLIENT_MAC, "") ?: ""
        set(v) = sp.edit().putString(KEY_CLIENT_MAC, v.trim().lowercase()).apply()

    /** 软 AP 的口令。固定在设置里，两端靠同一个值配对。 */
    var apPassphrase: String
        get() = sp.getString(KEY_AP_PWD, DEFAULT_AP_PASSPHRASE) ?: DEFAULT_AP_PASSPHRASE
        set(v) = sp.edit().putString(KEY_AP_PWD, v.trim()).apply()

    /**
     * 上次成功开起来的热点名。
     *
     * 热点名现在由配对的 pairKey 派生，换了活动设备就会变。这里记一份是为了让
     * 看护循环分得清"当前跑着的热点就是我要的那个"还是"还是上一台设备的老热点"：
     * 前者照常认领，后者必须先关掉重开，否则平板永远连不上（它按新名字去找）。
     *
     * 存进 SharedPreferences 而不是只放内存，是为了进程被系统杀掉重启后仍然知道
     * 现在跑的是哪个名字，不会因为内存变量丢了就白重启一次热点、把已连的客户端踢掉。
     */
    var apSsidInUse: String
        get() = sp.getString(KEY_AP_SSID_IN_USE, "") ?: ""
        set(v) = sp.edit().putString(KEY_AP_SSID_IN_USE, v).apply()

    /**
     * 谁当"手机端"（出 SIM、当网关、采集屏幕）：能读 SIM 的那台。
     *
     * 不按谁点了卡片、也不按设置里手选的 role —— 共享方向固定是**手机 → 平板**，
     * 平板点通话共享，仍然是手机把能力借出来。所以只看 android.hardware.telephony：
     * 实测平板 TB375FC 只有 telephony.ims、没有 telephony，红魔则是一整套。
     */
    val isSender: Boolean
        get() = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    /**
     * 用户是否想要一条通道（点了通话 / 短信 / 网络 / 投屏任一卡片）。
     *
     * 为什么要记到设置里：手机侧点卡片时对方往往还没接进热点，ARP 里没有地址，
     * 连接只能等。这个愿望存在这里，[com.androidshare.home.net.SoftApHostService]
     * 每轮看护看到"想连 + 有地址"就自动把链路拉起来，人不用回来再点一次。
     */
    var wantChannel: Boolean
        get() = sp.getBoolean(KEY_WANT_CHANNEL, false)
        set(v) = sp.edit().putBoolean(KEY_WANT_CHANNEL, v).apply()

    companion object {
        const val ROLE_SEND = "send"
        const val ROLE_RECV = "recv"

        /** 与协议、recv.py、wire 上的默认值一致。 */
        const val DEFAULT_PORT = 7301

        /** 软 AP 的 SSID，两端共用。 */
        const val AP_SSID = "AndroidShare"

        /** 默认口令：长于 8 位且带符号，避免被 WPA2 字典直接跑开。 */
        const val DEFAULT_AP_PASSPHRASE = "AndroidShare#2026"

        private const val KEY_ROLE = "role"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_CLIENT_MAC = "clientMac"
        private const val KEY_AP_PWD = "apPassphrase"
        private const val KEY_AP_SSID_IN_USE = "apSsidInUse"
        private const val KEY_WANT_CHANNEL = "wantChannel"
    }
}
