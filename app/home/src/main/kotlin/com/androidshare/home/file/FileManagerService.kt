package com.androidshare.home.file

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import com.androidshare.R
import com.androidshare.home.FileLog

/**
 * 文件互传的悬浮窗宿主。
 *
 * 为什么不再用 Activity 承载这套界面：Activity 一退到后台，它那块窗口就跟着没了，
 * 用户切到桌面或别的 App 就看不见文件互传了。要让窗口像投屏窗那样飘在所有东西
 * 上面，只有 Service 用 WindowManager 挂的 view 才行（投屏就是这么做的）。
 *
 * 这套界面本身没有重写 —— 它搬到了 [FileManagerPanel]，这里只管窗口：挂上去、
 * 收成 48dp 小球、展开、关掉，以及"打字时要焦点、平时不要焦点"。
 */
class FileManagerService : Service(), FileManagerPanel.Host {

    private lateinit var wm: WindowManager
    private var root: View? = null
    private var panel: FileManagerPanel? = null
    private var ball: View? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        wm = getSystemService(WindowManager::class.java)
        startForegroundCompat()
        attachWindow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (root == null) {
            attachWindow()
        } else {
            // 已经在跑又被点了一次入口：把球收起来、窗口摆回默认位置
            hideBall()
            val r = root
            val p = panel
            if (r != null && p != null) {
                if (r.parent == null) {
                    runCatching { wm.addView(r, p.currentParams()) }
                }
                p.reopen()
                p.refreshVisible()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        hideBall()
        root?.let { r -> runCatching { wm.removeView(r) } }
        root = null
        panel = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 窗口

    /**
     * 把界面挂到最上层。
     *
     * 用 themed context inflate：布局里有主题属性（圆角、颜色），Service 的默认主题
     * 解析不出来会直接 inflate 失败。
     */
    private fun attachWindow() {
        if (root != null) return
        val themed = ContextThemeWrapper(this, R.style.Theme_AndroidShare_Window)
        val r = runCatching {
            LayoutInflater.from(themed).inflate(R.layout.activity_file_manager, null)
        }.getOrNull()
        if (r == null) {
            FileLog.w(TAG, "布局 inflate 失败，窗口起不来")
            stopSelf()
            return
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (10 * resources.displayMetrics.density).toInt()
            y = (40 * resources.displayMetrics.density).toInt()
        }
        runCatching { wm.addView(r, lp) }
            .onFailure {
                FileLog.w(TAG, "挂悬浮窗失败（多半是没有悬浮窗权限）：${it.message}")
                stopSelf()
                return
            }
        val p = FileManagerPanel(themed, this)
        p.open(r)
        root = r
        panel = p
        FileLog.i(TAG, "文件互传已挂到最上层（overlay，桌面/其它 App 之上）")
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /**
     * 收成一颗 48dp 的小球，样式是「两个文件夹中间放双向箭头」。
     *
     * 尺寸、颜色、拖动/点击手感全部照投屏窗那颗球（`MirrorService.showBubble`）：
     * 48dp 圆形、主色底、拖超过 12px 算拖、没拖就展开。
     */
    override fun minimizeToBall() {
        hideMainWindow()
        showBall()
    }

    private fun hideMainWindow() {
        root?.let { r -> runCatching { wm.removeView(r) } }
    }

    private fun showBall() {
        if (ball != null) return
        val d = resources.displayMetrics.density
        val metrics = resources.displayMetrics
        val size = (48 * d).toInt()

        val holder = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF2E6BE6.toInt())
            }
        }
        holder.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_fm_transfer)
                contentDescription = "展开文件互传"
                scaleType = ImageView.ScaleType.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ).apply {
                    setMargins(
                        (11 * d).toInt(),
                        (11 * d).toInt(),
                        (11 * d).toInt(),
                        (11 * d).toInt(),
                    )
                }
            },
        )

        val lp = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = metrics.widthPixels - size - (16 * d).toInt()
            y = metrics.heightPixels - size - (96 * d).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        holder.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (Math.abs(dx) > 12 || Math.abs(dy) > 12) moved = true
                    lp.x = startX + dx.toInt()
                    lp.y = startY + dy.toInt()
                    runCatching { wm.updateViewLayout(holder, lp) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) expandFromBall()
                    true
                }

                else -> false
            }
        }

        runCatching { wm.addView(holder, lp) }.onSuccess { ball = holder }
        FileLog.i(TAG, "文件互传 已收成小球 ${size}px")
    }

    private fun hideBall() {
        val b = ball ?: return
        ball = null
        runCatching { wm.removeView(b) }
    }

    /** 点小球：把主窗口挂回去，尺寸沿用最小化前那一份。 */
    private fun expandFromBall() {
        hideBall()
        val r = root
        val p = panel
        if (r == null || p == null) {
            stopSelf()
            return
        }
        if (r.parent == null) {
            runCatching { wm.addView(r, p.currentParams()) }
                .onFailure { FileLog.w(TAG, "展开窗口失败：${it.message}") }
        }
        p.expandFromBall()
        p.refreshVisible()
    }

    // ---------------------------------------------------------------- Host

    override fun closeWindow() {
        hideBall()
        root?.let { r -> runCatching { wm.removeView(r) } }
        root = null
        FileLog.i(TAG, "文件互传 已关闭")
        stopSelf()
    }

    override fun requestAllFiles() {
        // 运行时权限只能由 Activity 拉起，交回入口壳
        runCatching { FileManagerActivity.start(this) }
            .onFailure { FileLog.w(TAG, "拉起权限页失败：${it.message}") }
    }

    // ---------------------------------------------------------------- 前台

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL,
                        "文件互传",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { setShowBadge(false) },
                )
            }
        }
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("文件互传")
            .setContentText("平板 ⇄ 手机，窗口在桌面上也能用")
            .setOngoing(true)
            .setSilent(true)
            .build()
        runCatching { startForeground(NOTIF_ID, n) }
            .onFailure { FileLog.w(TAG, "前台通知失败：${it.message}") }
    }

    companion object {
        private const val TAG = "AndroidShareFiles"
        private const val CHANNEL = "androidshare_files"
        private const val NOTIF_ID = 7302

        /** 服务是否已经在跑（入口用来决定"新开"还是"展开"）。 */
        @Volatile
        var running = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, FileManagerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }
    }
}
