package com.androidshare.home

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 同时写 logcat 和私有目录下的文件日志。
 *
 * 为什么要有文件日志：红魔那台机器上 logcat 完全读不出来（`logcat -d` 连一行都
 * 不给，root 也不行），出了"服务起来了但不监听""热点没开成"这类问题，只能靠猜。
 * 落到 `filesDir/as.log` 之后，用 adb 以 root 读这个文件就能看到完整过程。
 *
 * 只留最近一段：文件超过 256 KB 就清空重来，省得无限长。
 */
object FileLog {

    private const val MAX_BYTES = 256 * 1024L

    @Volatile
    private var file: File? = null

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "as.log")
        // 链路层（core 模块）的日志也接到这个文件上。
        // 两台真机的 logcat 都读不出来（`logcat -d` 一行不给，root 也不行），
        // 连接层不落文件的话，"为什么没连上、为什么被判心跳超时"永远只能靠猜——
        // 本轮就是靠这条才看清平板只打了"链路启动"、onConnected 根本没回来。
        com.androidshare.transport.CshrLog.sink = { tag, msg -> i(tag, msg) }
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        append(tag, "I", msg)
    }

    fun w(tag: String, msg: String) {
        Log.w(tag, msg)
        append(tag, "W", msg)
    }

    /** 带异常的重载：调用点从 `Log.w(tag, msg, t)` 平移过来时不必逐句改写法。 */
    fun w(tag: String, msg: String, t: Throwable?) {
        Log.w(tag, msg, t)
        append(tag, "W", msg + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(tag, msg, t)
        append(tag, "E", msg + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
    }

    private fun append(tag: String, level: String, msg: String) {
        runCatching {
            val f = file ?: return
            if (!f.exists()) f.parentFile?.mkdirs()
            if (f.length() > MAX_BYTES) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $level/$tag: $msg\n")
        }
    }
}
