package com.androidshare.transport

import android.util.Log
import com.androidshare.auth.Auth
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 手机侧客户端链路：连 PC/平板、发帧、断线自动重连。
 *
 * 连接本身（读写队列、心跳、判死）在 [CshrConn] 里，这里只负责**拨号与重连**：
 * 退避 1/2/4/8/16/30 s 带 ±25% 抖动，与 `transport/cshr/reconnect.py` 对齐。
 *
 * 心跳 1.5 s 一次、3 s 判死——协议 §7 为此把原来的 5 s / 3 次改掉了，
 * 15 s 检测过不了「断网 5 s 内恢复」验收。
 */
class CshrLink(
    private val host: String,
    private val port: Int,
    private val deviceName: String,
    private val caps: Int = 0,
    private val listener: Listener,
    private val sendQueueDepth: Int = 64,
    private val psk: ByteArray? = null,
) {

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onFrame(frame: CshrFrame.Frame)

        /** 对端 HELLO 解析出来之后回调，此时才知道它叫什么、支持什么。 */
        fun onPeerHello(name: String, caps: Int) {}

        /** 会话认证通过（或双方都未启用认证）。 */
        fun onAuthenticated() {}
    }

    /** 累计统计：跨多次重连累加，关了连接也不清零。 */
    class Stats {
        var sentFrames: Long = 0
        var sentBytes: Long = 0
        var recvFrames: Long = 0
        var droppedByQueue: Long = 0
        var reconnects: Int = 0
    }

    private val running = AtomicBoolean(false)
    val stats = Stats()

    @Volatile private var conn: CshrConn? = null
    private var runner: Thread? = null

    val isConnected: Boolean get() = conn?.isAlive == true

    private val connListener = object : CshrConn.Listener {
        override fun onFrame(frame: CshrFrame.Frame) {
            try {
                listener.onFrame(frame)
            } catch (e: Exception) {
                CshrLog.w(TAG, "onFrame 回调异常：$e")
            }
        }

        override fun onPeerHello(name: String, caps: Int) {
            try {
                listener.onPeerHello(name, caps)
            } catch (e: Exception) {
                CshrLog.w(TAG, "onPeerHello 回调异常：$e")
            }
        }

        override fun onAuthenticated() {
            try {
                listener.onAuthenticated()
            } catch (e: Exception) {
                CshrLog.w(TAG, "onAuthenticated 回调异常：$e")
            }
        }

        override fun onClosed(reason: String) {
            CshrLog.i(TAG, "连接关闭：$reason")
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        runner = Thread({ runLoop() }, "as-link").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        conn?.close("主动停止")
        conn = null
        runner?.interrupt()
        runner = null
    }

    fun send(type: Int, payload: ByteArray): Boolean = conn?.send(type, payload) ?: false

    // ------------------------------------------------------------ 拨号循环

    private fun runLoop() {
        var attempt = 0

        while (running.get()) {
            var connectedOnce = false
            var reason = "未知"
            var c: CshrConn? = null

            try {
                val s = Socket()
                s.tcpNoDelay = true          // 视频帧都是小包，Nagle 会硬加 40 ms
                s.keepAlive = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

                val newConn = CshrConn(
                    socket = s,
                    deviceName = deviceName,
                    caps = caps,
                    listener = connListener,
                    queueDepth = sendQueueDepth,
                    role = Auth.ROLE_CLIENT,
                    psk = psk,
                )
                c = newConn
                conn = newConn
                newConn.start()
                connectedOnce = true
                attempt = 0
                CshrLog.i(TAG, "已连接 $host:$port")
                listener.onConnected()

                while (running.get() && newConn.isAlive) {
                    Thread.sleep(100)
                }
                reason = newConn.reason()
            } catch (e: Exception) {
                reason = e.message ?: e.javaClass.simpleName
            } finally {
                val finished = c
                if (finished != null) {
                    stats.sentFrames += finished.stats.sentFrames
                    stats.sentBytes += finished.stats.sentBytes
                    stats.recvFrames += finished.stats.recvFrames
                    stats.droppedByQueue += finished.stats.droppedByQueue
                    finished.close("连接收尾")
                }
                conn = null
            }

            if (connectedOnce) {
                try {
                    listener.onDisconnected(reason)
                } catch (e: Exception) {
                    CshrLog.w(TAG, "onDisconnected 回调异常：$e")
                }
            }

            if (!running.get()) break

            attempt++
            stats.reconnects++
            val delay = backoffMs(attempt)
            CshrLog.w(TAG, "断开（$reason），${delay}ms 后第 $attempt 次重连")
            try {
                Thread.sleep(delay)
            } catch (e: InterruptedException) {
                break
            }
        }
        CshrLog.i(TAG, "链路线程退出")
    }

    private fun backoffMs(attempt: Int): Long {
        val base = minOf(30_000L, 1_000L shl minOf(attempt - 1, 5))
        val jitter = (base * 0.25 * (Random.nextDouble() * 2 - 1)).toLong()
        return (base + jitter).coerceAtLeast(200L)
    }

    companion object {
        private const val TAG = "AndroidShareLink"
        private const val CONNECT_TIMEOUT_MS = 5_000
    }
}
