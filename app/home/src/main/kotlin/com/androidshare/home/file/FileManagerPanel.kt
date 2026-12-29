package com.androidshare.home.file

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.util.Log
import com.androidshare.home.FileLog
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.androidshare.R
import com.androidshare.share.AppState
import com.androidshare.share.FileMsg
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文件互传：左栏是平板本机，右栏是手机。
 *
 * 形态照 x-plore：两栏各是一个目录视图，选中一侧的条目，点「复制 →」就搬到
 * 对面那一栏的当前目录里。区别是这里的"右"不是本机另一个卷，而是**另一台设备**：
 * 字节走 [FileClient]/[FileHost] 那条已经在跑的 CSHR 通道，不需要再连一次。
 *
 * 为什么窗口不做全屏：文件互传在平板上是"顺手搬个包"的动作，占满整屏会把
 * 底下正在看的资料全挡住。尺寸按屏幕的 90% × 80% 给，和投屏窗一个量级。
 *
 * 远端目录不做缓存：每次进目录都现问手机。缓存看着省一次往返，实际会带来
 * "手机上删了、平板还显示"这类鬼影，用户会当成 bug。
 */
class FileManagerPanel(val ctx: Context, private val host: Host) {

    /**
     * 宿主（[FileManagerService]）要替这套 UI 做的事。
     *
     * 这套界面原来直接长在 Activity 里，`finish()`、`window.*` 全是 Activity 的东西。
     * 用户要求它像投屏窗一样飘在桌面和其它 App 之上，而 Activity 一旦退到后台，
     * 它那块窗口就跟着没了 —— 只有 Service 用 WindowManager 挂的 view 才是真的浮在所有东西上面。
     * 所以把"关窗 / 改成小球 / 要不要焦点 / 申请权限"这四件事抽给宿主，
     * 业务代码（两栏目录、复制移动、面包屑）一行都不用动。
     */
    interface Host {
        /** 关掉整个窗口（用户点 × 或 ←）。 */
        fun closeWindow()

        /** 收成一颗 48dp 的小球（照投屏窗的最小化球）。 */
        fun minimizeToBall()

        /** 缺「所有文件访问」时引导一次（Activity 才能拉起权限页）。 */
        fun requestAllFiles()
    }

    /** 由宿主 inflate 后交进来，挂进 WindowManager 的根视图。 */
    lateinit var root: View

    private val resources get() = ctx.resources

    private fun getString(id: Int): String = ctx.getString(id)

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** 后台线程（列目录、传文件）回到主线程。 */
    private fun post(f: () -> Unit) {
        main.post(f)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : View> findViewById(id: Int): T = root.findViewById(id) as T

    /**
     * 悬浮窗里的对话框。
     *
     * Service 里没有 Activity token，`AlertDialog.show()` 会直接抛
     * BadTokenException（"token null is not for an application"）。
     * 必须把它的窗口类型换成 overlay，并且**弹框期间临时把焦点要回来**，
     * 不然输入框收不到键盘、按钮也点不动。
     */
    private fun dialog(): AlertDialog.Builder = object : AlertDialog.Builder(ctx) {
        override fun show(): AlertDialog {
            val dlg = super.show()
            runCatching {
                dlg.window?.setType(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        android.view.WindowManager.LayoutParams.TYPE_PHONE
                    },
                )
            }.onFailure { FileLog.w(TAG, "设对话框窗口类型失败：${it.message}") }
            win.focusable(true)
            dlg.setOnDismissListener { win.focusable(false) }
            return dlg
        }
    }

    /** 决定窗口往哪一层挂：悬浮窗要有 SYSTEM_ALERT_WINDOW，投屏窗用的是同一套。 */
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            android.view.WindowManager.LayoutParams.TYPE_PHONE
        }

    /** 正在用的窗口包装。 */
    private lateinit var win: Win

    /**
     * 把 Activity 的 `window` 换成一层薄包装。
     *
     * 这套 UI 原来写满了 `window.attributes = …` / `window.setLayout(…)`，全都是
     * "Activity 窗口"的 API；搬进 WindowManager 之后对应的是 `updateViewLayout`。
     * 与其把 500 多行里的一半逐处重写，不如保留这几个成员名、把实现换成
     * updateViewLayout —— 业务代码一行不动，窗口坐标也仍然按屏幕算。
     */
    private inner class Win(private val rootView: View) {
        private val wm = ctx.getSystemService(android.view.WindowManager::class.java)

        var lp = android.view.WindowManager.LayoutParams(
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            // 非模态 + 不抢焦点：点窗外要能操作桌面或别的 App（和投屏窗同一套）
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        private fun push() {
            runCatching { wm.updateViewLayout(rootView, lp) }
                .onFailure { FileLog.w(TAG, "更新窗口失败：${it.message}") }
        }

        var attributes: android.view.WindowManager.LayoutParams
            get() = lp
            set(v) {
                lp = v
                push()
            }

        fun setLayout(w: Int, h: Int) {
            lp.width = w
            lp.height = h
            push()
        }

        fun setGravity(g: Int) {
            lp.gravity = g
            push()
        }

        /** 焦点切换：打字时给回焦点，平时收掉，保证窗外能点。 */
        fun focusable(on: Boolean) {
            lp.flags = if (on) {
                lp.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            } else {
                lp.flags or android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            }
            push()
        }

        val decorView: View get() = rootView
    }

    /**
     * 一栏里的一个条目。本机与远端共用这一个结构：
     * 两栏的动作（选中、复制、删除、进入）是完全一样的三段代码，
     * 分成两个模型只会让每一处都要写两遍 if。
     */
    private data class Item(
        val name: String,
        val dir: Boolean,
        val size: Long,
        val mtime: Long,
        val path: String,
        val remote: Boolean,
    )

    /** 一栏的状态。 */
    private inner class Pane(
        val list: ListView,
        val title: TextView,
        /** 面包屑容器：按当前路径动态生成"胶囊分段"，点哪段就跳到哪层。 */
        val crumb: LinearLayout,
        /** 面包屑外面那层横向滚动壳：收窄时要整条藏掉，只留竖排地址。 */
        val crumbBox: View,
        /** 整栏容器：切换活动栏时改它的 weight 来放大/收窄。 */
        val container: View,
        /** 收窄后显示的那条 90° 竖排地址。 */
        val summary: TextView,
        /** 竖排地址的容器（要拿它的高度给文字定长，否则旋转后的字会被截成一小段）。 */
        val summaryBox: View,
        val remote: Boolean,
    ) {
        /** 停在"位置"列表（只出现在首屏）。 */
        var atRoots = false

        /** 当前目录的绝对路径；null 表示还没进目录。 */
        var dir: String? = null

        /**
         * 还没进目录时，面包屑位置显示的一句话（"位置"/"正在处理…"/"未连接手机"）。
         * 原来这个位置是一个纯文本 TextView，现在面包屑要能点，就改成由它来供文案。
         */
        var note: String = ""

        var label = ""
        var items: List<Item> = emptyList()
        var selected: Item? = null

        /** 竞态代次：连点两次不同目录时，晚回来的旧结果不许覆盖新的。 */
        var gen = 0
    }

    private lateinit var left: Pane
    private lateinit var right: Pane
    private lateinit var status: TextView

    /** 窗口正中那块传输浮层：写着"正在复制 xxx" + 一条横向进度 + 百分比。 */
    private lateinit var txPanel: View
    private lateinit var txTitle: TextView
    private lateinit var txBar: android.widget.ProgressBar
    private lateinit var txText: TextView

    /** 卡片本体（根 FrameLayout 里那层 LinearLayout）：围栏时按原位摆回去。 */
    private lateinit var card: View

    /** 围栏前的窗口坐标：解锁时原样还回去。 */
    private var fenceX = 0
    private var fenceY = 0

    /** 顶部按钮作用在哪一栏。 */
    private var active: Pane? = null

    private val adapterLeft by lazy { entryAdapter(left) }
    private val adapterRight by lazy { entryAdapter(right) }

    /** 正在传的东西：非空时界面上的动作按钮全部忽略，避免同一份文件被搬两次。 */
    @Volatile
    private var busy = false

    /** 传输浮层的代次：收尾的延迟任务只对"自己那一趟"生效，避免把新一趟的卡片/锁误撤。 */
    private var txToken = 0

    /** 根目录请求正在飞。onCreate 刚发一次、onResume 又发一次 → 手机上看到两条 ROOTS。 */
    @Volatile
    private var rootsLoading = false

    /** 中缝那条操作条里的按钮，按 tag 存起来，切换焦点时要改搬运按钮的箭头方向。 */
    private val midButtons = HashMap<String, TextView>()

    /** 窗口固定尺寸（像素）：拖动时每次都要原样写回，否则会被重新量成内容大小。 */
    private var winW = 0
    private var winH = 0

    /** 由宿主把根视图交进来之后调用一次，等价于原来的 onCreate。 */
    fun open(rootView: View) {
        root = rootView
        win = Win(rootView)
        applyWindowSize()
        setupDrag()

        status = findViewById(R.id.tv_status)
        txPanel = findViewById(R.id.tx_panel)
        card = findViewById(R.id.fm_card)
        txTitle = findViewById(R.id.tx_title)
        txBar = findViewById(R.id.tx_bar)
        txText = findViewById(R.id.tx_text)
        txPanel.visibility = View.GONE
        left = Pane(
            findViewById(R.id.left_list),
            findViewById(R.id.left_title),
            findViewById(R.id.left_crumb),
            findViewById(R.id.left_crumb_box),
            findViewById(R.id.left_pane),
            findViewById(R.id.left_note),
            findViewById(R.id.left_note_box),
            remote = false,
        )
        right = Pane(
            findViewById(R.id.right_list),
            findViewById(R.id.right_title),
            findViewById(R.id.right_crumb),
            findViewById(R.id.right_crumb_box),
            findViewById(R.id.right_pane),
            findViewById(R.id.right_note),
            findViewById(R.id.right_note_box),
            remote = true,
        )
        left.title.text = getString(R.string.fm_local)
        right.title.text = getString(R.string.fm_remote)

        left.list.adapter = adapterLeft
        right.list.adapter = adapterRight
        bindPane(left)
        bindPane(right)
        buildOps()
        setActive(right)

        findViewById<View>(R.id.btn_close).setOnClickListener { closeWindow() }
        findViewById<View>(R.id.btn_back).setOnClickListener { closeWindow() }
        findViewById<View>(R.id.btn_min).setOnClickListener { minimizeNow() }

        showLocalRoots()
        showRemoteRoots()
        showStatus(null)

        // 中缝两条隔离线：确认真的画出来了（宽 0 或不可见都说明布局没生效）
        findViewById<View>(R.id.mid_div_left).post {
            listOf(R.id.mid_div_left, R.id.mid_div_right).forEach { id ->
                val v = findViewById<View>(id)
                FileLog.i(TAG, "中缝线 ${if (id == R.id.mid_div_left) "左" else "右"} w=${v.width} h=${v.height} vis=${v.visibility}")
            }
        }

        if (!hasAllFiles()) promptPermission()
    }

    /**
     * 复用同一个实例再打开时（点首页卡片第二次），把窗口摆回默认尺寸与位置。
     *
     * 不然会沿用上次拖动 / 上次最小化留下的 x/y 和高度，出现"标题被状态栏压住"
     * 或者"还是最小化的样子"。
     */
    fun reopen() {
        if (minimized) toggleMinimize()
        applyWindowSize()
    }

    /**
     * 浮动窗尺寸与位置：**和投屏悬浮窗同一套算法**。
     *
     * 投屏窗（`MirrorService.panelDims`）的口径是：标题 32dp + 底栏 38dp + 2dp 边，
     * 画面高度吃满「屏幕高 - 状态栏 - 导航栏 - 6dp」，宽度按画面比例折算。
     * 文件互传没有画面比例，就用双栏需要的 0.58 当成"画面比例"，于是：
     *   winH = 可用高 - 6dp                （与投屏窗同高）
     *   winW = winH × 0.58 + 4dp           （同一条等比缩放规则，转屏自己跟着变）
     * 这样两块窗高度一致、转屏同时缩放，视觉上就是"一样大小、一样缩放"。
     */
    private fun applyWindowSize() {
        val dm = resources.displayMetrics
        val d = dm.density
        val titleH = (32 * d).toInt()
        val bottomH = (38 * d).toInt()
        val pad = (2 * d).toInt()
        val statusH = sysDimen("status_bar_height")
        val navH = sysDimen("navigation_bar_height")
        val usableH = (dm.heightPixels - statusH - navH).coerceAtLeast(dm.heightPixels / 2)

        val bodyH = (usableH - titleH - bottomH - (6 * d).toInt()).coerceAtLeast((240 * d).toInt())
        // 尺寸口径直接照投屏浮窗：投屏窗是"手机竖屏画面按可用高铺满"，
        // bodyH 占满可用高，宽 = bodyH × 手机画面宽高比（1216/2688 ≈ 0.4524）。
        // 用户的要求是"窗口大小跟投屏一样、缩放也一样"，所以这里不再自己定 0.58，
        // 也不再把高度往 2×(状态栏+8dp) 里夹——那会把窗做得比投屏矮一截。
        winH = titleH + bodyH + bottomH
        winW = (((winH - titleH - bottomH) * 0.4524f).toInt() + pad * 2)
            .coerceAtMost((dm.widthPixels - pad * 2).coerceAtLeast((120 * d).toInt()))
        runCatching {
            win.setLayout(winW, winH)
            // 用 TOP 而不是 CENTER_VERTICAL：窗口高度是"可用高 - 13px"，占屏 93%，
            // 一旦居中，顶边正好落在状态栏里（(1840-1709)/2 = 65 < 状态栏 70），
            // 标题行整条被状态栏压掉 —— h2~h6 一直是这个现象。
            // 改成从状态栏下沿开始摆，位置算得出来、也不会被裁。
            win.setGravity(Gravity.START or Gravity.TOP)
            win.attributes = win.attributes.apply {
                width = winW
                height = winH
                x = (10 * d).toInt()
                y = statusH + (6 * d).toInt()
            }
            // 第一遍 setLayout 常常被"内容 MATCH_PARENT"顶回去（实测 1709 会被渲染成 2088，
            // 比屏幕还高、标题被状态栏吃掉）。内容根也钉成固定高度，attach 完再补一次尺寸。
            (win.decorView.findViewById<View>(android.R.id.content)?.layoutParams)?.let { lp ->
                lp.width = winW
                lp.height = winH
                win.decorView.findViewById<View>(android.R.id.content).layoutParams = lp
            }
            win.decorView.post {
                runCatching { win.setLayout(winW, winH) }
                FileLog.i(
                    TAG,
                    "窗口实测 attr=${win.attributes.width}×${win.attributes.height} " +
                        "decor=${win.decorView.width}×${win.decorView.height} " +
                        "content=${win.decorView.findViewById<View>(android.R.id.content)?.height}",
                )
            }
        }.onFailure { FileLog.w(TAG, "设置窗口尺寸失败：${it.message}") }
        FileLog.i(TAG, "窗口尺寸 ${winW}×${winH}（可用 ${dm.widthPixels}×${usableH}，density=$d）")
    }

    /** 系统栏高度，取不到就当 0（和投屏窗的取法一致）。 */
    private fun sysDimen(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 最小化：收成一颗 48dp 的小球（跟投屏窗的最小化球一样大）。
     *
     * 原来这里是"只留标题条"，但那个形态在桌面上只是一条横条，用户要求做成
     * 一个真正的图标：两个文件夹中间放双向箭头。球由宿主画（它管窗口），
     * 这里只负责通知。
     */
    private var minimized = false

    /**
     * 关窗。搬运进行中不让关 —— 关掉窗口会把承载它的前台 Service 一起带走，
     * 传输线程活着但界面没了，用户看到的就是"传一半突然什么都没了"。
     */
    private fun closeWindow() {
        if (busy) {
            toast("正在传输，等这一趟完成（或超时）再关")
            return
        }
        host.closeWindow()
    }

    /** 最小化。同样在搬运中拒绝：收成小球后两栏的进度卡片就没地方显示了。 */
    private fun minimizeNow() {
        if (busy) {
            toast("正在传输，等这一趟完成（或超时）再最小化")
            return
        }
        toggleMinimize()
    }

    private fun toggleMinimize() {
        if (!minimized) {
            minimized = true
            host.minimizeToBall()
            FileLog.i(TAG, "文件互传 收成小球")
            return
        }
        minimized = false
        val body = findViewById<View>(R.id.fm_body)
        body.visibility = View.VISIBLE
        val d = resources.displayMetrics.density
        val a = win.attributes
        a.width = winW
        a.height = winH
        a.y = a.y.coerceIn(0, (resources.displayMetrics.heightPixels - a.height).coerceAtLeast(0))
        win.attributes = a
        findViewById<View>(R.id.btn_min)?.let { btn ->
            (btn as TextView).text = "—"
        }
        FileLog.i(TAG, "文件互传 从球展开 高度=${a.height}")
    }

    /**
     * 拖动窗口：按住标题行就能把小窗挪到任意位置。
     *
     * 用 `win.attributes.x/y` 而不是给根布局做 `setTranslation`——后者只是把内容
     * 在窗口里平移，窗口本身的触摸区域没动，挪出去的部分既看不见也点不到。
     * `rawX/rawY` 是屏幕坐标，重力 `START|CENTER_VERTICAL` 下的 x/y 正好也是屏幕偏移，
     * 两者相加就是新位置，不必自己去算 gravity 的基准点。
     *
     * 每次 setAttributes 都把 width/height 显式写回去：WindowManager 拿到一份新的
     * LayoutParams 时若宽高是 `MATCH_PARENT`，会按内容重新量一次，实测窗会从
     * 1766×1140 缩成 945×570——拖一下窗口就变小，看起来像 bug。
     */
    private fun setupDrag() {
        val handle = findViewById<View>(R.id.fm_header) ?: return
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 传输中窗口是铺满全屏的围栏，这时挪窗会把卡片位置也算歪，直接吃掉
                    if (busy) return@setOnTouchListener true
                    downX = e.rawX
                    downY = e.rawY
                    startX = win.attributes.x
                    startY = win.attributes.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dm = resources.displayMetrics
                    // 按"当前"高度算可动范围：最小化后窗口只有一条，不能还按展开高度压边
                    val curH = if (minimized) win.attributes.height else winH
                    val a = win.attributes
                    a.width = winW
                    a.height = curH
                    a.x = (startX + (e.rawX - downX).toInt()).coerceIn(0, (dm.widthPixels - winW).coerceAtLeast(0))
                    // gravity=TOP：y 就是窗口顶边，范围 [0, 屏高-窗高]
                    a.y = (startY + (e.rawY - downY).toInt()).coerceIn(0, (dm.heightPixels - curH).coerceAtLeast(0))
                    win.attributes = a
                    true
                }

                else -> false
            }
        }
    }

    /**
     * 切"活动栏"：活动那栏展开（列表 + 竖排操作条），另一栏收窄成一行摘要。
     *
     * 这是照用户给的两张大样图（浏览平板缩手机栏 / 浏览手机缩平板栏）做的：
     * 两块等宽时每栏只有半个窗口，长文件名和面包屑都被挤成省略号；一宽一窄之后
     * 正在看的那一栏才有 x-plore 那种舒展感，另一栏留一行"手机：/storage"提示即可。
     *
     * 权重取 1.70 : 0.34（约 83% : 17%）。再窄的话面包屑连 `/ storage` 两个胶囊都放不下。
     */
    private fun setActive(p: Pane) {
        active = p
        applyPane(left, expanded = p === left)
        applyPane(right, expanded = p === right)
        updateArrow()
        showStatus(p)
    }

    /**
     * 中缝那两颗搬运按钮的箭头要指向"对面那一栏"。
     *
     * 焦点在左（平板）时是 "复制 →"（去右边手机），焦点在右时就是 "← 复制"。
     * 固定写死 "复制 →" 的话，从手机往平板搬的时候箭头是反的，容易搬错方向。
     */
    private fun updateArrow() {
        val toRight = active !== right
        midButtons["copy"]?.text = getString(if (toRight) R.string.fm_copy else R.string.fm_copy_left)
        midButtons["move"]?.text = getString(if (toRight) R.string.fm_move else R.string.fm_move_left)
    }

    private fun applyPane(p: Pane, expanded: Boolean) {
        runCatching {
            val lp = p.container.layoutParams as LinearLayout.LayoutParams
            lp.weight = if (expanded) 1.70f else 0.34f
            p.container.layoutParams = lp
            p.list.visibility = if (expanded) View.VISIBLE else View.GONE
            // 收窄时面包屑整条让位：栏只剩几十 dp 宽，还挂着 `/ storage emulated 0`
            // 会挤成三行碎字，不如只留一条竖排的完整地址。
            p.crumbBox.visibility = if (expanded) View.VISIBLE else View.GONE
            p.summaryBox.visibility = if (expanded) View.GONE else View.VISIBLE
            if (expanded) {
                p.summary.rotation = 0f
                p.summary.text = ""
                p.title.text = if (p.remote) getString(R.string.fm_remote) else getString(R.string.fm_local)
            } else {
                // 收窄后栏宽只有几十 dp，"平板 · 本机"会被截成"平板…"，改成单字标签
                p.title.text = if (p.remote) "手机" else "平板"
                p.summary.text = summaryText(p)
                layOutVertical(p)
            }
            // 实测栏宽：overlay 窗口里的 LinearLayout 权重出过"设了不生效"的情况，
            // 只有把 weight 与量出来的宽度一起打出来才能判断是没设上还是没重排。
            p.container.post {
                val w = (p.container.layoutParams as? LinearLayout.LayoutParams)?.weight
                FileLog.i(
                    TAG,
                    "栏宽 ${if (p.remote) "手机" else "平板"} w=${p.container.width} weight=$w root=${root.width}",
                )
            }
        }.onFailure { FileLog.w(TAG, "切换栏宽失败：${it.message}") }
    }

    /**
     * 把收窄栏的地址转成 90° 竖排（照大样图那一列竖着的字）。
     *
     * 关键是**先把文字的测量宽度撑到整个栏高**再旋转：rotation 只转绘制、不改测量，
     * 若宽度还是栏宽（几十 dp），长路径会被提前 ellipsize 成一小截，转过来只有几个字。
     * 所以等容器量完高度，把 TextView 宽度设成「栏高 - 余量」，单行显示，再转 90°。
     */
    private fun layOutVertical(p: Pane) {
        p.summary.rotation = 0f
        p.summaryBox.post {
            val h = p.summaryBox.height
            if (h <= 0) return@post
            val avail = (h - dp(18)).coerceAtLeast(dp(40))
            (p.summary.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = avail
                lp.height = FrameLayout.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.CENTER
                p.summary.layoutParams = lp
            }
            p.summary.maxLines = 1
            p.summary.rotation = 90f
        }
    }

    /**
     * 收起那条竖排地址写什么。
     *
     * 这栏的标题已经写着"平板 / 手机"，文字里就不再重复，整条留给路径 ——
     * 栏高一千多像素，去掉前缀能多显示四五个字符，正好把 `/storage/emulated/0`
     * 完整放进去。根层就报卷名 + 路径。
     */
    private fun summaryText(p: Pane): String {
        val dir = p.dir
        if (!dir.isNullOrBlank()) return dir
        val vol = p.items.firstOrNull()
        if (vol != null) return "${vol.name}（${vol.path}）"
        return p.note
    }

    // ------------------------------------------------------------ 栏位绑定

    private fun bindPane(p: Pane) {
        // 收起来的那栏只剩一行摘要、没有列表可点。点整栏任意位置就把它放大，
        // 否则焦点切得过去、切不回来（列表 GONE 时没有任何可点的条目）。
        p.container.setOnClickListener { setActive(p) }
        p.summary.setOnClickListener { setActive(p) }
        p.summaryBox.setOnClickListener { setActive(p) }
        p.title.setOnClickListener { setActive(p) }

        p.list.setOnItemClickListener { _, _, position, _ ->
            if (busy) {
                toast("正在传输，先等这一趟完成（或超时）")
                return@setOnItemClickListener
            }
            setActive(p)
            val it0 = p.items.getOrNull(position) ?: return@setOnItemClickListener
            if (it0.dir) {
                open(p, it0.path)
            } else {
                p.selected = it0
                adapterFor(p).notifyDataSetChanged()
                showStatus(p)
            }
        }
        p.list.setOnItemLongClickListener { _, _, position, _ ->
            if (busy) {
                toast("正在传输，先等这一趟完成（或超时）")
                return@setOnItemLongClickListener true
            }
            setActive(p)
            val it0 = p.items.getOrNull(position) ?: return@setOnItemLongClickListener true
            p.selected = it0
            adapterFor(p).notifyDataSetChanged()
            showStatus(p)
            itemMenu(p, it0)
            true
        }
        p.list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, state: Int) {
                if (state == android.widget.AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                    setActive(p)
                }
            }

            override fun onScroll(v: android.widget.AbsListView?, f: Int, g: Int, h: Int) {}
        })
    }

    private fun adapterFor(p: Pane): BaseAdapter = if (p === left) adapterLeft else adapterRight

    private fun entryAdapter(p: Pane) = object : BaseAdapter() {
        override fun getCount() = p.items.size
        override fun getItem(position: Int) = p.items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val it0 = p.items[position]
            val selected = p.selected?.path == it0.path && p.selected?.remote == it0.remote
            return rowView(it0, it0.name, convertView, selected)
        }
    }

    // ------------------------------------------------------------ 载入

    /** 左栏首屏：本机的卷（内部存储 / SD 卡 / U 盘）。 */
    private fun showLocalRoots() {
        left.atRoots = true
        left.dir = null
        left.selected = null
        left.gen++
        val vols = volumes()
        left.items = vols.map { Item(it.label, true, 0, 0, it.dir.absolutePath, remote = false) }
        left.note = getString(R.string.fm_positions)
        renderCrumb(left)
        adapterFor(left).notifyDataSetChanged()
        if (active !== left) applyPane(left, expanded = false)
    }

    /** 右栏首屏：手机报上来的卷。手机没连上就只留一行说明，不留假条目。 */
    private fun showRemoteRoots() {
        right.atRoots = true
        right.dir = null
        right.selected = null
        right.gen++
        val gen = right.gen
        right.items = emptyList()
        right.note = getString(R.string.fm_working)
        renderCrumb(right)
        adapterFor(right).notifyDataSetChanged()
        if (active !== right) applyPane(right, expanded = false)
        rootsLoading = true

        Thread {
            val roots = runCatching { FileClient.roots() }.getOrNull()
            rootsLoading = false
            FileLog.i(TAG, "远端根：" + (roots?.joinToString { "${it.label}=${it.path}" } ?: "null"))
            post {
                if (right.gen != gen) return@post
                if (roots.isNullOrEmpty()) {
                    right.note = getString(R.string.fm_remote_off)
                    right.items = emptyList()
                    renderCrumb(right)
                    adapterFor(right).notifyDataSetChanged()
                    showStatus(null)
                } else {
                    remoteRoots = roots.map { it.path }
                    right.items = roots.map { Item(it.label, true, 0, 0, it.path, remote = true) }
                    right.note = getString(R.string.fm_positions)
                    renderCrumb(right)
                    adapterFor(right).notifyDataSetChanged()
                    showStatus(null)
                }
                if (active !== right) applyPane(right, expanded = false)
            }
        }.start()
    }

    /** 进目录。远端要过一次网络，必须放后台；代次防陈旧回填。 */
    private fun open(p: Pane, path: String) {
        // 搬运进行中锁住导航：不许切目录、不许刷新到别处，等这一趟完成（或断开超时）再说。
        // 传输线程结束后自己会调这里刷新一次，那时 busy 已经放开。
        if (busy) {
            FileLog.i(TAG, "搬运中忽略导航 → $path")
            toast("正在传输，先等这一趟完成（或超时）")
            return
        }
        p.atRoots = false
        p.dir = path
        p.selected = null
        p.gen++
        val gen = p.gen
        p.items = emptyList()
        adapterFor(p).notifyDataSetChanged()
        renderCrumb(p)

        Thread {
            val loaded: List<Item>? = if (p.remote) {
                val r = runCatching { FileClient.list(path) }.getOrNull()
                if (r == null) FileLog.w(TAG, "远端列表失败：$path") else FileLog.i(TAG, "远端列表 $path → 规范 ${r.first}，${r.second.size} 条")
                r?.let { (normalized, entries) ->
                    if (normalized != path) p.dir = normalized
                    entries.map {
                        Item(it.name, it.dir, it.size, it.mtime, join(normalized, it.name), remote = true)
                    }
                }
            } else {
                runCatching {
                    File(path).listFiles()?.toList().orEmpty()
                        .sortedWith(
                            compareByDescending<File> { it.isDirectory }
                                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
                        )
                        .map { Item(it.name, it.isDirectory, it.length(), it.lastModified(), it.absolutePath, remote = false) }
                }.getOrNull()
            }

            post {
                if (p.gen != gen) return@post
                if (loaded == null) {
                    p.note = if (p.remote) getString(R.string.fm_remote_off) else getString(R.string.fm_no_perm)
                    renderCrumb(p)
                    toast(if (p.remote) "读不到手机目录：链路没起来或没有存储权限" else getString(R.string.fm_no_perm))
                    showStatus(p)
                    return@post
                }
                p.items = loaded
                // 面包屑按真实的绝对路径生成，不再单独拼一行 "/sdcard/…" 文本：
                // 分段之后点任意一层都能跳回去，比一行文本好用。
                renderCrumb(p)
                adapterFor(p).notifyDataSetChanged()
                if (loaded.isEmpty()) toast(getString(R.string.fm_empty))
                // 这一栏要是收着的，摘要里的路径得跟着换（否则收起来那条永远停在旧路径）
                if (active !== p) applyPane(p, expanded = false)
                showStatus(p)
            }
        }.start()
    }

    private fun join(dir: String, name: String): String =
        if (dir.endsWith("/")) dir + name else "$dir/$name"

    /** 手机侧的根路径缓存：进到目录里之后还要判断"到顶了没有"，那时右栏 items 已是子项。 */
    private var remoteRoots: List<String> = emptyList()

    private fun rootOfPath(remote: Boolean, path: String): String? =
        (if (remote) remoteRoots else localRootPaths())
            .filter { path == it || path.startsWith("$it/") }
            .maxByOrNull { it.length }

    private fun relOf(p: Pane, path: String): String {
        val root = rootOfPath(p.remote, path) ?: return path
        return path.removePrefix(root).trimStart('/')
    }

    /**
     * 重载当前放大的那栏。
     *
     * 外面刚拷进来 / 刚删掉的文件不会自己冒出来，必须重列一次 —— 以前点面包屑
     * 当前层是不可点的，等于没有刷新入口，外部改动永远看不到。
     */
    private fun refreshActive() {
        if (busy) {
            toast("正在传输，先等这一趟完成（或超时）")
            return
        }
        // 两栏一起重载：只刷"放大的那栏"时，收窄那栏停在"未连接手机"就点不动了，
        // 看着像刷新按钮坏了（01:52 实测：右栏没拉上根，点刷新毫无反应）。
        FileLog.i(TAG, "刷新两栏")
        if (left.dir.isNullOrBlank()) showLocalRoots() else open(left, left.dir!!)
        if (right.dir.isNullOrBlank()) showRemoteRoots() else open(right, right.dir!!)
    }

    private fun goUp() {
        val p = active ?: right
        FileLog.i(TAG, "上级 active=${if (p === left) "平板" else "手机"} atRoots=${p.atRoots} dir=${p.dir}")
        if (p.atRoots) {
            toast("已经在位置列表")
            return
        }
        val cur = p.dir ?: return
        if (rootOfPath(p.remote, cur) == cur) {
            if (p === left) showLocalRoots() else showRemoteRoots()
            return
        }
        val parent = cur.trimEnd('/').substringBeforeLast('/', "")
        if (parent.isEmpty()) {
            if (p === left) showLocalRoots() else showRemoteRoots()
        } else {
            open(p, parent)
        }
    }

    fun back() {
        val p = active ?: right
        if (!p.atRoots && p.dir != null) {
            goUp()
            return
        }
        closeWindow()
    }

    // ------------------------------------------------------------ 传输

    /**
     * 一次搬运的进度。
     *
     * [total] 是搬之前算出来的总字节：单文件直接取 size；本地目录本地遍历求和（很快）；
     * 手机上的目录要递归 list 一趟，给了 3 秒的预算，超时或算不出来就置 0 —— 那种情况下
     * 界面只显示"已传多少"，不显示百分比。宁可没有百分比，也不要卡在 0% 或先虚高到 100%。
     */
    private class Tx(val label: String, val total: Long) {
        var done = 0L
        var lastPercent = -1
        var lastAt = 0L
    }

    /**
     * 刷新进度到状态栏。
     *
     * 只按"整数百分比变化"刷新，且同一百分比 100ms 内不重复写 —— 64KB 一块的推送每秒能
     * 回几百次回调，不节流会把主线程刷爆。
     */
    private fun txTick(tx: Tx, done: Long) {
        val total = tx.total
        synchronized(tx) {
            tx.done = done
            val percent = if (total > 0) ((done.coerceAtMost(total) * 100) / total).toInt() else -1
            val now = System.currentTimeMillis()
            if (percent >= 0) {
                if (percent == tx.lastPercent) return
            } else if (now - tx.lastAt < 400) return
            if (percent < 100 && now - tx.lastAt < 100) return
            tx.lastPercent = percent
            tx.lastAt = now
            val short = if (percent >= 0) {
                "$percent%（${sizeText(done.coerceAtMost(total))} / ${sizeText(total)}）"
            } else {
                sizeText(done)
            }
            post {
                if (!busy) return@post
                status.text = "${tx.label} $short"
                txTitle.text = tx.label
                txText.text = short
                if (percent >= 0) txBar.progress = percent
            }
        }
    }

    /** 搬运开始：窗口正中弹出进度卡片，同时把窗外触摸锁住。 */
    private fun showTxPanel(label: String) {
        txToken++
        txTitle.text = label
        txText.text = "0%"
        txBar.progress = 0
        txPanel.visibility = View.VISIBLE
        fence(true)
    }

    /**
     * 传输中的"触摸围栏"：窗口临时铺满全屏，卡片按原位摆回去。
     *
     * 先试过摘掉 `FLAG_NOT_TOUCH_MODAL`，真机不成立 —— overlay 是 NOT_FOCUSABLE，
     * 摘了这个 flag 窗外点击照样漏给桌面（01:56 实测：传输中点窗外"设置"直接点开了投屏卡片）。
     * 铺满全屏之后，窗口内、卡片外那圈空白由这个窗口自己消费，事件到不了桌面和别的 App，
     * 这才是"没传完不许跳页"。解锁靠 [hideTxPanel] 里那次延迟调用，超时失败同样会走到。
     */
    private fun fence(on: Boolean) {
        if (!::win.isInitialized || !::card.isInitialized) return
        val a = win.attributes
        if (on) {
            fenceX = a.x
            fenceY = a.y
            a.width = android.view.WindowManager.LayoutParams.MATCH_PARENT
            a.height = android.view.WindowManager.LayoutParams.MATCH_PARENT
            a.x = 0
            a.y = 0
            win.attributes = a
            layoutCard(fenceX, fenceY, full = false)
            FileLog.i(TAG, "触摸围栏开：窗口全屏，卡片仍在 ($fenceX,$fenceY) ${winW}x$winH")
        } else {
            a.width = winW
            a.height = winH
            a.x = fenceX
            a.y = fenceY
            win.attributes = a
            layoutCard(0, 0, full = true)
            FileLog.i(TAG, "触摸围栏关：窗口 ${winW}x$winH 回到 ($fenceX,$fenceY)")
        }
    }

    private fun layoutCard(x: Int, y: Int, full: Boolean) {
        // 直接新建一份 LayoutParams：从 view 上取回旧的那份再改，真机上出现过
        // "改了 width 但卡片仍被拉成整屏"（01:59 实测），新建最稳。
        val lp = FrameLayout.LayoutParams(
            if (full) FrameLayout.LayoutParams.MATCH_PARENT else winW,
            if (full) FrameLayout.LayoutParams.MATCH_PARENT else winH,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = if (full) 0 else x
        lp.topMargin = if (full) 0 else y
        card.layoutParams = lp
        FileLog.i(TAG, "卡片重排 full=$full ${lp.width}x${lp.height} @(${lp.leftMargin},${lp.topMargin})")
    }

    /**
     * 搬运结束：成功就把进度拉满写"已完成"，失败写"失败：原因"，然后收起卡片、解锁窗外触摸。
     *
     * 收起留了一点延迟（成功 900ms、失败 1.6s），让用户能看到最后的"已完成"再回列表；
     * 失败时同时把状态栏也改成失败文案，这样即使卡片已经收起来，也知道这一趟为什么没成。
     */
    private fun hideTxPanel(ok: Boolean, reason: String? = null) {
        if (ok) {
            txBar.progress = 100
            txText.text = "已完成"
        } else {
            txText.text = "失败" + if (!reason.isNullOrBlank()) "：$reason" else "：对方没有响应或超时"
        }
        FileLog.i(TAG, "进度卡片收回 ok=$ok reason=$reason")
        val my = ++txToken
        txPanel.postDelayed({
            // 这期间又开了新的一趟：旧的收尾不能把新卡片关掉、更不能把刚上的锁解掉
            if (my == txToken) {
                txPanel.visibility = View.GONE
                if (::win.isInitialized) fence(false)
            }
        }, if (ok) 900L else 1600L)
    }

    /** 本地目录整棵的字节数。 */
    private fun localBytes(f: File): Long {
        if (!f.isDirectory) return f.length()
        var sum = 0L
        f.listFiles()?.forEach { sum += localBytes(it) }
        return sum
    }

    /**
     * 手机上某个目录整棵的字节数。每层一次 list 往返，所以带 [deadline]：
     * 目录特别深/条目特别多时直接放弃预估（返回 0），别让"开始复制"先卡十几秒。
     */
    private fun remoteBytes(path: String, deadline: Long, depth: Int = 0): Long {
        if (depth > 10 || System.currentTimeMillis() > deadline) return 0
        val listed = runCatching { FileClient.list(path, 3000) }.getOrNull() ?: return 0
        var sum = 0L
        listed.second.forEach { e ->
            sum += if (e.dir) remoteBytes(join(listed.first, e.name), deadline, depth + 1) else e.size
        }
        return sum
    }

    /**
     * 把 [active] 里选中的东西搬到另一栏的当前目录。
     *
     * 四种组合：
     *  - 本机 → 手机：递归上传（先建目录再逐个子项推）
     *  - 手机 → 本机：递归下载
     *  - 本机 → 本机：本地复制
     *  - 手机 → 手机：只支持"移动"（同机改名），复制不缓存中转，避免平板成为瓶颈
     */
    private fun transfer(move: Boolean) {
        if (busy) {
            toast(getString(R.string.fm_working))
            return
        }
        val from = active ?: right
        val src = from.selected
        if (src == null) {
            toast("先在${if (from === left) "左" else "右"}栏选中一个文件或文件夹")
            return
        }
        val to = if (from === left) right else left
        // 对面还停在"位置"这一层（没进具体目录）时，直接落到它的第一个卷里，
        // 而不是甩一句"另一栏还没进入具体目录"让人先去点一下 —— 那一栏往往还是收着的，点不到。
        val destDir = to.dir ?: to.items.firstOrNull()?.path
        if (destDir == null) {
            toast("另一栏还没有可用的目录")
            return
        }
        FileLog.i(TAG, "搬运 ${if (move) "移动" else "复制"} 源=${src.path} remote=${src.remote} → 目标栏=${if (to === left) "平板" else "手机"} dir=$destDir")
        busy = true

        // 先算总字节：进度条（这里其实是状态栏里的百分比）要靠它才有意义
        val total = when {
            src.remote && src.dir -> remoteBytes(src.path, System.currentTimeMillis() + 3000)
            src.remote -> src.size
            src.dir -> localBytes(File(src.path))
            else -> src.size
        }
        val label = if (move) "正在移动 ${src.name}" else "正在复制 ${src.name}"
        val tx = Tx(label, total)
        // 窗口正中弹出进度卡片，同时锁住窗外触摸：这一趟没结束前别想跳到别的页面
        showTxPanel(label)
        txTick(tx, 0L)

        Thread {
            val ok = runCatching { doTransfer(src, to, destDir, move, tx) }.getOrElse {
                FileLog.w(TAG, "传输失败", it)
                false
            }
            post {
                busy = false
                FileLog.i(TAG, "搬运${if (ok) "完成" else "失败"} ${src.name} 已传=${tx.done} 总=${tx.total}")
                if (ok) {
                    hideTxPanel(true)
                    // 只有真的传完才回读两栏、跳到目标目录——没传完就刷新，
                    // 会让人以为已经过去了，而且原来的选中状态和目录位置全丢
                    from.selected = null
                    from.dir?.let { open(from, it) }
                    open(to, destDir)
                    showStatus(from, "已完成：${src.name}")
                    status.postDelayed({ if (!busy) showStatus(null) }, 3000)
                    toast("已完成：${src.name}")
                } else {
                    // 失败 / 超时：原地不动，保留选中与目录，状态栏写清传到了多少，方便直接重试
                    val got = sizeText(tx.done)
                    val all = if (tx.total > 0) sizeText(tx.total) else "未知"
                    hideTxPanel(false, if (tx.done > 0) "只到 $got / $all，链路断开或超时" else "对方没有响应")
                    showStatus(from, "未完成：${src.name} $got / $all，可再点一次重试")
                    status.postDelayed({ if (!busy) showStatus(null) }, 8000)
                    toast("未完成：${src.name}（$got / $all）")
                }
            }
        }.start()
    }

    private fun doTransfer(src: Item, to: Pane, destDir: String, move: Boolean, tx: Tx): Boolean {
        val destName = uniqueName(to, destDir, src.name)
        val destPath = join(destDir, destName)
        return when {
            !src.remote && !to.remote -> {
                val s = File(src.path)
                val d = File(destPath)
                val copied = if (s.isDirectory) copyTree(s, d, tx) else copyFile(s, d, tx)
                if (copied && move) deleteTree(s) else copied
            }

            !src.remote && to.remote -> {
                val ok = if (src.dir) {
                    pushTree(File(src.path), destPath, tx)
                } else {
                    val f = File(src.path)
                    val base = tx.done
                    FileClient.push(f, destPath) { d, _ -> txTick(tx, base + d) }
                }
                if (ok && move) deleteTree(File(src.path)) else ok
            }

            src.remote && !to.remote -> {
                val ok = if (src.dir) {
                    pullTree(src.path, File(destPath), tx)
                } else {
                    val base = tx.done
                    FileClient.fetch(src.path, File(destPath), src.size) { d, _ -> txTick(tx, base + d) }
                }
                if (ok && move) FileClient.delete(src.path) else ok
            }

            else -> {
                // 手机内部换个位置：直连改名，不用把字节拉到平板再推回去
                if (!move) {
                    toastSafe("同设备复制请用「移动」")
                    false
                } else {
                    FileClient.rename(src.path, destPath)
                }
            }
        }
    }

    /** 本地目录整棵推到手机。失败就停，不留下半棵树的假象由上层报错。 */
    private fun pushTree(local: File, remotePath: String, tx: Tx): Boolean {
        if (!FileClient.mkdir(remotePath)) return false
        local.listFiles()?.forEach { child ->
            val rp = join(remotePath, child.name)
            val ok = if (child.isDirectory) {
                pushTree(child, rp, tx)
            } else {
                val base = tx.done
                val size = child.length()
                val pushed = FileClient.push(child, rp) { d, _ -> txTick(tx, base + d) }
                if (pushed) txTick(tx, base + size)
                pushed
            }
            if (!ok) return false
        }
        return true
    }

    /** 手机上的目录整棵拉到本地。 */
    private fun pullTree(remotePath: String, local: File, tx: Tx): Boolean {
        val listed = FileClient.list(remotePath) ?: return false
        if (!local.exists() && !local.mkdirs()) return false
        listed.second.forEach { e ->
            val lp = File(local, e.name)
            val ok = if (e.dir) {
                pullTree(join(listed.first, e.name), lp, tx)
            } else {
                val base = tx.done
                FileClient.fetch(join(listed.first, e.name), lp, e.size) { d, _ -> txTick(tx, base + d) }
            }
            if (!ok) return false
        }
        return true
    }

    /** 同一栏当前目录里已有的名字，重名就加 " (n)"——不覆盖是不可逆操作里最低的代价。 */
    private fun uniqueName(p: Pane, dir: String, name: String): String {
        val used = p.items.map { it.name }.toHashSet()
        if (name !in used) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        var candidate = "$base ($i)$ext"
        while (candidate in used) {
            i++
            candidate = "$base ($i)$ext"
        }
        return candidate
    }

    // ------------------------------------------------------------ 动作

    private fun newFolder() {
        if (busy) return
        val p = active ?: right
        val dir = p.dir ?: run {
            toast("先进入一个目录")
            return
        }
        val input = EditText(ctx).apply {
            hint = "文件夹名"
            setSingleLine()
        }
        dialog()
            .setTitle("新建文件夹")
            .setView(input)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || !FileMsg.safeName(name)) return@setPositiveButton
                if (p.remote) {
                    busy = true
                    Thread {
                        val ok = FileClient.mkdir(join(dir, name))
                        post {
                            busy = false
                            toast(if (ok) "已创建 $name" else "创建失败")
                            open(p, dir)
                        }
                    }.start()
                } else {
                    val target = File(dir, name)
                    val ok = !target.exists() && runCatching { target.mkdirs() }.getOrDefault(false)
                    toast(if (ok) "已创建 $name" else "创建失败")
                    open(p, dir)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete() {
        if (busy) return
        val p = active ?: right
        val f = p.selected ?: run {
            toast("先选中要删除的文件或文件夹")
            return
        }
        val where = if (f.remote) "手机上" else "平板上"
        dialog()
            .setTitle("删除「${f.name}」")
            .setMessage("${where}的这一项会被删掉，不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                busy = true
                Thread {
                    val ok = if (f.remote) FileClient.delete(f.path) else deleteTree(File(f.path))
                    post {
                        busy = false
                        toast(if (ok) "已删除 ${f.name}" else "删除失败")
                        p.selected = null
                        p.dir?.let { open(p, it) }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun itemMenu(p: Pane, f: Item) {
        val items = if (f.dir) {
            arrayOf("打开", "复制到另一栏", "移动到另一栏", "重命名", "详情")
        } else {
            arrayOf("复制到另一栏", "移动到另一栏", "重命名", "详情")
        }
        if (f.dir) {
            dialog()
                .setTitle(f.name)
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> open(p, f.path)
                        1 -> transfer(move = false)
                        2 -> transfer(move = true)
                        3 -> rename(p, f)
                        4 -> detail(f)
                    }
                }
                .show()
        } else {
            dialog()
                .setTitle(f.name)
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> transfer(move = false)
                        1 -> transfer(move = true)
                        2 -> rename(p, f)
                        3 -> detail(f)
                    }
                }
                .show()
        }
    }

    private fun rename(p: Pane, f: Item) {
        val input = EditText(ctx).apply {
            setText(f.name)
            // 全选原名：直接敲新名字就是替换，不用先手动删一遍
            setSelection(0, f.name.length)
            setSingleLine()
        }
        dialog()
            .setTitle("重命名")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || name == f.name || !FileMsg.safeName(name)) return@setPositiveButton
                val parent = f.path.trimEnd('/').substringBeforeLast('/', "")
                if (parent.isEmpty()) return@setPositiveButton
                val targetPath = join(parent, name)
                if (f.remote) {
                    busy = true
                    Thread {
                        val ok = FileClient.rename(f.path, targetPath)
                        post {
                            busy = false
                            toast(if (ok) "已重命名为 $name" else "重命名失败")
                            p.dir?.let { open(p, it) }
                        }
                    }.start()
                } else {
                    val ok = runCatching { File(f.path).renameTo(File(targetPath)) }.getOrDefault(false)
                    toast(if (ok) "已重命名为 $name" else "重命名失败")
                    p.dir?.let { open(p, it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun detail(f: Item) {
        val when_ = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(f.mtime))
        val text = buildString {
            append(if (f.dir) "文件夹" else "文件")
            append("\n位置：").append(if (f.remote) "手机" else "平板")
            if (!f.dir) append("\n大小：").append(sizeText(f.size))
            append("\n修改：").append(when_)
            append("\n路径：").append(f.path)
        }
        dialog().setTitle(f.name).setMessage(text).setPositiveButton("关闭", null).show()
    }

    // ------------------------------------------------------------ 本机卷

    private data class Vol(val label: String, val dir: File)

    private fun volumes(): List<Vol> {
        val out = ArrayList<Vol>()
        val seen = HashSet<String>()
        val sm = ctx.getSystemService(StorageManager::class.java)
        runCatching {
            sm?.storageVolumes?.forEach { v ->
                val d = v.directory ?: return@forEach
                if (!d.canRead()) return@forEach
                if (seen.add(d.absolutePath)) out += Vol(v.getDescription(ctx), d)
            }
        }.onFailure { FileLog.w(TAG, "读卷列表失败：${it.message}") }
        runCatching {
            ctx.getExternalFilesDirs(null).forEach { f ->
                val p = f?.absolutePath ?: return@forEach
                val cut = p.indexOf("/Android/data")
                val root = if (cut > 0) File(p.substring(0, cut)) else f
                if (root.canRead() && seen.add(root.absolutePath)) {
                    out += Vol(if (out.isEmpty()) "内部存储" else "外置存储", root)
                }
            }
        }.onFailure { FileLog.w(TAG, "枚举外置存储失败：${it.message}") }
        if (out.isEmpty()) out += Vol("内部存储", Environment.getExternalStorageDirectory())
        return out
    }

    private fun localRoots(): List<File> = volumes().map { it.dir }

    private fun localRootPaths(): List<String> = localRoots().map { it.absolutePath }

    // ------------------------------------------------------------ 行与状态

    private fun rowView(it0: Item, title: String, convertView: View?, selected: Boolean): View {
        val ctx = this.ctx
        val row = (convertView as? LinearLayout) ?: LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            // 这里**不能**设 isClickable / isFocusable：行自己可点击就会吃掉触摸，
            // ListView 的 OnItemClickListener 永远不触发——表现为"点条目没反应"，
            // 而界面又一点不报错，最难查。
            // 行首那条彩色竖线（x-plore 每个条目左边都有一条，贯穿整行高度，用来区分类型）
            addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(3), LinearLayout.LayoutParams.MATCH_PARENT)
                    .apply { marginEnd = dp(8) }
            })
            // 图标
            addView(ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
            // 名称 + 大小/日期 两行
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(10) }
            })
            // 选中勾
            addView(TextView(ctx).apply {
                text = "✓"
                textSize = 15f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            })
        }
        row.setBackgroundResource(if (selected) R.drawable.bg_chip else 0)

        val bar = row.getChildAt(0)
        bar.setBackgroundColor(
            ctx.getColor(if (it0.dir) R.color.accent else R.color.text_sub),
        )

        val icon = row.getChildAt(1) as ImageView
        icon.setImageResource(if (it0.dir) R.drawable.ic_folder else R.drawable.ic_file)
        icon.imageTintList = android.content.res.ColorStateList.valueOf(
            ctx.getColor(if (it0.dir) R.color.accent else R.color.text_sub),
        )

        val col = row.getChildAt(2) as LinearLayout
        val name = col.getChildAt(0) as? TextView ?: TextView(ctx).also {
            it.setTextColor(ctx.getColor(R.color.text))
            it.textSize = 13.5f
            it.maxLines = 1
            it.ellipsize = android.text.TextUtils.TruncateAt.END
            col.addView(it)
        }
        name.text = title
        name.setTypeface(null, if (it0.dir) Typeface.BOLD else Typeface.NORMAL)

        val meta = col.getChildAt(1) as? TextView ?: TextView(ctx).also {
            it.setTextColor(ctx.getColor(R.color.text_sub))
            it.textSize = 10.5f
            it.maxLines = 1
            col.addView(it)
        }
        meta.text = if (it0.dir) {
            "文件夹"
        } else {
            val when_ = if (it0.mtime > 0) {
                SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(it0.mtime))
            } else {
                ""
            }
            if (when_.isEmpty()) sizeText(it0.size) else "${sizeText(it0.size)} · $when_"
        }

        val check = row.getChildAt(3)
        check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        if (check is TextView) {
            check.setTextColor(ctx.getColor(R.color.accent))
        }
        return row
    }

    /**
     * 面包屑：把当前路径切成可点的胶囊分段（照 x-plore 那条蓝色路径栏）。
     *
     * 为什么不用一个 TextView 直接显示整条路径：真机上路径动辄
     * `/storage/emulated/0/Android/data/...`，一个 TextView 只能看到尾巴，
     * 想回上两层得先点「上级」再点一次。分段之后点哪层就跳哪层。
     */
    private fun renderCrumb(p: Pane) {
        p.crumb.removeAllViews()
        val dir = p.dir
        if (dir.isNullOrBlank()) {
            p.crumb.addView(crumbChip(p.note.ifBlank { getString(R.string.fm_positions) }, null))
            return
        }
        // 首屏的"位置"列表：面包屑上只留一个不可点的提示
        val parts = dir.split("/").filter { it.isNotEmpty() }
        p.crumb.addView(crumbChip("/", { open(p, "/") }))
        var acc = ""
        parts.forEachIndexed { i, seg ->
            acc = "$acc/$seg"
            val target = acc
            val last = i == parts.size - 1
            // 最后一层也留可点：点它等于「重载当前目录」。外面刚拷进来 / 删掉的东西，
            // 不重载就永远看不见（点同一路径不刷新是以前的坑）。
            p.crumb.addView(crumbChip(seg, { open(p, target) }, current = last))
        }
    }

    private fun crumbChip(text: String, onClick: (() -> Unit)?, current: Boolean = false): TextView {
        val tv = TextView(ctx)
        tv.text = text
        tv.textSize = 11f
        tv.maxLines = 1
        tv.ellipsize = android.text.TextUtils.TruncateAt.END
        // 当前层用正文色（区别于可跳转的蓝色），但仍然能点 —— 点了就是刷新
        tv.setTextColor(ctx.getColor(if (current || onClick == null) R.color.text else R.color.accent))
        tv.setPadding(dp(8), dp(3), dp(8), dp(3))
        tv.setBackgroundResource(R.drawable.bg_chip)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.marginEnd = dp(4)
        tv.layoutParams = lp
        if (onClick != null) {
            tv.setOnClickListener { onClick() }
        }
        return tv
    }

    /**
     * 中缝那条竖排操作条（照 12/22 大样图：命令不再各挂一栏，两栏之间只留一条）。
     *
     * 作用对象是"当前放大的那栏"（[active]）：先点栏里的条目把它放大，再点按钮，
     * 方向永远是 放大的一栏 → 缩小的一栏。"复制 →"的箭头方向就是屏幕方向，不用记。
     */
    private fun buildOps() {
        val bar = findViewById<LinearLayout>(R.id.mid_ops)
        val spec = listOf(
            "up" to getString(R.string.fm_up),
            "refresh" to getString(R.string.fm_refresh),
            "new" to getString(R.string.fm_new),
            "rename" to getString(R.string.fm_rename),
            "copy" to getString(R.string.fm_copy),
            "move" to getString(R.string.fm_move),
            "del" to getString(R.string.fm_delete),
        )
        for ((tag, label) in spec) {
            val tv = TextView(ctx)
            tv.text = label
            tv.textSize = 10f
            tv.gravity = Gravity.CENTER
            tv.setTextColor(ctx.getColor(if (tag == "del") R.color.text_sub else R.color.text))
            tv.setPadding(dp(8), dp(7), dp(8), dp(7))
            tv.setBackgroundResource(R.drawable.bg_chip)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dp(5)
            tv.layoutParams = lp
            tv.setOnClickListener {
                // 搬运中只放开"复制/移动"本身（会被 transfer 的 busy 挡掉并提示），
                // 其它会改目录、改文件的操作一律拒绝：user 的要求是没完成不许跳到别的页面。
                if (busy && tag != "copy" && tag != "move") {
                    toast("正在传输，先等这一趟完成（或超时）")
                    return@setOnClickListener
                }
                val p = active ?: return@setOnClickListener
                when (tag) {
                    "up" -> goUp()
                    "refresh" -> refreshActive()
                    "new" -> newFolder()
                    "rename" -> p.selected?.let { rename(p, it) }
                    "copy" -> transfer(move = false)
                    "move" -> transfer(move = true)
                    "del" -> confirmDelete()
                }
            }
            bar.addView(tv)
            midButtons[tag] = tv
        }
        updateArrow()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showStatus(p: Pane?, extra: String? = null) {
        val text = buildString {
            if (extra != null) {
                append(extra)
            } else {
                val l = left.dir ?: getString(R.string.fm_positions)
                val r = right.dir ?: (
                    if (AppState.connected) getString(R.string.fm_positions)
                    else getString(R.string.fm_remote_off)
                    )
                append("平板：").append(l)
                append("　｜　手机：").append(r)
                val sel = (p ?: active)?.selected
                if (sel != null) append("　已选：").append(sel.name)
            }
        }
        status.text = text
    }

    private fun sizeText(n: Long): String {
        val kb = n / 1024.0
        return when {
            kb < 1 -> "$n B"
            kb < 1024 -> String.format(Locale.CHINA, "%.1f KB", kb)
            kb < 1024 * 1024 -> String.format(Locale.CHINA, "%.1f MB", kb / 1024)
            else -> String.format(Locale.CHINA, "%.2f GB", kb / 1024 / 1024)
        }
    }

    // ------------------------------------------------------------ 本机文件工具

    /** 本地复制的累计：只这一条串行路径在加，直接加到 tx.done 上就不会互相覆盖。 */
    private fun txAdd(tx: Tx, n: Long) {
        val v = synchronized(tx) {
            tx.done += n
            tx.done
        }
        txTick(tx, v)
    }

    private fun copyFile(src: File, dest: File, tx: Tx? = null): Boolean = runCatching {
        src.inputStream().use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    if (tx != null) txAdd(tx, n.toLong())
                }
            }
        }
        true
    }.getOrDefault(false)

    private fun copyTree(src: File, dest: File, tx: Tx? = null): Boolean {
        if (src.isDirectory) {
            if (!dest.exists() && !dest.mkdirs()) return false
            src.listFiles()?.forEach { child ->
                if (!copyTree(child, File(dest, child.name), tx)) return false
            }
            return true
        }
        return copyFile(src, dest, tx)
    }

    private fun deleteTree(f: File): Boolean {
        if (f.isDirectory) {
            f.listFiles()?.forEach { if (!deleteTree(it)) return false }
        }
        return runCatching { f.delete() }.getOrDefault(false)
    }

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(true)
        } else {
            ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun promptPermission() {
        dialog()
            .setTitle("需要文件访问权限")
            .setMessage("浏览本机内部存储、SD 卡与 U 盘需要「所有文件访问」权限。\n\n点「去设置」后打开「安卓互联」的开关，返回即可。")
            .setPositiveButton("去设置") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        ctx.startActivity(
                            Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                .setData(Uri.parse("package:${ctx.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure {
                        runCatching {
                            ctx.startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                } else {
                    // 运行时权限只能由 Activity 申请，交回宿主去拉
                    host.requestAllFiles()
                }
            }
            .setNegativeButton("先看看", null)
            .show()
    }

    fun onStorageGranted() {
        showLocalRoots()
    }

    /** 重新可见时补一次尺寸与目录（从权限页回来、手机刚连上都会走这里）。 */
    fun refreshVisible() {
        // 窗口被系统重排后 win.attributes 的宽高会被改成 MATCH_PARENT，
        // 表现为窗口按内容撑满整屏、标题被状态栏裁掉。只在宽高不符时补一次，
        // 不动用户拖出来的位置。
        if (!minimized && winW > 0) {
            val a = win.attributes
            if (a.width != winW || a.height != winH) {
                a.width = winW
                a.height = winH
                win.attributes = a
                FileLog.i(TAG, "窗口尺寸复位 → ${a.width}×${a.height}")
            }
        }
        // 从权限设置页回来时目录可能是空的，重读一次；手机那头可能刚连上，根也重取
        left.dir?.let { if (File(it).canRead() && left.items.isEmpty()) open(left, it) }
        if (right.items.isEmpty() && !rootsLoading) showRemoteRoots()
    }

    private fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    private fun toastSafe(s: String) {
        post { toast(s) }
    }

    /** 供宿主在小球被点开后调用。 */
    fun expandFromBall() {
        if (minimized) toggleMinimize()
    }

    /** 宿主把窗口收成小球时要先摘下来，展开时用这份参数原样挂回去。 */
    fun currentParams(): android.view.WindowManager.LayoutParams = win.lp

    companion object {
        private const val TAG = "AndroidShareFiles"
    }
}
