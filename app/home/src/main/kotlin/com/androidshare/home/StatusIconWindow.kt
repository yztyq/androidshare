package com.androidshare.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 状态栏那一格「AL-sim ▁▂▃▄」。
 *
 * 为什么不挂进 SystemUI：实测往 SystemUI 状态栏布局里 addView，会让它在 Compose 的
 * measure 阶段崩，连崩三次 LSPosed 直接进安全模式（2026-12-30 02:30 那次）；
 * 换成通知 smallIcon 也不行 —— ColorOS 不给前台服务通知在状态栏留图标，把通道
 * 重要度从 LOW 提到 DEFAULT 也照样不显示。
 *
 * 于是走第三条路：自己开一个不可点、不可聚焦的 overlay 小窗，贴在状态栏右侧、
 * 蓝牙图标左边。它不进 SystemUI 进程，崩不了系统界面；位置写死，所以"一直在蓝牙
 * 前面"；底色是白胶囊，浅色/深色状态栏上都看得清，柱子颜色与系统图标同色系。
 */
object StatusIconWindow {
    private const val TAG = "AlsimStatus"

    /** 徽标右边缘距屏幕右边的距离（dp），只在 SystemUI 还没报过真坐标时兜底。 */
    private const val RIGHT_OFFSET_DP = 148f
    private const val WIDTH_DP = 64f

    /** SystemUI 侧发的锚点广播：蓝牙（或右侧图标区最左一枚）图标的右偏移，px。 */
    private const val ACTION_ANCHOR = "com.androidshare.action.ALSIM_ANCHOR"

    private var wm: WindowManager? = null
    private var badge: Badge? = null
    private var level = -1
    private var appCtx: Context? = null

    /** 真锚点（px）。>0 表示 SystemUI 已经量到了，优先用它。 */
    private var anchorPx = -1
    private var receiverOn = false

    /** 信号回调来自链路线程（as-conn-r），WindowManager 只能在有 Looper 的线程碰。 */
    private val main = Handler(Looper.getMainLooper())

    /** 信号变了就刷；level < 0（未连接）就直接收掉图标。 */
    fun update(ctx: Context, lvl: Int) {
        level = lvl
        appCtx = ctx.applicationContext
        appCtx?.let { ensureReceiver(it) }
        main.post { apply(lvl) }
    }

    /**
     * 收 SystemUI 报来的锚点。以前 x 写死 148dp，蓝牙一开、网速图标一冒出来就压上去了；
     * 现在每 0.7 秒跟一次真实坐标，图标怎么增减都贴着左边那个。
     */
    private fun ensureReceiver(c: Context) {
        if (receiverOn) return
        receiverOn = true
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val dx = intent?.getIntExtra("dx", -1) ?: -1
                if (dx > 0) main.post { setAnchor(dx) }
            }
        }
        runCatching {
            val f = IntentFilter(ACTION_ANCHOR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                c.registerReceiver(rcv, f, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                c.registerReceiver(rcv, f)
            }
            FileLog.i(TAG, "AL-sim 锚点广播已监听")
        }.onFailure {
            receiverOn = false
            FileLog.w(TAG, "AL-sim 锚点广播注册失败：${it.message}")
        }
    }

    private fun setAnchor(px: Int) {
        if (px == anchorPx) return
        anchorPx = px
        val b = badge ?: return
        val w = wm ?: return
        val lp = b.layoutParams as? WindowManager.LayoutParams ?: return
        if (lp.x == px) return
        lp.x = px
        runCatching { w.updateViewLayout(b, lp) }
            .onFailure { FileLog.w(TAG, "AL-sim 挪位失败：${it.message}") }
    }

    private fun apply(lvl: Int) {
        val c = appCtx ?: return
        if (lvl < 0) {
            hideNow()
            return
        }
        val d = c.resources.displayMetrics.density
        var b = badge
        if (b == null) {
            b = Badge(c).also { v ->
                val lp = WindowManager.LayoutParams(
                    (WIDTH_DP * d).toInt(),
                    statusBarHeight(c).coerceAtLeast((24 * d).toInt()),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = if (anchorPx > 0) anchorPx else (RIGHT_OFFSET_DP * d).toInt()
                    y = 0
                }
                val w = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                runCatching { w.addView(v, lp); wm = w }
                    .onFailure { FileLog.w(TAG, "AL-sim 状态栏窗口挂不上：${it.message}") }
                // 关键：以前这里忘了把 badge 存回去，于是每次信号刷新都 addView 一枚新的，
                // 状态栏上叠出「AL- AL- AL-sim」重影。只许有一枚。
                badge = v
            }
        }
        b.visibility = View.VISIBLE
        b.setLevel(lvl)
    }

    fun hide() {
        level = -1
        main.post { hideNow() }
    }

    private fun hideNow() {
        // 只隐藏、不 removeView：ColorOS 上 remove 偶尔失败（被吞掉），下一次 add 就
        // 会多叠一枚，截图里出现「AL- AL- AL-sim」重影。窗口留着，信号回来直接复用。
        badge?.visibility = View.GONE
    }

    /** 复用当前 level，比如 App 重启后信号还在（文件里有值）时补一次。 */
    fun refresh(ctx: Context) {
        if (level >= 0) update(ctx, level)
    }

    private fun statusBarHeight(c: Context): Int {
        val id = c.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) {
            c.resources.getDimensionPixelSize(id)
        } else {
            (28 * c.resources.displayMetrics.density).toInt()
        }
    }

    /**
     * 「AL-sim」+ 4 根越右越高的柱，点亮根数 = 信号格数。
     *
     * 底色是半透明白胶囊、字与柱是深色：这一屏状态栏可能是紫底（App 内）、
     * 也可能是白底（桌面/设置），纯白字一进白底就没了、纯黑字一进紫底又糊；
     * 白胶囊 + 深色内容两头都立得住，也正好是用户给的样图那种窄条。
     */
    private class Badge(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xEBFFFFFF.toInt() }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1B1B1B.toInt()
            textSize = 10.5f * d
            typeface = Typeface.DEFAULT_BOLD
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1B1B1B.toInt() }
        private var lv = 0

        fun setLevel(v: Int) {
            lv = v.coerceIn(0, 4)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val wpx = width.toFloat()
            if (wpx <= 0f) return
            val hpx = height.toFloat()
            val cy = hpx / 2f
            val capH = 17f * d
            val inset = 2f * d
            canvas.drawRoundRect(
                RectF(inset, cy - capH / 2f, wpx - inset, cy + capH / 2f),
                capH / 2f, capH / 2f, bg,
            )

            val baseline = cy - (fg.descent() + fg.ascent()) / 2f
            canvas.drawText("AL-sim", inset + 4.5f * d, baseline, fg)

            val barW = 2.6f * d
            val gap = 2.0f * d
            val maxH = 9.5f * d
            val barsRight = wpx - inset - 5f * d
            var x = barsRight - (4 * barW + 3 * gap)
            val bottom = cy + capH / 2f - 3.4f * d
            val hs = floatArrayOf(0.34f, 0.56f, 0.78f, 1f)
            for (i in 0 until 4) {
                barPaint.alpha = if (i < lv) 255 else 70
                val bh = hs[i] * maxH
                canvas.drawRoundRect(
                    RectF(x, bottom - bh, x + barW, bottom),
                    barW / 2f, barW / 2f, barPaint,
                )
                x += barW + gap
            }
        }
    }
}
