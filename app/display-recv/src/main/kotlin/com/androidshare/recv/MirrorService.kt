package com.androidshare.recv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.androidshare.auth.Pairing
import com.androidshare.net.TunnelBus
import com.androidshare.share.AppState
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrServer
import com.androidshare.video.Cshr
import com.androidshare.video.TextureShareView

/**
 * 平板侧的投屏：一个**可拖动的悬浮小窗**，不是独占全屏的播放器。
 *
 * 三个刻意的选择：
 *   - 悬浮窗（TYPE_APPLICATION_OVERLAY）：平板还能继续用别的应用，
 *     窗口只在自己那块区域里接管触摸 —— 摸窗口 = 操作手机，摸别处 = 操作平板。
 *   - 窗口小、边框细：手机是竖屏 1216×2688，平板是横屏 2944×1840，
 *     铺满会把画面压扁，也把平板占死。
 *   - 服务器也放在服务里：窗口在，连接就在；Activity 只是入口，进来就可以退。
 *
 * 触摸坐标不需要在这里换算 —— [DisplayShareView] 交出来的是归一化值，
 * 手机侧按自己的真实屏幕再换回像素，两边分辨率不同也不会错位。
 */
class MirrorService : Service() {

    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private var view: TextureShareView? = null
    private var bar: View? = null
    private var caption: TextView? = null
    private var knownWidth = 0
    private var knownHeight = 0

    private var server: CshrServer? = null
    private var listenPort = DEFAULT_PORT
    private var connected = false
    private var reqSeq = 1

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                listenPort = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                startForegroundCompat(buildNotification("正在等手机接入…"))
                if (!canOverlay()) {
                    // 悬浮窗要"显示在其他应用上层"；没有就在通知里说清楚，别静默失败
                    Log.w(TAG, "没有悬浮窗权限，只有链路在工作")
                    updateNotification("缺「显示在其他应用上层」权限，画面显示不出来")
                } else {
                    buildOverlay()
                }
                startServer()
            }

            ACTION_STOP -> {
                stopAll("用户关闭")
                stopSelf()
            }

            else -> Log.w(TAG, "未知指令：${intent?.action}")
        }
        return START_STICKY
    }

    // ------------------------------------------------------------ 悬浮窗

    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)

    /**
     * 窗口 = 顶部拖动条 + 手机画面 + 底部三个键。
     *
     * 边框只留 1dp：它是"这块区域归手机"的分界线，不该抢画面。
     */
    private fun buildOverlay() {
        if (root != null) return
        val density = resources.displayMetrics.density
        val metrics = resources.displayMetrics

        // 画面高度取屏高的 62%，宽度按手机画面比例推出来
        val srcW = if (knownWidth > 0) knownWidth else 1080
        val srcH = if (knownHeight > 0) knownHeight else 2400
        val bodyH = (metrics.heightPixels * 0.62f).toInt()
        val bodyW = (bodyH.toFloat() * srcW / srcH).toInt().coerceAtLeast((160 * density).toInt())

        val barH = (16 * density).toInt()
        val keyH = (34 * density).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60D0E10"))
                cornerRadius = 12 * density
                setStroke((1 * density).toInt().coerceAtLeast(1), Color.parseColor("#3A3D42"))
            }
        }

        // 拖动条：只有这里拖动才移动窗口，画面区域一律交给手机
        val handle = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(bodyW, barH)
        }
        val grip = View(this).apply {
            layoutParams = FrameLayout.LayoutParams((44 * density).toInt(), (3 * density).toInt().coerceAtLeast(2)).apply {
                gravity = Gravity.CENTER
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#5A5F66"))
                cornerRadius = 2 * density
            }
        }
        handle.addView(grip)

        val close = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#B9BEC6"))
            textSize = 13f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams((22 * density).toInt(), FrameLayout.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.END
            }
            setOnClickListener { stopAll("点了关闭"); stopSelf() }
        }
        handle.addView(close)
        box.addView(handle)

        val surfaceBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(bodyW, bodyH)
        }
        val v = TextureShareView(this).apply { keepScreenOn = true }
        v.onKeyframeReq = { req ->
            Log.i(TAG, "请求 IDR requestSeq=${leInt(req)}")
            server?.send(CshrFrame.KEYFRAME_REQ, req)
        }
        v.onInput = { payload ->
            // 按键和触摸都走这一条：平板窗口里的一次操作，在这里变成手机侧的一条 input 命令
            val ok = server?.send(CshrFrame.INPUT, payload) ?: false
            if (!ok) Log.d(TAG, "输入回流没发出去（${payload.size} 字节）")
        }
        surfaceBox.addView(
            v,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        box.addView(surfaceBox)

        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(bodyW, keyH)
        }
        keys.addView(keyCap(bodyW / 3, "返回") { sendKey(KEY_BACK) })
        keys.addView(keyCap(bodyW / 3, "主页") { sendKey(KEY_HOME) })
        keys.addView(keyCap(bodyW / 3, "任务") { sendKey(KEY_TASK) })
        box.addView(keys)

        val lp = WindowManager.LayoutParams(
            bodyW,
            barH + bodyH + keyH,
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            // NOT_FOCUSABLE：不抢焦点，平板上别的应用照常能打字、能滚
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).toInt()
            y = (48 * density).toInt()
        }

        // 拖动：按下记起点，移动时改窗口坐标
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - downRawX).toInt()
                    lp.y = startY + (e.rawY - downRawY).toInt()
                    runCatching { wm.updateViewLayout(box, lp) }
                    true
                }

                else -> false
            }
        }

        runCatching { wm.addView(box, lp) }
            .onFailure {
                Log.e(TAG, "悬浮窗添加失败：${it.message}")
                updateNotification("悬浮窗被系统拒绝：${it.message}")
                return
            }

        root = box
        view = v
        bar = handle
        caption = close
        fitToAspect()
        Log.i(TAG, "悬浮窗就绪 ${bodyW}x${bodyH}（手机画面 ${srcW}x$srcH）")
    }

    private fun keyCap(width: Int, label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E6E8EB"))
            layoutParams = LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.MATCH_PARENT)
            setOnClickListener { onClick() }
        }

    private fun sendKey(code: Int) {
        val ok = server?.send(CshrFrame.INPUT, Cshr.encodeInput(Cshr.ACT_KEY, 0, 0, 0, code)) ?: false
        Log.i(TAG, "虚拟按键 $code 发送${if (ok) "成功" else "失败"}")
    }

    /** 拿到 VIDEO_CONFIG 之后，按真实画面比例把窗口重算一次。 */
    private fun fitToAspect() {
        if (knownWidth <= 0 || knownHeight <= 0) return
        val box = root ?: return
        val v = view ?: return
        val handle = bar ?: return
        val density = resources.displayMetrics.density
        val metrics = resources.displayMetrics
        val bodyH = (metrics.heightPixels * 0.62f).toInt()
        val bodyW = (bodyH.toFloat() * knownWidth / knownHeight).toInt().coerceAtLeast((160 * density).toInt())

        val lp = box.layoutParams as? WindowManager.LayoutParams ?: return
        val keyH = (34 * density).toInt()
        val barH = (16 * density).toInt()
        lp.width = bodyW
        lp.height = barH + bodyH + keyH
        runCatching { wm.updateViewLayout(box, lp) }

        (handle.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.width = bodyW
            handle.layoutParams = it
        }
        (v.parent as? FrameLayout)?.let { parent ->
            (parent.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = bodyW
                it.height = bodyH
                parent.layoutParams = it
            }
        }
        Log.i(TAG, "窗口按画面重算 ${bodyW}x$bodyH")
    }

    private fun removeOverlay() {
        val box = root ?: return
        root = null
        view = null
        bar = null
        caption = null
        runCatching { wm.removeView(box) }
    }

    // ------------------------------------------------------------ 链路

    private fun startServer() {
        if (server != null) return
        Thread({
            try {
                val srv = CshrServer(
                    port = listenPort,
                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                    caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE,
                    listener = serverListener,
                    psk = Pairing.psk(),
                )
                server = srv
                srv.start()
                Log.i(TAG, "监听 0.0.0.0:$listenPort")
                main.post { updateNotification("等待手机接入（端口 $listenPort）") }
            } catch (e: Exception) {
                Log.e(TAG, "监听失败：$e")
                main.post { updateNotification("监听 $listenPort 失败：${e.message}") }
            }
        }, "as-mirror-bind").start()
    }

    private val serverListener = object : CshrServer.Listener {
        override fun onClientConnected(name: String) {
            connected = true
            AppState.connected = true
            AppState.receiving = true
            AppState.peerName = name
            TunnelBus.sender = { t, p -> server?.send(t, p) ?: false }
            val id = reqSeq++
            server?.send(CshrFrame.RIL_REQ, ShareMsg.encodeSync(ShareMsg.Sync(id)))
            Log.i(TAG, "手机接入 $name，已发 SYNC reqId=$id")
            main.post { updateNotification("已连 ${name}") }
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
            Log.w(TAG, "断开：$reason")
            main.post { updateNotification("断开：$reason，等重连") }
            // 画面停在最后一帧，不清屏——清屏反而让人以为崩了
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.VIDEO_CONFIG -> {
                    val cfg = Cshr.decodeConfig(frame.payload)
                    knownWidth = cfg.width
                    knownHeight = cfg.height
                    Log.i(TAG, "VIDEO_CONFIG ${cfg.width}x${cfg.height} @${cfg.fps}fps")
                    main.post {
                        view?.config = cfg
                        fitToAspect()
                    }
                }

                CshrFrame.VIDEO_FRAME -> view?.pushFrame(frame.payload)

                CshrFrame.INPUT -> { /* 平板是收端，不发输入进来 */ }

                CshrFrame.RIL_IND -> handleIndication(frame.payload)

                CshrFrame.RIL_RESP -> {
                    val r = runCatching { ShareMsg.decodeResult(frame.payload) }.getOrNull()
                    if (r != null && !r.ok) Log.w(TAG, "操作失败：${r.err}")
                }

                else -> Log.d(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
    }

    /** 手机推来的 SIM / 通话 / 短信状态，落在 [AppState] 上给主界面读。 */
    private fun handleIndication(p: ByteArray) {
        runCatching {
            when (ShareMsg.opOf(p)) {
                ShareMsg.OP_SIM -> {
                    val v = ShareMsg.decodeSim(p)
                    AppState.simText = buildString {
                        append("SIM ").append(v.carrier.ifBlank { "(无运营商)" })
                        append(" 信号").append(v.signalLevel).append("/4")
                    }
                    Log.i(TAG, AppState.simText)
                }

                ShareMsg.OP_CALL -> {
                    val v = ShareMsg.decodeCall(p)
                    AppState.callText = when (v.state) {
                        ShareMsg.CALL_RINGING -> "来电 " + v.displayName.ifBlank { v.number.ifBlank { "未知号码" } }
                        ShareMsg.CALL_OFFHOOK -> "通话中 ${v.number} ${v.durationMs / 1000}s"
                        else -> ""
                    }
                }

                ShareMsg.OP_SMS -> {
                    val v = ShareMsg.decodeSms(p)
                    AppState.smsText = "${v.address}：${v.body}"
                }

                else -> {}
            }
        }.onFailure { Log.w(TAG, "IND 解析失败：$it") }
    }

    private fun stopAll(reason: String) {
        Log.i(TAG, "停止投屏：$reason")
        removeOverlay()
        server?.stop()
        server = null
        AppState.clearLink()
    }

    override fun onDestroy() {
        stopAll("服务销毁")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun leInt(b: ByteArray): Int =
        if (b.size < 4) -1
        else (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "投屏窗口", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 投屏")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        startForeground(NOTIF_ID, n)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "AndroidShareMirror"
        private const val CHANNEL = "androidshare_mirror"
        private const val NOTIF_ID = 7304

        const val ACTION_START = "com.androidshare.mirror.START"
        const val ACTION_STOP = "com.androidshare.mirror.STOP"
        const val EXTRA_PORT = "port"

        private const val DEFAULT_PORT = 7301

        private const val KEY_BACK = 4
        private const val KEY_HOME = 3
        private const val KEY_TASK = 187

        fun startIntent(ctx: Context, port: Int): Intent =
            Intent(ctx, MirrorService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP)
    }
}
