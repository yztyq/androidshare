package com.androidshare.recv

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.FrameLayout
import android.widget.TextView
import com.androidshare.auth.Pairing
import com.androidshare.net.TunnelBus
import com.androidshare.share.AppState
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrServer
import com.androidshare.video.Cshr
import com.androidshare.video.DisplayShareView

/**
 * 平板侧接收端：监听 TCP，把手机发来的 H.264 解码上屏。
 *
 * 这就是 `tools/display-check/recv.py` 的 Android 版，区别在于它不只统计，
 * 而是真的把帧送进 MediaCodec 并显示出来。
 *
 * 链路：手机 ScreenCaptureService → TCP → CshrServer → DisplayShareView
 *                                                        ├─ 重组器
 *                                                        ├─ MediaCodec 直出 Surface
 *                                                        └─ 触摸/按键回流回手机
 */
class ReceiverActivity : Activity() {

    private lateinit var view: DisplayShareView
    private lateinit var status: TextView
    private var server: CshrServer? = null

    private val main = Handler(Looper.getMainLooper())

    /** 监听端口由主界面通过 intent extra 传进来，默认 7301。 */
    private val listenPort: Int by lazy { intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT) }

    private var frames = 0L
    private var bytes = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L

    @Volatile private var connected = false

    @Volatile private var peer = ""

    // 通信共享：这三行文字现在只是把收到的状态摊在状态栏上，够验证链路；
    // 正式 UI 会换成四宫格里的通话/短信页（design/ui-home.png）
    @Volatile private var simText = "SIM 未同步"
    @Volatile private var callText = ""
    @Volatile private var smsText = ""

    private var reqSeq = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_receiver)

        status = findViewById(R.id.status)

        view = DisplayShareView(this)
        view.keepScreenOn = true
        findViewById<FrameLayout>(R.id.root).addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // 平板侧判死之后要一个 IDR，转发给手机
        view.onKeyframeReq = { req ->
            Log.i(TAG, "请求 IDR requestSeq=${leInt(req)}")
            server?.send(CshrFrame.KEYFRAME_REQ, req)
        }

        // 触摸/按键回流：平板点了什么，手机那边就该收到什么
        view.onInput = { payload ->
            server?.send(CshrFrame.INPUT, payload)
        }

        startServer()
        main.postDelayed(statusTick, 1000)
    }

    private fun startServer() {
        // 已经有 server 就别再 bind 一次：同端口第二次 bind 一定 EADDRINUSE，
        // 而旧的那份还在正常服务，白白把状态栏打成"监听失败"。
        if (server != null) return

        // ServerSocket.bind 属于网络操作，放主线程会撞 NetworkOnMainThreadException。
        // 内部受理循环自己有线程，这里绑完就能返回。
        Thread({
            try {
                val srv = CshrServer(
                    port = listenPort,
                    deviceName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                    // caps 表示"我这端能用这些能力"，不是"我这端能提供 SIM"。
                    // 留 0 会让手机侧四宫格一直显示"对方未声明语音能力"，明明已经连上了。
                    caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE,
                    listener = serverListener,
                    // 会话认证：与手机侧用同一口令派生，双方能对上才算自己人
                    psk = Pairing.psk(),
                )
                server = srv
                srv.start()
                runOnUiThread { setStatus("监听 0.0.0.0:$listenPort，等手机连进来…") }
            } catch (e: Exception) {
                Log.e(TAG, "监听失败：$e")
                runOnUiThread { setStatus("监听 $listenPort 失败：${e.message}") }
            }
        }, "as-bind").start()
    }

    private val serverListener = object : CshrServer.Listener {
        override fun onClientConnected(name: String) {
            connected = true
            peer = name
            AppState.connected = true
            AppState.receiving = true
            setStatus("已连接 $name，等 VIDEO_CONFIG…")
            // 隧道出口：网络共享借这条链路，连上即开通、断开即撤
            TunnelBus.sender = { t, p -> server?.send(t, p) ?: false }
            // 连上就要一次全量：SIM / 信号 / 当前通话 / 最近短信
            val id = reqSeq++
            server?.send(CshrFrame.RIL_REQ, ShareMsg.encodeSync(ShareMsg.Sync(id)))
            Log.i(TAG, "已发 SYNC reqId=$id")
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
        }

        override fun onClientDisconnected(reason: String) {
            connected = false
            AppState.connected = false
            AppState.receiving = false
            TunnelBus.sender = null
            setStatus("断开：$reason，等重连…")
            // 画面留着最后一帧，不要清屏——清屏反而让人以为程序挂了
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.VIDEO_CONFIG -> {
                    val cfg = Cshr.decodeConfig(frame.payload)
                    view.config = cfg
                    view.applyAspect(cfg.width, cfg.height)
                    Log.i(TAG, "VIDEO_CONFIG ${cfg.width}x${cfg.height} ${cfg.bitrate / 1000}kbps ${cfg.fps}fps")
                    setStatus("收到 ${cfg.width}x${cfg.height} @${cfg.fps}fps，解码中")
                }

                CshrFrame.VIDEO_FRAME -> {
                    frames++
                    bytes += frame.payload.size.toLong()
                    view.pushFrame(frame.payload)
                }

                CshrFrame.INPUT -> { /* 平板侧不发输入，忽略 */ }

                CshrFrame.RIL_IND -> handleIndication(frame.payload)

                CshrFrame.RIL_RESP -> {
                    val r = runCatching { ShareMsg.decodeResult(frame.payload) }.getOrNull()
                    if (r != null) {
                        Log.i(TAG, "应答 reqId=${r.reqId} op=0x${r.reqOp.toString(16)} " +
                            if (r.ok) "成功" else "失败：${r.err}")
                        if (!r.ok) setStatus("操作失败：${r.err}")
                    } else {
                        Log.w(TAG, "RIL_RESP 解析失败 ${frame.payload.size} 字节")
                    }
                }

                CshrFrame.NET_OPEN, CshrFrame.NET_DATA,
                CshrFrame.NET_CLOSE, CshrFrame.NET_DNS -> {
                    val h = TunnelBus.onFrame
                    if (h == null) Log.d(TAG, "收到 ${frame.typeName()} 但隧道未开")
                    else h(frame.type, frame.payload)
                }

                else -> Log.d(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
    }

    // ------------------------------------------------------------ 通信共享

    /**
     * 手机推来的状态。这里只落变量、不碰 View —— 它跑在连接的读线程上，
     * 碰 View 就是 CalledFromWrongThreadException。
     *
     * 解析失败一律吞掉并记账：一条坏包不能让受理循环停下来。
     */
    private fun handleIndication(p: ByteArray) {
        runCatching {
            when (ShareMsg.opOf(p)) {
                ShareMsg.OP_SIM -> {
                    val v = ShareMsg.decodeSim(p)
                    simText = buildString {
                        append("SIM ").append(simStateName(v.simState)).append(' ')
                        append(v.carrier.ifBlank { "(无运营商)" })
                        append(" 信号").append(v.signalLevel).append("/4")
                        if (v.number.isNotBlank()) append(' ').append(v.number)
                    }
                    Log.i(TAG, simText)
                    AppState.simText = simText
                }

                ShareMsg.OP_SIGNAL -> {
                    val v = ShareMsg.decodeSignal(p)
                    Log.i(TAG, "信号 ${v.level}/4 ${v.dBm}dBm")
                }

                ShareMsg.OP_CALL -> {
                    val v = ShareMsg.decodeCall(p)
                    callText = when (v.state) {
                        ShareMsg.CALL_RINGING ->
                            "来电 " + v.displayName.ifBlank { v.number.ifBlank { "未知号码" } }
                        ShareMsg.CALL_OFFHOOK ->
                            "通话中 ${v.number} ${v.durationMs / 1000}s"
                        else -> ""
                    }
                    Log.i(TAG, "通话：${if (callText.isEmpty()) "空闲" else callText}")
                    AppState.callText = callText
                }

                ShareMsg.OP_SMS -> {
                    val v = ShareMsg.decodeSms(p)
                    smsText = "${v.address}：${v.body}"
                    Log.i(TAG, "短信 $smsText")
                    AppState.smsText = smsText
                }

                else -> Log.w(TAG, "未知 IND op=0x${ShareMsg.opOf(p).toString(16)}")
            }
        }.onFailure { Log.w(TAG, "IND 解析失败：$it") }
    }

    private fun simStateName(s: Int): String = when (s) {
        1 -> "无卡"
        2 -> "PIN 锁定"
        3 -> "PUK 锁定"
        5 -> "就绪"
        6 -> "已关机"
        7 -> "已从网络注销"
        8 -> "永久禁用"
        else -> "状态$s"
    }

    // ------------------------------------------------------------ 状态栏

    private val statusTick = object : Runnable {
        override fun run() {
            val nowFrames = frames
            val nowBytes = bytes
            val df = nowFrames - lastFrames
            val db = nowBytes - lastBytes
            lastFrames = nowFrames
            lastBytes = nowBytes

            val mbps = db * 8 / 1e6
            val head = if (connected) "已连接 ${if (peer.isEmpty()) "" else peer}" else "未连接"
            val dec = view.decoderStats ?: "无解码器"
            val tel = buildString {
                append(simText)
                if (callText.isNotEmpty()) append("   ").append(callText)
            }
            status.text = buildString {
                append(head).append("   帧 ").append(nowFrames)
                append(" (").append(df).append(" fps)   ")
                append("%.2f".format(mbps)).append(" Mbps")
                append('\n').append("解码 ").append(dec).append("   端口 ").append(listenPort)
                append('\n').append(tel)
                if (smsText.isNotEmpty()) {
                    append('\n').append("最近短信 ").append(smsText.take(60))
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(statusTick)
        server?.stop()
        server = null
        AppState.clearLink()
        super.onDestroy()
    }

    /**
     * 回调来自连接的读线程，不能直接改 TextView —— 那会抛
     * CalledFromWrongThreadException，表现是「一连上就崩」。
     */
    private fun setStatus(s: String) {
        Log.i(TAG, s)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (::status.isInitialized) status.text = s
        } else {
            main.post { if (::status.isInitialized) status.text = s }
        }
    }

    private fun leInt(b: ByteArray): Int =
        if (b.size < 4) -1
        else (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)

    companion object {
        private const val TAG = "AndroidShareRecv"

        /** 主界面传进来的端口。 */
        const val EXTRA_PORT = "port"

        /** 与采集端、recv.py 的默认端口一致；intent 里没给就用它。 */
        private const val DEFAULT_PORT = 7301
    }
}
