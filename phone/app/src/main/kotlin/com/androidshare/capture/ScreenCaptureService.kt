package com.androidshare.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import com.androidshare.transport.CshrLog as Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.androidshare.auth.Pairing
import com.androidshare.video.Cshr
import com.androidshare.video.VideoConfig
import com.androidshare.video.VideoDecoder
import com.androidshare.net.NetTunnel
import com.androidshare.share.AppState
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrLink
import java.security.SecureRandom

/**
 * 手机侧采集服务：scrcpy-server（root）出 H.264 → CshrFrame 分片 → 发送。
 *
 * 以前这里是 MediaProjection → VirtualDisplay → 自研 MediaCodec；2026-12-30 起画面采集
 * 换成 scrcpy-server（见 [ScrcpyCapture]），好处是编码器参数由 scrcpy 的低延迟配置接管。
 * 通信共享（[PhoneTelephony]）、网络共享（[NetTunnel]）仍然挂在同一条 CshrLink 上，
 * 与画面无关，保持原样。输入回流优先走 scrcpy 的 control 通道（[ScrcpyInput]），
 * 控制通道没建起来才退回 [InputInject]。
 *
 * 断线时**不停采集**：帧直接丢（`send` 返回 false）。重连后对端一定在等 IDR，会发
 * KEYFRAME_REQ → [ScrcpyCapture.requestKeyFrame] 发 RESET_VIDEO 让 server 重启编码器立刻出 IDR。
 */
class ScreenCaptureService : Service() {

    private var link: CshrLink? = null

    /** 本条连接是否已经向 [AppState] 记过一笔引用，保证加减成对。 */
    @Volatile private var refHeld = false

    /** 链路当前是否连着（决定 session 变更后要不要立刻重发 VIDEO_CONFIG）。 */
    @Volatile private var linkUp = false
    private var scrcpy: ScrcpyCapture? = null
    private var telephony: PhoneTelephony? = null
    private var netTunnel: NetTunnel? = null
    @Volatile private var cfg: VideoConfig? = null

    /** 平板窗口里的触摸/按键往这台手机的屏幕上落。scrcpy 控制通道没通时的兜底（su -c input）。 */
    private var inject: InputInject? = null

    /** scrcpy 控制通道的触摸/按键翻译器（主路径，实时、不付 su 启动开销）。 */
    private val scrcpyInput = ScrcpyInput()

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(buildNotification("准备中"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (scrcpy != null) {
                    Log.w(TAG, "已在采集中，忽略重复启动")
                } else {
                    startCapture(intent)
                }
            }
            ACTION_STOP -> {
                stopAll("用户停止")
                stopSelf()
            }
            else -> Log.w(TAG, "未知指令：${intent?.action}")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAll("服务销毁")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ 启动采集

    private fun startCapture(intent: Intent) {
        val host = intent.getStringExtra(EXTRA_HOST)
        val port = intent.getIntExtra(EXTRA_PORT, 0)

        if (host.isNullOrBlank() || port <= 0) {
            Log.e(TAG, "目标地址无效：$host:$port")
            stopSelf()
            return
        }

        val (w, h, dpi) = screenSize()
        val config = VideoDecoder.suggestedConfig(w, h)
        cfg = config
        // 注入必须按**真实屏幕**像素换算：screenSize() 给的是缩到长边 1920 的采集尺寸，
        // 拿它乘归一化值，点哪都只落到屏幕上四分之三的位置（点首页卡片会偏到别处）。
        val (realW, realH) = realScreenSize()
        inject = InputInject(realW, realH)
        Log.i(TAG, "屏幕 ${realW}x$realH @${dpi}dpi → 采集 ${config.width}x${config.height} @${config.fps}fps ${config.bitrate / 1000}kbps")

        // 1. 链路先起，连接是异步的，别等
        link = CshrLink(
            host = host,
            port = port,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            // 声明能提供短信与语音，平板据此决定四宫格里哪几个可用
            caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE,
            listener = linkListener,
            psk = Pairing.psk(),
        ).also { it.start() }

        // 2. 编码 + 采集：root 起 scrcpy-server，读回来的 H.264 直接走原来的分片发送
        val scid = SecureRandom().nextInt() and 0x7FFFFFFF
        val cap = ScrcpyCapture(
            ctx = this,
            scid = scid,
            maxSize = maxOf(config.width, config.height),
            maxFps = config.fps,
            bitRate = config.bitrate,
            iframeIntervalSec = 1,
            // 直接在本线程发 VIDEO_CONFIG（不入 main 队列）：保证它排在新会话的帧前面
            onSession = { sw, sh -> onScrcpySession(sw, sh) },
            onSample = { ptsUs, seq, nal, _ ->
                val l = link ?: return@ScrcpyCapture
                for (f in Cshr.splitFrame(ptsUs, seq, nal)) {
                    l.send(CshrFrame.VIDEO_FRAME, f)
                }
            },
            onError = { msg ->
                main.post {
                    Log.e(TAG, "scrcpy 采集失败：$msg")
                    updateNotification("采集失败：$msg")
                    stopAll("scrcpy 失败：$msg")
                    stopSelf()
                }
            },
        )
        scrcpy = cap
        cap.start()

        updateNotification("正在投屏到 $host:$port")
        Log.i(TAG, "采集已启动（scrcpy-server，scid=%08x）".format(scid))
        AppState.casting = true

        // 3. 通信共享与投屏共用同一条链路：投屏只管画面，RIL 信令走同一个 socket
        telephony = PhoneTelephony.get(
            ctx = this,
            sink = { type, payload -> link?.send(type, payload) ?: false },
        ).also { it.start() }

        // 4. 网络共享出口：平板 tun 里每条 TCP 都从这里连出去，仍然复用这一条链路
        netTunnel = NetTunnel(
            sender = object : NetTunnel.Sender {
                override fun sendFrame(type: Int, payload: ByteArray) =
                    link?.send(type, payload) ?: false
            },
            log = { Log.i(TAG, "[网络] $it") },
        )
    }

    /** scrcpy 会话宽高（首次连接 / 旋转后变化）：更新 VIDEO_CONFIG 让平板按真实编码尺寸建解码器。 */
    private fun onScrcpySession(sw: Int, sh: Int) {
        if (sw <= 0 || sh <= 0) return
        val cur = cfg
        if (cur != null && cur.width == sw && cur.height == sh) {
            Log.i(TAG, "scrcpy 会话 ${sw}x$sh（与当前 VIDEO_CONFIG 一致）")
            return
        }
        Log.i(TAG, "scrcpy 会话 ${sw}x$sh → 更新 VIDEO_CONFIG（原 ${cur?.width}x${cur?.height}）")
        cfg = (cur ?: VideoDecoder.suggestedConfig(sw, sh)).copy(width = sw, height = sh)
        if (linkUp) sendConfig()
    }

    private val linkListener = object : CshrLink.Listener {
        override fun onConnected() {
            Log.i(TAG, "链路已连上，发 VIDEO_CONFIG")
            linkUp = true
            // 引用计数 +1，且保证一条连接只加一次：投屏和通信共享是两条独立链路，
            // 谁断开只减自己那份，否则一条断了两端界面就一起变未连接。
            if (!refHeld) {
                refHeld = true
                AppState.attachLink()
            }
            sendConfig()
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
        }

        override fun onDisconnected(reason: String) {
            Log.w(TAG, "链路断开：$reason（采集继续，帧先丢）")
            linkUp = false
            if (refHeld) {
                refHeld = false
                AppState.detachLink()
            }
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.KEYFRAME_REQ -> {
                    val reqSeq = if (frame.payload.size >= 4) {
                        (frame.payload[0].toInt() and 0xFF) or
                            ((frame.payload[1].toInt() and 0xFF) shl 8) or
                            ((frame.payload[2].toInt() and 0xFF) shl 16) or
                            ((frame.payload[3].toInt() and 0xFF) shl 24)
                    } else -1
                    Log.i(TAG, "对端请求 IDR，requestSeq=$reqSeq")
                    scrcpy?.requestKeyFrame()
                }
                CshrFrame.INPUT -> dispatchInput(frame.payload)
                CshrFrame.RIL_REQ -> {
                    val t = telephony
                    if (t == null) Log.w(TAG, "收到 RIL 请求但通信共享未启动")
                    else t.onRequest(frame.payload)
                }
                CshrFrame.NET_OPEN, CshrFrame.NET_DATA,
                CshrFrame.NET_CLOSE, CshrFrame.NET_DNS -> {
                    val n = netTunnel
                    if (n == null) Log.w(TAG, "收到 ${frame.typeName()} 但网络共享未启动")
                    else n.onFrame(frame.type, frame.payload)
                }
                CshrFrame.HEARTBEAT -> { /* 心跳由 CshrLink 内部回 ACK */ }
                else -> Log.i(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
    }

    /**
     * 平板窗口里的触摸/按键：
     *   - scrcpy 控制通道已建 → INJECT_TOUCH_EVENT / INJECT_KEYCODE，DOWN/MOVE/UP 实时发；
     *   - 控制通道没通（或会话宽高还没来）→ 退回 [InputInject]（su -c input ...），尽量别断控。
     */
    private fun dispatchInput(payload: ByteArray) {
        val cap = scrcpy
        if (cap != null && cap.controlReady && cap.sessionWidth > 0 && cap.sessionHeight > 0) {
            scrcpyInput.handle(cap, payload)
            return
        }
        // 退回兜底前把按下状态清掉：下一串事件从 DOWN 重新开始
        scrcpyInput.reset()
        val inj = inject
        if (inj == null) Log.w(TAG, "收到输入回流但注入器未就绪")
        else inj.onInput(payload)
    }

    private fun sendConfig() {
        val c = cfg ?: return
        val ok = link?.send(CshrFrame.VIDEO_CONFIG, Cshr.encodeConfig(c)) ?: false
        Log.i(TAG, "VIDEO_CONFIG ${c.width}x${c.height} ${c.bitrate} ${c.fps}fps 发送${if (ok) "成功" else "失败"}")
    }

    // ------------------------------------------------------------ 收尾

    private fun stopAll(reason: String) {
        Log.i(TAG, "停止采集：$reason")
        // 同 MirrorService：只清"我在采集"这一层。手机同时还有 7303 的通信共享连接，
        // 这条采集链路停掉不代表整台设备的通道断了，clearLink() 会把那边的"已连接"一起吹掉。
        if (refHeld) {
            refHeld = false
            AppState.detachLink()
        }
        AppState.casting = false

        telephony?.stop()
        telephony = null

        netTunnel?.shutdown()
        netTunnel = null

        inject = null
        scrcpyInput.reset()

        scrcpy?.stop()
        scrcpy = null

        val l = link
        link = null
        if (l != null) {
            Log.i(TAG, "链路统计：收发 ${l.stats.sentFrames}/${l.stats.recvFrames} 帧，队列丢弃 ${l.stats.droppedByQueue}，重连 ${l.stats.reconnects}")
            l.stop()
        }
    }

    // ------------------------------------------------------------ 屏幕尺寸

    /** 长边压到 1920 以内，宽高取偶数（编码器要求）。 */
    /**
     * 真实屏幕像素（不缩）。
     *
     * 和 [screenSize] 分开是因为两者用途不同：编码要缩到长边 1920 省带宽，
     * 注入必须用原屏像素，否则归一化坐标换出来的点会落在屏幕四分之三以内。
     */
    private fun realScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    private fun screenSize(): Triple<Int, Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val (pw, ph, dpi) = if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), resources.displayMetrics.densityDpi)
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            Triple(m.widthPixels, m.heightPixels, m.densityDpi)
        }

        val longSide = maxOf(pw, ph)
        val scale = if (longSide > 1920) 1920f / longSide else 1f
        val cw = ((pw * scale).toInt() / 2) * 2
        val ch = ((ph * scale).toInt() / 2) * 2
        return Triple(maxOf(cw, 2), maxOf(ch, 2), dpi)
    }

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "投屏", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("安卓互联 · 投屏中")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .addAction(0, "停止", stop)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        // 不再用 MediaProjection：前台类型改成 specialUse（与 LinkService 等一致），
        // 不带 type 的 startForeground 在 Android 14+ 上仍然可用（本机已验证）。
        startForeground(NOTIF_ID, n)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "AndroidShareCap"

        const val ACTION_START = "com.androidshare.capture.START"
        const val ACTION_STOP = "com.androidshare.capture.STOP"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        private const val CHANNEL_ID = "androidshare.capture"
        private const val NOTIF_ID = 0x4353        // "CS"

        fun startIntent(
            ctx: Context,
            host: String,
            port: Int,
        ): Intent = Intent(ctx, ScreenCaptureService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, ScreenCaptureService::class.java).setAction(ACTION_STOP)
    }
}