package com.androidshare.transport

import android.util.Log
import com.androidshare.auth.Auth
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 平板侧服务端：等人连进来，收帧。
 *
 * 和 [CshrLink] 是一对：那边主动拨号，这边被动受理。连接建好之后两端都交给
 * [CshrConn]，所以心跳、读写队列、判死行为完全一致——这是把连接抽出去的主要
 * 目的，不然两套实现迟早对不上。
 *
 * 一次只服务一台发送端。新连接进来时把旧的换掉：手机重连通常意味着旧的已经
 * 半死（Wi-Fi 换了、进程重启），等它自己超时反而更慢。
 *
 * [psk] 非空时启用会话认证，本端角色固定为服务端。
 */
class CshrServer(
    private val port: Int,
    private val deviceName: String,
    private val caps: Int = 0,
    private val listener: Listener,
    private val queueDepth: Int = 64,
    private val psk: ByteArray? = null,
) {

    interface Listener {
        fun onClientConnected(name: String)
        fun onClientDisconnected(reason: String)
        fun onFrame(frame: CshrFrame.Frame)

        /**
         * 对端 HELLO 解析出来之后回调。它比 [onClientConnected] 晚一步 ——
         * 连接一建立就要立刻回 SYNC，那时还不知道对方叫什么、支持什么。
         */
        fun onPeerHello(name: String, caps: Int) {}

        /** 会话认证通过（或双方都未启用认证）。 */
        fun onAuthenticated() {}
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile private var conn: CshrConn? = null
    @Volatile private var peerName: String = ""

    val isRunning: Boolean get() = running.get()
    val isConnected: Boolean get() = conn?.isAlive == true

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(java.net.InetSocketAddress(port))
        serverSocket = ss
        Log.i(TAG, "监听 0.0.0.0:$port")

        acceptThread = Thread({ acceptLoop(ss) }, "as-srv").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        conn?.close("服务停止")
        conn = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    /** 把一帧发给当前客户端。没有连接时返回 false。 */
    fun send(type: Int, payload: ByteArray): Boolean = conn?.send(type, payload) ?: false

    /** 当前客户端自称的名字（HELLO 里带的），还没收到 HELLO 时为空。 */
    fun peerDeviceName(): String = peerName

    // ------------------------------------------------------------ 受理循环

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val s: Socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "accept 异常：${e.message}")
                break
            }

            val addr = "${s.inetAddress?.hostAddress}:${s.port}"
            Log.i(TAG, "客户端接入 $addr")

            s.tcpNoDelay = true
            s.keepAlive = true

            // 新连接替换旧的
            conn?.close("被新连接替换")

            val c = CshrConn(
                socket = s,
                deviceName = deviceName,
                caps = caps,
                listener = connListener,
                queueDepth = queueDepth,
                role = Auth.ROLE_SERVER,
                psk = psk,
            )
            conn = c
            peerName = ""
            try {
                c.start()
            } catch (e: Exception) {
                // 单条连接起不来不能把受理线程带走，否则后续再也接不了新客户端
                Log.w(TAG, "连接启动失败：${e.message}")
                c.close("启动失败")
                conn = null
                continue
            }

            try {
                listener.onClientConnected(addr)
            } catch (e: Exception) {
                Log.w(TAG, "onClientConnected 回调异常：$e")
            }
        }
        Log.i(TAG, "受理线程退出")
    }

    private val connListener = object : CshrConn.Listener {
        override fun onFrame(frame: CshrFrame.Frame) {
            try {
                listener.onFrame(frame)
            } catch (e: Exception) {
                Log.w(TAG, "onFrame 回调异常：$e")
            }
        }

        override fun onPeerHello(name: String, caps: Int) {
            peerName = name
            Log.i(TAG, "对端是 $name caps=0x%02X".format(caps))
            try {
                listener.onPeerHello(name, caps)
            } catch (e: Exception) {
                Log.w(TAG, "onPeerHello 回调异常：$e")
            }
        }

        override fun onAuthenticated() {
            try {
                listener.onAuthenticated()
            } catch (e: Exception) {
                Log.w(TAG, "onAuthenticated 回调异常：$e")
            }
        }

        override fun onClosed(reason: String) {
            Log.i(TAG, "客户端断开：$reason")
            try {
                listener.onClientDisconnected(reason)
            } catch (e: Exception) {
                Log.w(TAG, "onClientDisconnected 回调异常：$e")
            }
        }
    }

    companion object {
        private const val TAG = "AndroidShareSrv"
    }
}
