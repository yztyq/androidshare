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

    /**
     * 带背压的发送：链路发送队列满时**等一会儿再发**，而不是把这一块丢掉。
     *
     * 原来 [send] 是非阻塞入队（CshrConn 的队列 64 帧深），传大文件时发送方一秒能塞几百个
     * 64KiB 块，队列瞬间满，`send` 返回 false，两侧都当成"发送失败"直接把传输判死：
     *  - 平板推文件：推到 4MB 左右就报"搬运失败"（手机还没收到 PUT）；
     *  - 手机发文件：中间少几块，落盘的文件是坏的。
     * 丢帧比慢更糟——慢只是等，丢帧等于悄悄改坏数据。这里改成自旋等队列腾位置，
     * 只有链路真的没了（sender 被置空）或等超时才返回 false。
     */
    fun sendWait(payload: ByteArray, timeoutMs: Long = 20_000): Boolean {
        var cur = sender ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (sender !== cur) {
                // 链路重连会换 sender；换了就用新的，变成 null 说明断了
                cur = sender ?: return false
            }
            val ok = try {
                cur(CshrFrame.DATA, payload)
            } catch (t: Throwable) {
                Log.w(TAG, "文件帧发送异常", t)
                false
            }
            if (ok) return true
            if (System.currentTimeMillis() > deadline) {
                Log.w(TAG, "发送队列一直满，${timeoutMs}ms 后放弃 ${payload.size} 字节")
                return false
            }
            try {
                Thread.sleep(3)
            } catch (e: InterruptedException) {
                return false
            }
        }
    }
}
