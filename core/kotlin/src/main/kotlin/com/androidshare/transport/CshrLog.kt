package com.androidshare.transport

import android.util.Log

/**
 * 链路层的日志出口。
 *
 * 为什么不在 core 里直接写文件：core 不能反向依赖 app（`FileLog` 在 app/home 里），
 * 但两台真机的 logcat 都读不出来（`logcat -d` 一行不给，root 也不行），
 * 连接层"为什么没连上、为什么被判死"这类问题就完全看不见——实测平板侧只留下
 * 一句"链路启动"，后面 onConnected 有没有回调、心跳有没有发出去，全是空白。
 *
 * 所以这里留一个可注入的 sink：app 起来时把它接到文件日志上，core 只管往里写。
 * 没接的时候（PC 端工具、单元测试）行为退化成只用 Log，不报错。
 */
object CshrLog {

    /** 由 app 注入，签名与 FileLog.i(tag, msg) 一致。 */
    @Volatile
    var sink: ((String, String) -> Unit)? = null

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        sink?.invoke(tag, msg)
    }

    fun w(tag: String, msg: String) {
        Log.w(tag, msg)
        sink?.invoke(tag, "W/$msg")
    }

    /** 细节日志：仍然落盘（真机 logcat 读不出来，只写 Log 就等于没写）。 */
    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
        sink?.invoke(tag, "D/$msg")
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(tag, msg, t)
        val tail = t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""
        sink?.invoke(tag, "E/$msg$tail")
    }
}
