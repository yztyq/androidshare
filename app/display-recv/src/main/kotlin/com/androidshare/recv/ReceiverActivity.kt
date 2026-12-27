package com.androidshare.recv

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.FrameLayout
import android.widget.TextView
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

    private var frames = 0L
    private var bytes = 0L
    private var lastFrames = 0L
    private var lastBytes = 0L

    @Volatile private var connected = false

    @Volatile private var peer = ""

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
        // ServerSocket.bind 属于网络操作，放主线程会撞 NetworkOnMainThreadException。
        // 内部受理循环自己有线程，这里绑完就能返回。
        Thread({
            try {
                val srv = CshrServer(
                    port = PORT,
                    deviceName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                    caps = 0,
                    listener = serverListener,
                )
                server = srv
                srv.start()
                runOnUiThread { setStatus("监听 0.0.0.0:$PORT，等手机连进来…") }
            } catch (e: Exception) {
                Log.e(TAG, "监听失败：$e")
                runOnUiThread { setStatus("监听 $PORT 失败：${e.message}") }
            }
        }, "as-bind").start()
    }

    private val serverListener = object : CshrServer.Listener {
        override fun onClientConnected(name: String) {
            connected = true
            peer = name
            setStatus("已连接 $name，等 VIDEO_CONFIG…")
        }

        override fun onClientDisconnected(reason: String) {
            connected = false
            setStatus("断开：$reason，等重连…")
            // 画面留着最后一帧，不要清屏——清屏反而让人以为程序挂了
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.VIDEO_CONFIG -> {
                    val cfg = Cshr.decodeConfig(frame.payload)
                    view.config = cfg
                    Log.i(TAG, "VIDEO_CONFIG ${cfg.width}x${cfg.height} ${cfg.bitrate / 1000}kbps ${cfg.fps}fps")
                    setStatus("收到 ${cfg.width}x${cfg.height} @${cfg.fps}fps，解码中")
                }

                CshrFrame.VIDEO_FRAME -> {
                    frames++
                    bytes += frame.payload.size.toLong()
                    view.pushFrame(frame.payload)
                }

                CshrFrame.INPUT -> { /* 平板侧不发输入，忽略 */ }

                else -> Log.d(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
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
            status.text = "$head   帧 $nowFrames (${df} fps)   ${"%.2f".format(mbps)} Mbps\n" +
                "解码 $dec   端口 $PORT"
            main.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(statusTick)
        server?.stop()
        server = null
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

        /** 与 phone/app 的 CaptureActivity 默认端口、recv.py 默认端口一致。 */
        private const val PORT = 7301
    }
}
