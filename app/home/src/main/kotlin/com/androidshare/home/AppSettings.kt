package com.androidshare.home

import android.content.Context

/**
 * 主界面的设置项：本机扮演什么角色、对方地址、端口。
 *
 * 用 SharedPreferences 而不是文件，是因为这几个值每次启动都要读，
 * 而且没有多进程写入的并发问题。
 */
class AppSettings(ctx: Context) {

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

    val isSender: Boolean get() = role == ROLE_SEND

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
    }
}
