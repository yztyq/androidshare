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
// 平板 logcat 读不出来，投屏相关日志统一落盘到 as.log（CshrLog 的 sink 由 HomeActivity 注入）
import com.androidshare.transport.CshrLog as Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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

    /** 画面没出来时盖在画面区的"正在连接 xxx 手机"+转圈。 */
    private var waitingView: View? = null
    private var waitingText: TextView? = null

    /** 收起来的悬浮球，空表示没在收着。 */
    private var bubble: FrameLayout? = null

    private var knownWidth = 0
    private var knownHeight = 0

    private var server: CshrServer? = null
    private var listenPort = DEFAULT_PORT
    private var reqSeq = 1

    /** 这次要不要摆浮窗：只建通道时不要，真有画面了再补上。 */
    private var uiWanted = true

    /**
     * 这条投屏链路是否已经在 [AppState] 里记过一笔引用。
     *
     * **必须是引用计数，不能直接写 connected。** 通信共享走 LinkService 那条 7303，
     * 投屏走这里的 7301，两条各自建、各自断。以前这里 `AppState.connected = false`，
     * 于是"点 × 关投屏"会把还通着的通信共享一起标成断开 —— 两边界面同时跳"未连接"，
     * 而实际 7303 一直是活的。AppState 里那套 attachLink/detachLink 就是为这件事写的。
     */
    @Volatile private var refHeld = false

    private val main = Handler(Looper.getMainLooper())

    /** 解码统计的定时任务：出画面后每 2 秒把这 2 秒的进/丢/出打一行，卡顿时能分清是网络还是解码。 */
    private var statsTask: Runnable? = null

    private fun startDecodeStats() {
        if (statsTask != null) return
        val t = object : Runnable {
            private var lastIn = 0L
            private var lastDrop = 0L
            private var lastOut = 0L
            private var lastMs = System.currentTimeMillis()
            override fun run() {
                val v = view
                if (v == null) {
                    statsTask = null
                    return
                }
                val (i, d, o) = v.decoderStats()
                val now = System.currentTimeMillis()
                val span = (now - lastMs).coerceAtLeast(1L)
                Log.i(
                    TAG,
                    "解码统计（2s）：进 %d 丢 %d 出 %d → %.1f fps".format(
                        i - lastIn, d - lastDrop, o - lastOut, (o - lastOut) * 1000.0 / span,
                    ),
                )
                lastIn = i
                lastDrop = d
                lastOut = o
                lastMs = now
                main.postDelayed(this, 2000)
            }
        }
        statsTask = t
        main.postDelayed(t, 2000)
    }

    private fun stopDecodeStats() {
        statsTask?.let { main.removeCallbacks(it) }
        statsTask = null
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                listenPort = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                // 只建通道（点「建立连接」）时不要摆窗口：那块浮层会盖住主页右上的按钮，
                // 人再想点「断开连接」就点不到了。等真有画面（VIDEO_CONFIG）再自己弹出来。
                uiWanted = intent.getBooleanExtra(EXTRA_UI, true)
                startForegroundCompat(buildNotification("正在等手机接入…"))
                if (uiWanted) showUi()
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

    /** 画面还没出时的底色：白天近白，夜里近黑，别留一块死黑。 */
    private val emptyColor: Int get() = if (night) 0xFF202124.toInt() else 0xFFF4F5F7.toInt()

    private val emptyTextColor: Int get() = if (night) 0xFF9AA0A8.toInt() else 0xFF8B9099.toInt()

    /** 标题栏显示被连接的手机型号，取不到就写"安卓互联"。 */
    private fun peerTitle(): String {
        val n = AppState.peerName
            .substringAfter("· ")
            .ifBlank { AppState.peerName }
            .trim()
        return n.ifBlank { "安卓互联" }
    }

    /** 画面区尺寸，一次算清楚给 buildPanel 和 fitToAspect 共用。 */
    private class PanelDims(
        val bodyW: Int,
        val bodyH: Int,
        val titleH: Int,
        val keyH: Int,
        val pad: Int,
    ) {
        val winW: Int get() = bodyW + pad * 2
        val winH: Int get() = titleH + bodyH + keyH
    }

    /**
     * 画面区尺寸：**严格等于手机画面的宽高比**，任何一边都不许拉伸。
     *
     * 规则（用户 2026-12-30 明确要求）：
     *   - 手机竖屏（高是长边）：画面高度取 min(手机画面高度, 平板放得下的高度)，
     *     宽度按同比例算出来；高度没超出平板就按手机画面原像素 1:1，超出就整体等比缩小。
     *   - 手机横屏（宽是长边）：同样，宽度取 min(手机画面宽度, 放得下的宽度)，高度等比。
     *   - 上限 = 屏幕可用区（已扣状态栏、导航栏）再各留 8dp，减掉标题栏与底部按键条，
     *     保证**整窗**（外壳）完整落在平板屏幕里，不会出现画面比平板还大、按键被裁掉。
     */
    private fun panelDims(srcW: Int, srcH: Int): PanelDims {
        val d = resources.displayMetrics.density
        val pad = (2 * d).toInt()
        val titleH = (32 * d).toInt()
        val keyH = (38 * d).toInt()
        val reserve = (8 * d).toInt()
        val (uw, uh) = usableSize()

        val maxBodyH = ((uh - reserve * 2 - titleH - keyH)).coerceAtLeast((200 * d).toInt())
        val maxBodyW = ((uw - reserve * 2 - pad * 2)).coerceAtLeast((120 * d).toInt())

        var bodyW: Int
        var bodyH: Int
        if (srcH >= srcW) {
            // 竖屏：先定高，宽跟着比例
            bodyH = minOf(srcH, maxBodyH)
            bodyW = Math.round(bodyH.toFloat() * srcW / srcH)
        } else {
            // 横屏：先定宽，高跟着比例
            bodyW = minOf(srcW, maxBodyW)
            bodyH = Math.round(bodyW.toFloat() * srcH / srcW)
        }
        // 另一边万一还是越界（极端比例：超宽/超长的手机），按严的那一边再缩一次，比例不动
        if (bodyW > maxBodyW) {
            bodyW = maxBodyW
            bodyH = Math.round(bodyW.toFloat() * srcH / srcW)
        }
        if (bodyH > maxBodyH) {
            bodyH = maxBodyH
            bodyW = Math.round(bodyH.toFloat() * srcW / srcH)
        }
        return PanelDims(
            bodyW = bodyW.coerceAtLeast(1),
            bodyH = bodyH.coerceAtLeast(1),
            titleH = titleH,
            keyH = keyH,
            pad = pad,
        )
    }

    /** 画面区里那层"正在连接 xxx 手机"+转圈。 */
    private fun buildWaitingView(): View {
        val d = resources.displayMetrics.density
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(emptyColor)
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams((26 * d).toInt(), (26 * d).toInt())
            indeterminateTintList = android.content.res.ColorStateList.valueOf(emptyTextColor)
        }
        val label = TextView(this).apply {
            text = waitingHint()
            textSize = 13f
            setTextColor(emptyTextColor)
            gravity = Gravity.CENTER
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (10 * d).toInt() }
        }
        wrap.addView(spinner)
        wrap.addView(label)
        waitingText = label
        return wrap
    }

    private fun waitingHint(): String =
        if (AppState.connected) "正在连接 ${peerTitle()} 手机…" else "正在等待手机接入…"

    /** 有画面了就把等待层摘掉，断了再盖上。 */
    private fun showWaiting(show: Boolean) {
        val w = waitingView ?: return
        if (show) waitingText?.text = waitingHint()
        w.visibility = if (show) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------ 主窗口

    /** 把浮窗摆出来；已经摆过或没有权限就什么都不做（幂等）。 */
    private fun showUi() {
        if (!canOverlay()) {
            Log.w(TAG, "没有悬浮窗权限，只有链路在工作")
            updateNotification("缺「显示在其他应用上层」权限，画面显示不出来")
            return
        }
        buildPanel()
    }

    /**
     * 窗口 = 标题栏 + 画面 + 三个图标键，整体一块白色圆角壳。
     *
     * 画面高度取屏高的 62%，宽度按手机画面比例推；壳再各留 2dp 内边距，
     * 让画面和外壳之间有一道细缝，看起来才像"装在框里"而不是贴边。
     */
    private fun buildPanel() {
        if (root != null) return
        val density = resources.displayMetrics.density

        val srcW = if (knownWidth > 0) knownWidth else 1080
        val srcH = if (knownHeight > 0) knownHeight else 2400
        val dims = panelDims(srcW, srcH)
        val bodyW = dims.bodyW
        val bodyH = dims.bodyH
        val titleH = dims.titleH
        val keyH = dims.keyH
        val pad = dims.pad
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
        // 圆钮直径不能超过标题栏高度，否则会顶出壳的圆角看着像"溢出"
        val knobSize = minOf((34 * density).toInt(), titleH - (10 * density).toInt())
        val titleBar = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, titleH)
        }
        titleBar.addView(
            roundKnob(R.drawable.ic_as_minus, "收起来", knobSize) { minimize() },
            FrameLayout.LayoutParams(knobSize, knobSize).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                leftMargin = (6 * density).toInt()
            },
        )
        titleBar.addView(
            roundKnob(R.drawable.ic_as_close, "断开并关闭", knobSize) { stopAll("点了关闭"); stopSelf() },
            FrameLayout.LayoutParams(knobSize, knobSize).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                rightMargin = (6 * density).toInt()
            },
        )
        titleLabel = TextView(this).apply {
            text = peerTitle()
            textSize = 14f
            setTextColor(titleColor)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                leftMargin = (44 * density).toInt()
                rightMargin = (44 * density).toInt()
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
            // 底色放在容器上：TextureView 不允许有 background drawable，设了会直接抛异常。
            // 没出画面时用近白（夜间近黑），看着像"空屏"而不是一块黑。
            setBackgroundColor(emptyColor)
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
        // 画面还没出来时盖一层"正在连接 xxx 手机" + 转圈
        val waiting = buildWaitingView()
        box.addView(
            waiting,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        waitingView = waiting
        shell.addView(box)

        // ---- 三个图标键：无底无框，只有图标
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, keyH)
        }
        keys.addView(iconKey(R.drawable.ic_as_menu, "菜单") { sendKey(KEY_MENU) })
        keys.addView(iconKey(R.drawable.ic_as_recent, "最近任务") { sendKey(KEY_TASK) })
        keys.addView(iconKey(R.drawable.ic_as_back, "返回") { sendKey(KEY_BACK) })
        shell.addView(keys)

        val (uw, uh) = usableSize()
        val winW = bodyW + pad * 2
        val winH = titleH + bodyH + keyH
        val reserve = (8 * density).toInt()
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
            // 竖直方向默认居中：手机竖屏时窗口几乎占满平板高度，贴 72dp 会顶到状态栏、
            // 底边又被导航条吃掉；居中就能保证整窗完整可见
            y = panelParams?.y
                ?: ((uh - winH) / 2).coerceIn(reserve, (uh - winH - reserve).coerceAtLeast(reserve))
        }
        // 整条标题栏和底部按键条都能拖；圆钮和三个键自己吃点击，空白处才拖
        dragBy(titleBar, lp, shell)
        dragBy(keys, lp, shell)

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

    /**
     * 悬浮窗可用的窗口尺寸；窗口坐标原点是状态栏下方那块内容区，所以要把系统栏减掉。
     * 用 currentWindowMetrics 拿不到 insets（服务没有 window），就按系统栏高度硬减。
     */
    private fun usableSize(): Pair<Int, Int> {
        val m = resources.displayMetrics
        val statusH = sysDimen("status_bar_height")
        val navH = sysDimen("navigation_bar_height")
        val h = (m.heightPixels - statusH - navH).coerceAtLeast(m.heightPixels / 2)
        return m.widthPixels to h
    }

    private fun sysDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /** 标题栏上那个浅灰圆底 + 一个图标的小钮。 */
    /** 标题栏上那个浅灰圆底 + 一个图标的小钮，直径由标题栏高度决定。 */
    private fun roundKnob(iconRes: Int, desc: String, size: Int, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(knobIconColor)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(knobColor)
            }
            // 图标部分留直径的 ~38%，图标自己再缩进一圈，看起来才不顶到圆边
            val p = (size * 0.30f).toInt()
            setPadding(p, p, p, p)
            setOnClickListener { onClick() }
        }

    /**
     * 底部虚拟键：每个只占 56dp 宽并居中排布，键与键之间留空，
     * 空出来的地方按住就能拖窗口（否则整条都被键吃掉，底边拖不动）。
     */
    private fun iconKey(iconRes: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(keyColor)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER
            val d = resources.displayMetrics.density
            layoutParams = LinearLayout.LayoutParams((56 * d).toInt(), LinearLayout.LayoutParams.MATCH_PARENT)
                .apply {
                    leftMargin = (10 * d).toInt()
                    rightMargin = (10 * d).toInt()
                }
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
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
                    val r = (8 * resources.displayMetrics.density).toInt()
                    val nx = startX + (e.rawX - downRawX).toInt()
                    val ny = startY + (e.rawY - downRawY).toInt()
                    lp.x = nx.coerceIn(-(lp.width / 4), uw - lp.width / 4)
                    // 竖直方向始终让整窗留在屏幕里：上面不越 8dp，下面不压导航条
                    lp.y = ny.coerceIn(r, (uh - lp.height - r).coerceAtLeast(r))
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

    /** 拿到 VIDEO_CONFIG 之后，按手机真实分辨率把窗口重算一次。 */
    private fun fitToAspect() {
        if (knownWidth <= 0 || knownHeight <= 0) return
        val shell = root ?: return
        val box = surfaceBox ?: return
        val lp = shell.layoutParams as? WindowManager.LayoutParams ?: return

        val dims = panelDims(knownWidth, knownHeight)
        lp.width = dims.winW
        lp.height = dims.winH

        // 重算后原来贴右边/贴底的坐标可能越界，拉回可用区
        val (uw, uh) = usableSize()
        val r = (8 * resources.displayMetrics.density).toInt()
        lp.x = lp.x.coerceIn(-(lp.width / 4), (uw - lp.width).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(r, (uh - lp.height - r).coerceAtLeast(r))

        runCatching { wm.updateViewLayout(shell, lp) }
        box.layoutParams = LinearLayout.LayoutParams(dims.bodyW, dims.bodyH).apply {
            leftMargin = dims.pad
            rightMargin = dims.pad
        }
        Log.i(TAG, "窗口按画面重算 ${lp.width}x${lp.height}（手机 ${knownWidth}x$knownHeight）")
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
        // removeViewImmediate：同步摘掉 Surface 和输入通道，不走下一帧的异步销毁。
        // ColorOS 上 removeView 是排队的，窗口的 input channel 还没销毁就又 addView 一枚新的，
        // 新的那枚会拿不到触摸（点哪儿都没反应）。用 immediate 把这个窗口彻底拆干净再收球。
        runCatching { wm.removeViewImmediate(shell) }
            .onFailure { Log.w(TAG, "收进悬浮球时摘窗失败：${it.message}") }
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
        runCatching { wm.removeViewImmediate(ball) }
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
            // accept 到连接不等于通道可用：还要过 HELLO 与 PSK 认证（见 onAuthenticated）
            AppState.receiving = true
            AppState.peerName = name
            TunnelBus.sender = { t, p -> server?.send(t, p) ?: false }
            val id = reqSeq++
            server?.send(CshrFrame.RIL_REQ, ShareMsg.encodeSync(ShareMsg.Sync(id)))
            Log.i(TAG, "手机接入 $name，已发 SYNC reqId=$id")
            main.post {
                updateNotification("正在认证 $name")
                titleLabel?.text = peerTitle()
                // 刚连上不等于有画面，先亮着"正在连接 xxx 手机…"，等第一份 VIDEO_CONFIG 再撤
                showWaiting(true)
            }
        }

        override fun onAuthenticated() {
            // 引用计数：通信共享那条也活着时，关投屏不该把 connected 拉低
            if (!refHeld) {
                refHeld = true
                AppState.attachLink()
            }
            Log.i(TAG, "会话认证通过，通道可用")
            main.post {
                updateNotification("通道已就绪 · 等手机推画面")
                titleLabel?.text = peerTitle()
            }
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
            main.post {
                titleLabel?.text = peerTitle()
                if (waitingView?.visibility == View.VISIBLE) waitingText?.text = waitingHint()
            }
        }

        override fun onClientDisconnected(reason: String) {
            // 断之前是不是已经在放画面了：是的话这一轮多半只是链路抖了一下
            // （平板 Wi-Fi 被系统切走再切回来、手机侧重连），马上盖上"正在等待手机接入"
            // 就等于告诉用户"断了"，画面还会闪一下。
            val wasWatching = AppState.mirroring
            // 只减自己这一笔：7303 那条还在时 connected 必须继续为真，
            // 否则"关投屏"会让两端一起跳成"未连接"（而通信共享其实还通着）。
            if (refHeld) {
                refHeld = false
                AppState.detachLink()
            }
            AppState.receiving = false
            AppState.mirroring = false
            TunnelBus.sender = null
            Log.w(TAG, "断开：$reason")
            main.post {
                updateNotification("断开：$reason，等重连")
                if (wasWatching) {
                    // 有画过：留最后一帧，4 秒内没重连上再盖等待层
                    main.postDelayed({
                        if (!AppState.connected) showWaiting(true)
                    }, 4000)
                } else {
                    showWaiting(true)
                }
            }
            // 画面停在最后一帧不清屏，但等待层要重新盖上，免得让人以为还在投
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.VIDEO_CONFIG -> {
                    val cfg = Cshr.decodeConfig(frame.payload)
                    knownWidth = cfg.width
                    knownHeight = cfg.height
                    Log.i(TAG, "VIDEO_CONFIG ${cfg.width}x${cfg.height} @${cfg.fps}fps")
                    main.post {
                        // 只建过通道、没摆窗口的（点的是「建立连接」而不是「投屏」），
                        // 现在手机真开始推流了，把窗口补出来。判据是"还没摆过窗"，
                        // 不能看 uiWanted——那个只决定服务刚起来时摆不摆，点「建立连接」
                        // 时它是 false，照它判就永远不会弹窗（之前手机点投屏平板没反应就是这个）。
                        if (view == null) showUi()
                        view?.config = cfg
                        fitToAspect()
                        // 有配置就说明手机开始推流了，撤掉等待层
                        showWaiting(false)
                        // 真在收画面了，首页「投屏」卡片这时候才该点亮
                        AppState.mirroring = true
                        // 开始每 2 秒打解码统计（进/丢/出 + 实际送显帧率）
                        startDecodeStats()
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
                    AppState.simIccid = v.iccid
                    AppState.simImsi = v.imsi
                    AppState.simMcc = v.mcc
                    AppState.simMnc = v.mnc
                    Log.i(TAG, AppState.simText +
                            " plmn=" + v.mcc + v.mnc +
                            " iccid=" + (if (v.iccid.isEmpty()) "(无)" else "有") +
                            " imsi=" + (if (v.imsi.isEmpty()) "(无)" else "有"))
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
        stopDecodeStats()
        val wasWatching = AppState.mirroring || AppState.receiving
        hideBubble()
        // 同上：关窗也要 immediate。留一个"还在 WMS 里但 View 已经 detach"的窗口，
        // 它会继续占着输入通道，后续点击全被投给一个没人处理的窗口 —— 就是"点不动"。
        root?.let { r ->
            runCatching { wm.removeViewImmediate(r) }
                .onFailure { Log.w(TAG, "关窗失败：${it.message}") }
        }
        root = null
        view = null
        surfaceBox = null
        waitingView = null
        waitingText = null
        titleLabel = null

        // 停投屏的信令必须在 server 关掉之前发出去。
        //
        // 2026-12-30 真机：平板窗口关了，手机上还挂着"正在发送"、ScreenCaptureService 继续采。
        // 原因就是这段原来写在 server?.stop() 之后 —— 那时 TunnelBus.sender 里的 server 已经
        // 是 null，send 一律返回 false，信令永远到不了对端。
        if (wasWatching) {
            val seq = (System.currentTimeMillis() and 0xFF).toInt()
            val sent = runCatching {
                TunnelBus.sender?.invoke(CshrFrame.DATA, ShareMsg.encodeCast(ShareMsg.OP_CAST_STOP, seq))
            }.onFailure { Log.w(TAG, "发停投屏信令失败：${it.message}") }.getOrNull() ?: false
            Log.i(TAG, "已请求手机停止推流：$sent")
        }
        server?.stop()
        server = null
        // 只清"我在收画面"这一层，绝不 clearLink()：
        // 通信共享链路是另一条连接，投屏停掉跟它没关系。以前这里整把清掉，
        // 于是平板上的投屏服务一停（空闲、切后台被收），首页立刻从"已连接"
        // 掉成"未连接"，而手机那头明明还连着——两端状态就是这么打起来的。
        AppState.receiving = false
        AppState.mirroring = false
        // 服务真的收摊时兜一次底：连接可能没走 onClientDisconnected（例如根本没连上），
        // 引用没还回去就会让 connected 永远为真，界面一直"已连接"。
        if (refHeld) {
            refHeld = false
            AppState.detachLink()
        }
        // 告诉手机侧"这轮别推了"的动作已经挪到上面（必须在 server 关掉之前发）。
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

        /** 要不要立刻摆出画面小窗。只建通道时传 false，浮层别压住主页按钮。 */
        const val EXTRA_UI = "ui"

        private const val DEFAULT_PORT = 7301

        /** 手机侧按 AOSP keycode 走 `input keyevent`，这里用的是同一套编号。 */
        private const val KEY_BACK = 4
        private const val KEY_HOME = 3
        private const val KEY_TASK = 187
        private const val KEY_MENU = 82

        fun startIntent(ctx: Context, port: Int, ui: Boolean = true): Intent =
            Intent(ctx, MirrorService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PORT, port)
                .putExtra(EXTRA_UI, ui)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP)
    }
}
