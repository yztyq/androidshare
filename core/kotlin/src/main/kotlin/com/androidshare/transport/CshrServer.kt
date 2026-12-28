package com.androidshare.transport

import android.util.Log
import com.androidshare.auth.Auth
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 平板侧服务端：等人连进来，收帧。
 *
 * 和 [CshrLink] 是一对：那边主动拨号，这边被动受理。连接建好之后两端都交给
 * [CshrConn]，所以心跳、读写队列、判死行为完全一致——这是把连接抽出去的主要
 * 目的，不然两套实现迟早对不上。
 *
 * ## 为什么允许多条连接并存
 *
 * 原来"新连接进来就把旧的换掉"，前提是同一台手机只会开一条链路。实际不是：
 * 手机侧**通信共享**走 [com.androidshare.home.LinkService] 一条，
 * **投屏**走 [com.androidshare.capture.ScreenCaptureService] 另一条——两条都是
 * 正经 CSHR 连接，功能上互不重叠。按旧逻辑它们会互相踢：谁后连上谁活，先连的
 * 那条被判"被新连接替换"，于是手机的通道服务一断就显示"未连接"，而平板因为是
 * 后到的那条反而显示"已连接"，两端状态对不上。
 *
 * 现在改成按连接各管各的：连进来就收着，断开只影响它自己。只有**全部**连接都
 * 断了才回调 [Listener.onClientDisconnected]——否则一条腿断了会误报整条通道没了。
 *
 * [send] 默认发给"正在出画面的那条"：谁送来第一份 VIDEO_CONFIG，谁就是画面连接，
 * 之后的按键、关键帧请求都发它。没有画面连接时退回最后连上的那条，保证单连接
 * 场景行为和以前完全一样。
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

    /** 当前在线的所有连接。手机可能同时开"通道"和"投屏"两条。 */
    private val conns = CopyOnWriteArrayList<CshrConn>()

    /** 真正在推画面的那条连接：按键、关键帧请求都发它。 */
    @Volatile private var videoConn: CshrConn? = null

    @Volatile private var peerName: String = ""

    val isRunning: Boolean get() = running.get()
    val isConnected: Boolean get() = conns.any { it.isAlive }

    /** 在线连接数，排查"两条腿只通一条"时看这个。 */
    val connectionCount: Int get() = conns.count { it.isAlive }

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
        conns.forEach { it.close("服务停止") }
        conns.clear()
        videoConn = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    /**
     * 把一帧发给客户端。
     *
     * 优先发正在推画面的那条（按键、关键帧请求都属于"针对画面"的操作），
     * 没有画面连接时发给最后连上的那条。一条都没有返回 false。
     */
    fun send(type: Int, payload: ByteArray): Boolean {
        val target = videoConn?.takeIf { it.isAlive }
            ?: conns.lastOrNull { it.isAlive }
        return target?.send(type, payload) ?: false
    }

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
            Log.i(TAG, "客户端接入 $addr（现有 ${conns.size} 条）")

            s.tcpNoDelay = true
            s.keepAlive = true

            // 用 holder 打破"构造时要 listener、listener 里要 conn"的先有鸡还是先有蛋：
            // 回调进来时 holder 一定已经填好了。
            val holder = arrayOfNulls<CshrConn>(1)
            val c = CshrConn(
                socket = s,
                deviceName = deviceName,
                caps = caps,
                listener = listenerFor(holder),
                queueDepth = queueDepth,
                role = Auth.ROLE_SERVER,
                psk = psk,
            )
            holder[0] = c
            conns.add(c)
            peerName = ""
            try {
                c.start()
            } catch (e: Exception) {
                // 单条连接起不来不能把受理线程带走，否则后续再也接不了新客户端
                Log.w(TAG, "连接启动失败：${e.message}")
                c.close("启动失败")
                conns.remove(c)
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

    /** 每条连接一个监听器，这样回调里才知道是哪条，断开时能精确摘掉自己。 */
    private fun listenerFor(holder: Array<CshrConn?>): CshrConn.Listener =
        object : CshrConn.Listener {

            private val self: CshrConn? get() = holder[0]

            override fun onFrame(frame: CshrFrame.Frame) {
                // 谁送来视频配置，谁就是要显示的那条：之后的按键、关键帧请求都发它
                if (frame.type == CshrFrame.VIDEO_CONFIG) videoConn = self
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
                val gone = self
                if (gone != null) {
                    conns.remove(gone)
                    if (videoConn === gone) videoConn = null
                }
                Log.i(TAG, "客户端断开：$reason（余 ${conns.size} 条）")
                // 只有一条都不剩才算整条通道断了：通道那条断开时投屏可能还在跑，
                // 反过来也一样，随便报"断开"会让界面来回跳。
                if (conns.isEmpty()) {
                    try {
                        listener.onClientDisconnected(reason)
                    } catch (e: Exception) {
                        Log.w(TAG, "onClientDisconnected 回调异常：$e")
                    }
                }
            }
        }

    companion object {
        private const val TAG = "AndroidShareSrv"
    }
}
