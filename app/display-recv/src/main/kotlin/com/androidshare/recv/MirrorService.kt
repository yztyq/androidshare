package com.androidshare.recv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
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
import android.widget.ImageView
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
 * 平板侧的投屏：一个悬浮小窗，不是独占全屏的播放器。
 *
 * 形态照着 ColorOS「设备互联」那套来：白色不透明外壳、大圆角、没有描边，
 * 顶上一条标题栏（左「−」收进悬浮球、中间设备名、右「×」关掉），
 * 底下三个纯图标键（菜单 / 最近任务 / 返回）—— 键上没有底、没有框，
 * 就是图标本身，因为这一条区域本来就是"这块归手机"的提示，不该再压画面。
 *
 * 触摸怎么分流很关键：窗口只在自己那块矩形里接管事件，
 * 摸窗口 = 操作手机，摸别处 = 照常操作平板。
 */
class MirrorService : Service() {

    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private var surfaceBox: FrameLayout? = null
    private var view: TextureShareView? = null
    private var titleLabel: TextView? = null
    private var panelParams: WindowManager.LayoutParams? = null

    /** 收起来的悬浮球，空表示没在收着。 */
    private var bubble: FrameLayout? = null

    private var knownWidth = 0
    private var knownHeight = 0

    private var server: CshrServer? = null
    private var listenPort = DEFAULT_PORT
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
                    Log.w(TAG, "没有悬浮窗权限，只有链路在工作")
                    updateNotification("缺「显示在其他应用上层」权限，画面显示不出来")
                } else {
                    buildPanel()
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

    // ------------------------------------------------------------ 配色

    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /** 外壳底色：白天纯白，夜里近黑（和系统其它浮层一致）。 */
    private val shellColor: Int get() = if (night) 0xFF161719.toInt() else 0xFFFFFFFF.toInt()

    /** 标题栏上那两个圆形小钮的底色，比外壳再浅/深一档。 */
    private val knobColor: Int get() = if (night) 0xFF2A2C30.toInt() else 0xFFF1F2F4.toInt()

    private val titleColor: Int get() = if (night) 0xFFE9EAEC.toInt() else 0xFF141618.toInt()

    private val keyColor: Int get() = if (night) 0xFFB9BEC6.toInt() else 0xFF8E939A.toInt()

    private val knobIconColor: Int get() = if (night) 0xFFE9EAEC.toInt() else 0xFF3A3D42.toInt()

    // ------------------------------------------------------------ 主窗口

    /**
     * 窗口 = 标题栏 + 画面 + 三个图标键，整体一块白色圆角壳。
     *
     * 画面高度取屏高的 62%，宽度按手机画面比例推；壳再各留 2dp 内边距，
     * 让画面和外壳之间有一道细缝，看起来才像"装在框里"而不是贴边。
     */
    private fun buildPanel() {
        if (root != null) return
        val density = resources.displayMetrics.density
        val metrics = resources.displayMetrics

        val srcW = if (knownWidth > 0) knownWidth else 1080
        val srcH = if (knownHeight > 0) knownHeight else 2400
        val bodyH = (metrics.heightPixels * BODY_RATIO).toInt()
        val bodyW = (bodyH.toFloat() * srcW / srcH).toInt().coerceAtLeast((150 * density).toInt())

        val titleH = (40 * density).toInt()
        val keyH = (50 * density).toInt()
        val pad = (2 * density).toInt()
        val radius = (22 * density).toInt()

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(shellColor)
                cornerRadius = radius.toFloat()
            }
            clipToOutline = true
        }

        // ---- 标题栏：左「−」中名字右「×」，只有空白处能拖
        val titleBar = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, titleH)
        }
        titleBar.addView(
            roundKnob(R.drawable.ic_as_minus, "收起来") { minimize() },
            FrameLayout.LayoutParams((34 * density).toInt(), (34 * density).toInt()).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                leftMargin = (8 * density).toInt()
            },
        )
        titleBar.addView(
            roundKnob(R.drawable.ic_as_close, "断开并关闭") { stopAll("点了关闭"); stopSelf() },
            FrameLayout.LayoutParams((34 * density).toInt(), (34 * density).toInt()).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = (8 * density).toInt()
            },
        )
        titleLabel = TextView(this).apply {
            text = AppState.peerName.ifBlank { "安卓互联" }
            textSize = 15f
            setTextColor(titleColor)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                leftMargin = (52 * density).toInt()
                rightMargin = (52 * density).toInt()
            }
        }
        titleBar.addView(titleLabel)
        shell.addView(titleBar)

        // ---- 画面
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(bodyW, bodyH).apply {
                leftMargin = pad
                rightMargin = pad
            }
            // 底色放在容器上：TextureView 不允许有 background drawable，设了会直接抛异常
            setBackgroundColor(Color.BLACK)
        }
        val v = TextureShareView(this).apply { keepScreenOn = true }
        v.onKeyframeReq = { req ->
            Log.i(TAG, "请求 IDR requestSeq=${leInt(req)}")
            server?.send(CshrFrame.KEYFRAME_REQ, req)
        }
        v.onInput = { payload ->
            val ok = server?.send(CshrFrame.INPUT, payload) ?: false
            if (!ok) Log.d(TAG, "输入回流没发出去（${payload.size} 字节）")
        }
        box.addView(
            v,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        shell.addView(box)

        // ---- 三个图标键：无底无框，只有图标
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, keyH)
        }
        keys.addView(iconKey(R.drawable.ic_as_menu, "菜单") { sendKey(KEY_MENU) })
        keys.addView(iconKey(R.drawable.ic_as_recent, "最近任务") { sendKey(KEY_TASK) })
        keys.addView(iconKey(R.drawable.ic_as_back, "返回") { sendKey(KEY_BACK) })
        shell.addView(keys)

        val (uw, uh) = usableSize()
        val winW = bodyW + pad * 2
        val winH = titleH + bodyH + keyH
        val lp = WindowManager.LayoutParams(
            winW,
            winH,
            overlayType(),
            // NOT_FOCUSABLE：不抢焦点，平板上别的应用照常能打字、能滚
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 默认贴右上角：像 OPPO 那样不压住页面标题，也不挡左边的主卡片
            x = panelParams?.x ?: (uw - winW - (16 * density).toInt())
            y = panelParams?.y
                ?: (72 * density).toInt().coerceAtMost((uh - winH).coerceAtLeast(0))
        }
        // 整条标题栏拿来拖；两个圆钮自己会吃掉点击，空白处才拖
        dragBy(titleBar, lp, shell)

        runCatching { wm.addView(shell, lp) }
            .onFailure {
                Log.e(TAG, "悬浮窗添加失败：${it.message}")
                updateNotification("悬浮窗被系统拒绝：${it.message}")
                return
            }

        root = shell
        surfaceBox = box
        view = v
        panelParams = lp
        Log.i(TAG, "投屏窗就绪 ${lp.width}x${lp.height}（手机画面 ${srcW}x$srcH）")
    }

    /** 悬浮窗要"显示在其他应用上层"，没有这个授权窗口加不上去。 */
    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /** 悬浮窗可用的窗口尺寸（扣掉状态栏与导航条）；窗口坐标就是相对这块区域的。 */
    private fun usableSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = resources.displayMetrics
            m.widthPixels to m.heightPixels
        }

    /** 标题栏上那个浅灰圆底 + 一个图标的小钮。 */
    private fun roundKnob(iconRes: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(knobIconColor)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val d = resources.displayMetrics.density
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(knobColor)
            }
            setPadding((9 * d).toInt(), (9 * d).toInt(), (9 * d).toInt(), (9 * d).toInt())
            setOnClickListener { onClick() }
        }

    /** 底部虚拟键：撑满三等分，只有图标，按下时给一点反馈。 */
    private fun iconKey(iconRes: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(keyColor)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            val d = resources.displayMetrics.density
            setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            setOnClickListener { onClick() }
        }

    /** 让某个 View 按住能拖动整个窗口（坐标记的是窗口位置，不是手指绝对位置）。 */
    private fun dragBy(handle: View, lp: WindowManager.LayoutParams, win: View) {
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
                    // 拖出屏幕就回不来；坐标原点是状态栏下方那块内容区，所以边界要用可用窗口尺寸，
                    // 不能用 displayMetrics（它含状态栏和导航条，会把窗口算到屏幕外面去）
                    val (uw, uh) = usableSize()
                    val nx = startX + (e.rawX - downRawX).toInt()
                    val ny = startY + (e.rawY - downRawY).toInt()
                    lp.x = nx.coerceIn(-(lp.width / 4), uw - lp.width / 4)
                    lp.y = ny.coerceIn(0, (uh - lp.height).coerceAtLeast(0))
                    runCatching { wm.updateViewLayout(win, lp) }
                    true
                }

                else -> false
            }
        }
    }

    private fun sendKey(code: Int) {
        val ok = server?.send(CshrFrame.INPUT, Cshr.encodeInput(Cshr.ACT_KEY, 0, 0, 0, code)) ?: false
        Log.i(TAG, "虚拟按键 $code 发送${if (ok) "成功" else "失败"}")
    }

    /** 拿到 VIDEO_CONFIG 之后，按真实画面比例把窗口重算一次。 */
    private fun fitToAspect() {
        if (knownWidth <= 0 || knownHeight <= 0) return
        val shell = root ?: return
        val box = surfaceBox ?: return
        val lp = shell.layoutParams as? WindowManager.LayoutParams ?: return

        val density = resources.displayMetrics.density
        val metrics = resources.displayMetrics
        val bodyH = (metrics.heightPixels * BODY_RATIO).toInt()
        val bodyW = (bodyH.toFloat() * knownWidth / knownHeight).toInt().coerceAtLeast((150 * density).toInt())
        val pad = (2 * density).toInt()

        lp.width = bodyW + pad * 2
        lp.height = (44 * density).toInt() + bodyH + (46 * density).toInt()
        runCatching { wm.updateViewLayout(shell, lp) }
        box.layoutParams = LinearLayout.LayoutParams(bodyW, bodyH).apply {
            leftMargin = pad
            rightMargin = pad
        }
        Log.i(TAG, "窗口按画面重算 ${lp.width}x${lp.height}")
    }

    // ------------------------------------------------------------ 收进悬浮球

    /**
     * 「−」不是关掉，是收起来：画面继续解，只是不占地方。
     *
     * 和 OPPO 一样收成屏幕右下角一个圆球，点一下展开回原位；
     * 球也能拖，但拖过一段距离就不再当点击处理。
     */
    private fun minimize() {
        val shell = root ?: return
        root = null
        runCatching { wm.removeView(shell) }
        showBubble()
        Log.i(TAG, "已收进悬浮球")
    }

    private fun showBubble() {
        if (bubble != null) return
        val density = resources.displayMetrics.density
        val metrics = resources.displayMetrics
        val size = (48 * density).toInt()

        val ball = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF2E6BE6.toInt())
            }
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_as_cast)
            contentDescription = "展开投屏窗"
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                setMargins((13 * density).toInt(), (13 * density).toInt(), (13 * density).toInt(), (13 * density).toInt())
            }
        }
        ball.addView(icon)

        val lp = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = metrics.widthPixels - size - (16 * density).toInt()
            y = metrics.heightPixels - size - (96 * density).toInt()
        }

        // 拖动 vs 点击：位移超过一小段就当拖，不展开
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (Math.abs(dx) > 12 || Math.abs(dy) > 12) moved = true
                    lp.x = startX + dx.toInt()
                    lp.y = startY + dy.toInt()
                    runCatching { wm.updateViewLayout(ball, lp) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        hideBubble()
                        buildPanel()
                        // 收起期间画面控件被销毁过，回来要一个新 IDR 才不会一直花
                        server?.send(CshrFrame.KEYFRAME_REQ, leBytes(++reqSeq))
                    }
                    true
                }

                else -> false
            }
        }

        runCatching { wm.addView(ball, lp) }.onSuccess { bubble = ball }
    }

    private fun hideBubble() {
        val ball = bubble ?: return
        bubble = null
        runCatching { wm.removeView(ball) }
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
            AppState.connected = true
            AppState.receiving = true
            AppState.peerName = name
            TunnelBus.sender = { t, p -> server?.send(t, p) ?: false }
            val id = reqSeq++
            server?.send(CshrFrame.RIL_REQ, ShareMsg.encodeSync(ShareMsg.Sync(id)))
            Log.i(TAG, "手机接入 $name，已发 SYNC reqId=$id")
            main.post {
                updateNotification("已连 $name")
                titleLabel?.text = name
            }
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
            main.post { titleLabel?.text = name.ifBlank { "安卓互联" } }
        }

        override fun onClientDisconnected(reason: String) {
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
        hideBubble()
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        view = null
        surfaceBox = null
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

    private fun leBytes(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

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

        /** 画面占屏高的比例：0.62 时 6.7 寸手机落在平板上一只手够得着。 */
        private const val BODY_RATIO = 0.74f

        const val ACTION_START = "com.androidshare.mirror.START"
        const val ACTION_STOP = "com.androidshare.mirror.STOP"
        const val EXTRA_PORT = "port"

        private const val DEFAULT_PORT = 7301

        /** 手机侧按 AOSP keycode 走 `input keyevent`，这里用的是同一套编号。 */
        private const val KEY_BACK = 4
        private const val KEY_HOME = 3
        private const val KEY_TASK = 187
        private const val KEY_MENU = 82

        fun startIntent(ctx: Context, port: Int): Intent =
            Intent(ctx, MirrorService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP)
    }
}
