package com.androidshare.home.file

import android.util.Log
import com.androidshare.transport.CshrFrame

/**
 * 文件互传这条业务的收发总线。
 *
 * 和 [com.androidshare.home.telecom.CallBus] 同一个思路：链路层（[com.androidshare.home.LinkService]
 * 与 [com.androidshare.home.LinkServerService]）在连接建立时把 [sender] 注入进来，
 * 文件模块不 import 任何链路类，链路没起来时发送立刻返回 false，而不是空指针崩在读循环里。
 *
 * 两端用的是同一份 APK，所以这里只放"怎么发"和"reqId 怎么分"，不放"谁来处理"：
 * 手机侧由 [FileHost] 处理请求，平板侧由 [FileClient] 发请求、收响应，各管各的。
 */
object FileLink {

    private const val TAG = "AndroidShareFile"

    /** 链路启动时注入；断开时置空。 */
    @Volatile
    var sender: ((Int, ByteArray) -> Boolean)? = null

    /** 本机每提一个请求取一个号，收到回执时靠它找回是谁在等。 */
    private var seq = 1

    @Synchronized
    fun nextReqId(): Int {
        var v = seq + 1
        if (v > 0x7FFF) v = 2
        seq = v
        return v
    }

    fun send(payload: ByteArray): Boolean {
        val s = sender ?: run {
            Log.w(TAG, "链路未就绪，文件帧丢弃 ${payload.size} 字节")
            return false
        }
        return try {
            s(CshrFrame.DATA, payload)
        } catch (t: Throwable) {
            Log.w(TAG, "文件帧发送失败", t)
            false
        }
    }
}
