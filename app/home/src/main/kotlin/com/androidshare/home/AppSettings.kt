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

    /** 投屏端口（平板侧 MirrorService 监听、手机采集端去连）。 */
    var port: Int
        get() = sp.getInt(KEY_PORT, DEFAULT_PORT)
        set(v) = sp.edit().putInt(KEY_PORT, v).apply()

    /**
     * 通信共享端口：手机侧 LinkServerService 监听、平板侧 LinkService 去连。
     *
     * 必须和投屏分开。以前两边都用 DEFAULT_PORT=7301，平板既监听 7301 投屏、
     * 又被要求监听/连接 7301 的通信共享链路，一条端口被两个业务抢；
     * 连错端口的表现就是"通道明明通了，但拨号短信没反应"。
     */
    var channelPort: Int
        get() = sp.getInt(KEY_CHANNEL_PORT, CHANNEL_PORT)
        set(v) = sp.edit().putInt(KEY_CHANNEL_PORT, v).apply()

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

    /** 上次开起来的热点口令，和 [apSsidInUse] 配对使用，授权应答时一起发给对端。 */
    var apPassInUse: String
        get() = sp.getString(KEY_AP_PASS_IN_USE, "") ?: ""
        set(v) = sp.edit().putString(KEY_AP_PASS_IN_USE, v).apply()

    /**
     * 对端（手机）在"同意建连"的 ACCEPT 包里直接报过来的热点凭据。
     *
     * 以前平板要自己按 pairKey + 时间场次去猜热点名和口令：两端的场次桶差一点点、
     * 或者口令在服务重启时换了一版，猜出来的就是错的，只能三个候选轮流 connect-network
     * 全部失败（真机就是这样连不上）。改成由手机直接报，一次就对。
     */
    var peerApSsid: String
        get() = sp.getString(KEY_PEER_AP_SSID, "") ?: ""
        set(v) = sp.edit().putString(KEY_PEER_AP_SSID, v.trim()).apply()

    var peerApPass: String
        get() = sp.getString(KEY_PEER_AP_PASS, "") ?: ""
        set(v) = sp.edit().putString(KEY_PEER_AP_PASS, v.trim()).apply()

    /**
     * 谁当"手机端"（出 SIM、当网关、采集屏幕）：能读 SIM 的那台。
     *
     * 不按谁点了卡片、也不按设置里手选的 role —— 共享方向固定是**手机 → 平板**，
     * 平板点通话共享，仍然是手机把能力借出来。判定收在 [Role] 里统一做，这里只转发，
     * 免得两处各写一份 hasSystemFeature、以后又漂移。
     */
    val isSender: Boolean
        get() = Role.isPhone(ctx)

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

        /** 投屏默认端口。与协议、recv.py、wire 上的默认值一致。 */
        const val DEFAULT_PORT = 7301

        /** 通信共享默认端口：手机监听、平板去连。固定与投屏错开。 */
        const val CHANNEL_PORT = 7303

        /** 软 AP 的 SSID，两端共用。 */
        const val AP_SSID = "AndroidShare"

        /** 默认口令：长于 8 位且带符号，避免被 WPA2 字典直接跑开。 */
        const val DEFAULT_AP_PASSPHRASE = "AndroidShare#2026"

        private const val KEY_ROLE = "role"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_CHANNEL_PORT = "channelPort"
        private const val KEY_CLIENT_MAC = "clientMac"
        private const val KEY_AP_PWD = "apPassphrase"
        private const val KEY_AP_SSID_IN_USE = "apSsidInUse"
        private const val KEY_AP_PASS_IN_USE = "apPassInUse"
        private const val KEY_PEER_AP_SSID = "peerApSsid"
        private const val KEY_PEER_AP_PASS = "peerApPass"
        private const val KEY_WANT_CHANNEL = "wantChannel"
    }
}
