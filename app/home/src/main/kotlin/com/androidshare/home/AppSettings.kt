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

    val isSender: Boolean get() = role == ROLE_SEND

    companion object {
        const val ROLE_SEND = "send"
        const val ROLE_RECV = "recv"

        /** 与协议、recv.py、wire 上的默认值一致。 */
        const val DEFAULT_PORT = 7301

        private const val KEY_ROLE = "role"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
    }
}
